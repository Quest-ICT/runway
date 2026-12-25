package mx.quest.runway.site;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import mx.quest.runway.event.KernelEventOrder;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StoreCache;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Reads and writes the per-site {@code site.yml} records, with a bounded cache over the hot reads.
 * Owns the {@link Site} record persistence only; folder-level lifecycle (creating/removing a
 * site's directory tree) belongs to {@link SiteLifecycleService}.
 */
@Component
public class SiteStore {

    private static final Logger log = LoggerFactory.getLogger(SiteStore.class);
    private static final String SITE_FILE = "site.yml";

    private final StorageLayout layout;
    private final YamlStore store;
    private final StoreCache<String, Site> cache = new StoreCache<>(2048);
    private final ConcurrentMap<String, Object> updateLocks = new ConcurrentHashMap<>();
    /** The sites a listing left out, with the reason last logged. */
    private final ConcurrentMap<String, String> unreadable = new ConcurrentHashMap<>();

    public SiteStore(StorageLayout layout, YamlStore store) {
        this.layout = Objects.requireNonNull(layout, "layout");
        this.store = Objects.requireNonNull(store, "store");
    }

    /**
     * The stored site with this id, or empty if it does not exist (or the id is unsafe).
     *
     * @throws UncheckedIOException when its record cannot be read, its folder included (a folder without search
     *                              permission, a stalled mount), or is not a site record (a status that does not
     *                              exist, no name): "cannot tell" is never answered as "no such site"
     */
    public Optional<Site> find(String id) {
        if (!PathSafety.isSafeId(id)) {
            return Optional.empty();
        }
        return Optional.ofNullable(cache.get(id, this::load));
    }

    /**
     * Every stored site, ordered by id. A site whose folder lacks a readable {@code site.yml} is skipped, with a log
     * line: one broken record takes its own site out, never the others'.
     */
    public List<Site> findAll() {
        Path sitesRoot = layout.sites();
        if (!Files.isDirectory(sitesRoot)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(sitesRoot)) {
            List<String> ids = entries.filter(Files::isDirectory)
                    .map(dir -> dir.getFileName().toString())
                    .filter(PathSafety::isSafeId).toList();
            unreadable.keySet().retainAll(ids); // a folder removed by hand is no longer a site to complain about
            return ids.stream()
                    .map(this::findForListing)
                    .flatMap(Optional::stream)
                    .sorted(Comparator.comparing(Site::id))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("listing sites under " + sitesRoot, e);
        }
    }

    /**
     * The ids of every site folder, ordered, without reading any {@code site.yml}: for a caller that must go on
     * past a site whose record cannot be read (see {@link SiteHosts}).
     */
    public List<String> ids() {
        Path sitesRoot = layout.sites();
        if (!Files.isDirectory(sitesRoot)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(sitesRoot)) {
            return entries.filter(Files::isDirectory)
                    .map(dir -> dir.getFileName().toString())
                    .filter(PathSafety::isSafeId)
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("listing sites under " + sitesRoot, e);
        }
    }

    /** Atomically writes the site's record and evicts its cache entry. */
    public void save(Site site) {
        Objects.requireNonNull(site, "site");
        try {
            store.write(siteFile(site.id()), site);
        } catch (IOException e) {
            throw new UncheckedIOException("writing site " + site.id(), e);
        }
        cache.invalidate(site.id());
    }

    /**
     * Reads the site's record, applies {@code change} and saves the result, as one step against every other
     * {@code update} of the same site on this node: two changes of different fields made at the same moment (a rename
     * and hiding the site from search engines, say) both survive, where two find-then-save sequences would let the
     * second write the first one's field back to its old value. Nothing is written when {@code change} returns an
     * equal record.
     *
     * @param change the edit; runs under the site's lock, so it must not wait on another site's update
     * @return the record before and after (equal when nothing changed)
     * @throws IllegalArgumentException if no such site exists
     */
    public Change update(String id, UnaryOperator<Site> change) {
        Objects.requireNonNull(change, "change");
        synchronized (updateLock(id)) {
            cache.invalidate(id); // read the file itself: a cluster peer may have written it since it was cached
            Site before = find(id).orElseThrow(() -> new IllegalArgumentException("no such site: " + id));
            Site after = Objects.requireNonNull(change.apply(before), "change result");
            if (!after.equals(before)) {
                save(after);
            }
            return new Change(before, after);
        }
    }

    /**
     * Runs {@code work} while no {@link #update} of the site can run: for a step that replaces or removes the whole
     * site folder (a restore's swap, a deletion). An update that started before finishes first, and one that comes
     * after reads what {@code work} left. The site's cached record is dropped before and after, so {@code work} reads
     * the record as it is on disk and everyone else reads the new one. Take {@link SiteHosts#CLAIMS} first when both
     * are needed, as every path does.
     *
     * @throws IOException what {@code work} throws
     */
    public <T> T locked(String id, Work<T> work) throws IOException {
        synchronized (updateLock(id)) {
            cache.invalidate(id);
            try {
                return work.run();
            } finally {
                cache.invalidate(id);
            }
        }
    }

    /** What {@link #locked} runs. */
    @FunctionalInterface
    public interface Work<T> {
        T run() throws IOException;
    }

    private Object updateLock(String id) {
        return updateLocks.computeIfAbsent(id, key -> new Object());
    }

    /**
     * What {@link #update} did.
     *
     * @param before the record it read
     * @param after  the record it saved (equal to {@code before} when nothing was written)
     */
    public record Change(Site before, Site after) {

        /** Whether the record was written. */
        public boolean changed() {
            return !after.equals(before);
        }
    }

    /** Whether a stored {@code site.yml} exists for this id. */
    public boolean exists(String id) {
        return PathSafety.isSafeId(id) && store.exists(siteFile(id));
    }

    /** Drops this site's cache entry (call after its folder is removed, or its file changes out of band). */
    public void evict(String id) {
        if (id != null) {
            if (!exists(id)) {
                unreadable.remove(id); // deleted: no longer a site at all
            }
            cache.invalidate(id);
        }
    }

    /**
     * Drops the site's cache entry on every lifecycle event, the ones a cluster peer replays included: a peer's
     * change rewrote {@code site.yml} on the shared storage without passing through this node's {@link #save}, so
     * without this the node would go on answering the old record (hosts, status, maintenance, search engines) until
     * it restarted. Ordered ahead of the other stores so that the host index, rebuilt after this, reads the new
     * record.
     */
    @EventListener
    @Order(KernelEventOrder.SITE_RECORD)
    public void onSiteChanged(SiteChangedEvent event) {
        evict(event.siteId());
    }

    /**
     * The sites whose record could not be read when it was last asked for in a listing ({@link #findAll}): they answer
     * nothing and are in no list until the file is repaired. The log has each one's reason.
     */
    public Set<String> unreadable() {
        return new TreeSet<>(unreadable.keySet());
    }

    private Optional<Site> findForListing(String id) {
        try {
            Optional<Site> site = find(id);
            if (unreadable.remove(id) != null) {
                log.info("Site '{}' can be read again and is back in the list", id);
            }
            return site;
        } catch (UncheckedIOException e) {
            String reason = e.getCause() == null ? e.getMessage() : e.getCause().getMessage();
            // Once per reason, not once per listing: this is asked again and again while the file stays as it is.
            if (!Objects.equals(unreadable.put(id, String.valueOf(reason)), String.valueOf(reason))) {
                log.error("Site '{}' is out of service: its site.yml cannot be read. Repair the file or restore the "
                        + "site; it comes back by itself. {}", id, LogSafe.value(reason, 500));
            }
            return Optional.empty();
        }
    }

    private Site load(String id) {
        Path file = siteFile(id);
        try {
            // Only a file that is not there means no site: Files.isRegularFile would also say false when the folder
            // cannot be searched, and a plugin would then take a live site for a deleted one.
            if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile()) {
                return null;
            }
            return store.read(file, Site.class).orElse(null);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException("reading site " + id, e);
        }
    }

    private Path siteFile(String id) {
        return layout.siteDir(id).resolve(SITE_FILE);
    }
}
