package mx.quest.runway.site;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import mx.quest.runway.event.HostWriteScope;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StoreCache;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

/**
 * One small settings file that every site may have in its own folder ({@code seo.yml}, {@code params.yml}, …), as the
 * service for that file reads and changes it: cached, changed as one step, and announced.
 *
 * <h2>Reading</h2>
 * Settings are read on every page, so each site's value is cached until the site changes. A file that is there but
 * cannot be read is not the same as no file: the last value read from it still applies, the file is tried again every
 * few seconds, and the log says so once. {@link Reading#known} tells a caller for which "nothing set" would be the
 * dangerous answer (a document withheld, a journal kept for longer) that nothing was ever read from the file.
 *
 * <h2>Changing</h2>
 * {@link #update} reads the file, applies the change and writes the result under the site's own lock, so two changes of
 * different settings made at the same moment both survive. An unreadable file is first kept beside the new one
 * ({@link YamlStore#setAside}); when that cannot be done either, nothing is written.
 *
 * <h2>Telling the others</h2>
 * A change publishes {@link SiteChangedEvent.Kind#UPDATED}, after the lock is released, as any other change of the site
 * does: the cluster relay repeats it to the other nodes, whose cached value goes then, and plugins hear of it.
 *
 * <p>The service that owns the file passes it every {@link SiteChangedEvent} ({@link #onSiteChanged}). Thread-safe.
 *
 * @param <T> the settings, immutable, with {@code equals}
 */
public final class SiteSettingsFile<T> {

    private static final Logger log = LoggerFactory.getLogger(SiteSettingsFile.class);

    /** How long an unreadable file is left alone before the next try. */
    static final long RETRY_NANOS = 5_000_000_000L;
    private static final long MAX_CACHED = 512;
    /** A file up to this size is looked at to tell an emptied one from a broken one. */
    private static final long MAX_BLANK_BYTES = 64 * 1024;

    /** How the settings are written in the file. */
    public interface Format<T> {

        /** The file's settings, or empty when there is no file. */
        Optional<T> read(YamlStore yaml, Path file) throws IOException;

        /** Writes {@code value}, or deletes the file when {@code value} is what no file means. */
        void write(YamlStore yaml, Path file, T value) throws IOException;

        /** A record written as it is. */
        static <T> Format<T> of(Class<T> type) {
            return new Format<>() {
                @Override
                public Optional<T> read(YamlStore yaml, Path file) throws IOException {
                    return yaml.read(file, type);
                }

                @Override
                public void write(YamlStore yaml, Path file, T value) throws IOException {
                    yaml.write(file, value);
                }
            };
        }
    }

    /**
     * What is known of a site's settings.
     *
     * @param value    the settings that apply
     * @param readable whether the file could be read (no file counts as read)
     * @param known    whether {@code value} came from the file, now or before it became unreadable; {@code false} when
     *                 it is only what a site without the file has
     */
    public record Reading<T>(T value, boolean readable, boolean known) {
    }

    /**
     * What {@link #update} did.
     *
     * @param before  the settings it found
     * @param after   the settings that apply now
     * @param written whether the file was written
     */
    public record Change<T>(T before, T after, boolean written) {
    }

    /** A cached reading; {@code retryAt} is when to try an unreadable file again. */
    private record Loaded<T>(Reading<T> reading, long retryAt) {
    }

    private final String name;
    private final StorageLayout layout;
    private final YamlStore yaml;
    private final T none;
    private final Format<T> format;
    private final ApplicationEventPublisher events;
    private final LongSupplier nanoTime;
    private final StoreCache<String, Loaded<T>> cache = new StoreCache<>(MAX_CACHED);
    private final Map<String, T> lastGood = new ConcurrentHashMap<>();
    /** What was last logged about a site's file, so that it is said once and not at every try. */
    private final Map<String, String> reported = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    /**
     * @param name   the file's name in the site's folder
     * @param none   the settings of a site without the file
     * @param events told of each change
     */
    public SiteSettingsFile(String name, StorageLayout layout, YamlStore yaml, T none, Format<T> format,
                            ApplicationEventPublisher events) {
        this(name, layout, yaml, none, format, events, System::nanoTime);
    }

    SiteSettingsFile(String name, StorageLayout layout, YamlStore yaml, T none, Format<T> format,
                     ApplicationEventPublisher events, LongSupplier nanoTime) {
        this.name = Objects.requireNonNull(name, "name");
        this.layout = Objects.requireNonNull(layout, "layout");
        this.yaml = Objects.requireNonNull(yaml, "yaml");
        this.none = Objects.requireNonNull(none, "none");
        this.format = Objects.requireNonNull(format, "format");
        this.events = Objects.requireNonNull(events, "events");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    /** The settings that apply to the site: the same instance until they change. */
    public T get(String siteId) {
        return reading(siteId).value();
    }

    /** The settings that apply to the site, and whether they are the file's. */
    public Reading<T> reading(String siteId) {
        if (!PathSafety.isSafeId(siteId)) {
            return new Reading<>(none, true, true); // no site has such an id, so there is no file either
        }
        Loaded<T> now = cache.get(siteId, this::load);
        if (!now.reading().readable() && nanoTime.getAsLong() - now.retryAt() >= 0) {
            cache.invalidate(siteId);
            now = cache.get(siteId, this::load);
        }
        return now.reading();
    }

    /** {@link #reading} from the file as it is now, for a step that must not rest on a value read earlier. */
    public Reading<T> reread(String siteId) {
        if (siteId != null) {
            cache.invalidate(siteId);
        }
        return reading(siteId);
    }

    /**
     * Changes the settings in the file as it is now. Nothing is written, and nobody is told, when {@code change}
     * returns the value it was given or an equal one; an equal one does replace a file that cannot be read.
     *
     * @param change gets the site's settings and returns the new ones; it runs under the site's lock for this file, so
     *               it must not wait on anything. If it throws, nothing is written
     * @throws IOException if the file cannot be written, or cannot be read nor kept
     */
    public Change<T> update(String siteId, Function<Reading<T>, T> change) throws IOException {
        Path file = file(siteId);
        T before;
        T after;
        synchronized (locks.computeIfAbsent(siteId, id -> new Object())) {
            Reading<T> now = reread(siteId);
            before = now.value();
            after = Objects.requireNonNull(change.apply(now), "change result");
            if (after == before || now.readable() && after.equals(before)) {
                return new Change<>(before, before, false);
            }
            if (!now.readable()) {
                log.warn("{} of site '{}' could not be read; it is kept as {}", name, siteId,
                        yaml.setAside(file).getFileName());
            }
            try {
                format.write(yaml, file, after);
                lastGood.put(siteId, after); // known without reading it back, should the file break before that
            } finally {
                cache.invalidate(siteId);
            }
        }
        try (HostWriteScope scope = HostWriteScope.enter()) {
            events.publishEvent(new SiteChangedEvent(siteId, SiteChangedEvent.Kind.UPDATED));
        }
        return new Change<>(before, after, true);
    }

    /** {@link #update} for a change that needs only the settings. */
    public Change<T> change(String siteId, UnaryOperator<T> change) throws IOException {
        return update(siteId, now -> change.apply(now.value()));
    }

    /**
     * Drops the site's value, so that a peer's change, a restore or a reload of files edited by hand is read. Suspending
     * and resuming touch none of a site's settings files.
     */
    public void onSiteChanged(SiteChangedEvent event) {
        if (event.siteId() == null || event.kind() == SiteChangedEvent.Kind.SUSPENDED
                || event.kind() == SiteChangedEvent.Kind.RESUMED) {
            return;
        }
        if (event.isWholesaleReplacement() || event.kind() == SiteChangedEvent.Kind.CREATED) {
            lastGood.remove(event.siteId()); // another site's settings now
            reported.remove(event.siteId());
        }
        cache.invalidate(event.siteId());
    }

    private Loaded<T> load(String siteId) {
        Path file = file(siteId);
        try {
            return good(siteId, format.read(yaml, file).orElse(none));
        } catch (IOException | RuntimeException e) {
            if (isBlank(file)) {
                return good(siteId, none);
            }
            T last = lastGood.get(siteId);
            String problem = LogSafe.value(e.toString(), 500);
            if (!problem.equals(reported.put(siteId, problem))) {
                log.warn("could not read {} for site '{}': {}; {}", name, siteId, problem, last != null
                        ? "the last values read from it still apply" : "nothing it sets is known");
            }
            return new Loaded<>(new Reading<>(last != null ? last : none, false, last != null),
                    nanoTime.getAsLong() + RETRY_NANOS);
        }
    }

    private Loaded<T> good(String siteId, T value) {
        lastGood.put(siteId, value);
        if (reported.remove(siteId) != null) {
            log.info("{} of site '{}' can be read again", name, siteId);
        }
        return new Loaded<>(new Reading<>(value, true, true), 0);
    }

    /** Whether the file was emptied or is all comments, which YAML calls no document: it sets nothing. */
    private static boolean isBlank(Path file) {
        try {
            return Files.size(file) <= MAX_BLANK_BYTES
                    && Files.readString(file, StandardCharsets.ISO_8859_1).lines()
                            .allMatch(line -> line.isBlank() || line.strip().startsWith("#"));
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }

    private Path file(String siteId) {
        return layout.siteDir(PathSafety.requireSafeId(siteId)).resolve(name);
    }
}
