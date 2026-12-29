package mx.quest.runway.document;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import mx.quest.runway.event.KernelEventOrder;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.site.SiteSettingsFile;
import mx.quest.runway.site.SiteStorageCeilings;
import mx.quest.runway.storage.IncomingFile;
import mx.quest.runway.storage.SiteFileStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.UploadNames;
import mx.quest.runway.storage.YamlStore;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Manages a site's downloadable documents under {@code sites/<id>/static/doc/**} — list, upload, delete, and
 * <b>disable</b> (withhold a file from the public without deleting its bytes). Confined to the {@code doc/}
 * subtree (a {@code MANAGE_DOCUMENTS} holder must not reach {@code static/css}|{@code js}|{@code img}); the
 * shared {@link SiteFileStore} enforces the site boundary and traversal/symlink safety underneath.
 *
 * <p>The disabled set is side-state kept <em>outside</em> the served tree ({@code sites/<id>/doc-state.yml},
 * so it is never itself downloadable); a disabled path is 404'd by the public serving guard while the file stays on
 * disk, ready to re-enable. It is read, changed and announced as {@link SiteSettingsFile} describes. While the file
 * cannot be read and was never read before, which documents were withheld is not known, so all of them are.
 */
@Service
public class DocumentService {

    /** The key for the per-document ceiling, in bytes. */
    public static final String MAX_DOC_BYTES_KEY = "runway.documents.max-file-bytes";
    /** A generous per-document ceiling — large enough for real downloads, bounded so an upload can't run away. */
    public static final long DEFAULT_MAX_DOC_BYTES = 25L * 1024 * 1024;

    private static final String DOC_SUBTREE = "static/doc";

    private final SiteFileStore files;
    private final SiteStorageCeilings ceilings;
    private final long maxDocBytes;
    private final SiteSettingsFile<Set<String>> withheld;

    /** Without anyone to tell about a change (a tool or a test). */
    public DocumentService(SiteFileStore files, StorageLayout layout, YamlStore yaml, SiteStorageCeilings ceilings) {
        this(files, layout, yaml, ceilings, event -> { }, DEFAULT_MAX_DOC_BYTES);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DocumentService(SiteFileStore files, StorageLayout layout, YamlStore yaml, SiteStorageCeilings ceilings,
            ApplicationEventPublisher events, @org.springframework.beans.factory.annotation.Value("${" + MAX_DOC_BYTES_KEY + ":"
                    + DEFAULT_MAX_DOC_BYTES + "}") long maxDocBytes) {
        this.files = files;
        this.withheld = new SiteSettingsFile<>("doc-state.yml", layout, yaml, Set.of(), new StateFormat(), events);
        this.ceilings = ceilings;
        this.maxDocBytes = maxDocBytes > 0 ? maxDocBytes : DEFAULT_MAX_DOC_BYTES;
    }

    /** The per-document ceiling, in bytes ({@value #MAX_DOC_BYTES_KEY}). */
    public long maxDocBytes() {
        return maxDocBytes;
    }

    /** One document in the listing: its path under {@code doc/}, size in bytes, and whether it is disabled. */
    public record DocumentEntry(String path, long sizeBytes, boolean disabled) {

        /** A human-readable size (B / KB / MB) for display; the raw {@link #sizeBytes()} drives sorting. */
        public String displaySize() {
            if (sizeBytes < 1024) {
                return sizeBytes + " B";
            }
            if (sizeBytes < 1024 * 1024) {
                return String.format(java.util.Locale.ROOT, "%.1f KB", sizeBytes / 1024.0);
            }
            return String.format(java.util.Locale.ROOT, "%.1f MB", sizeBytes / (1024.0 * 1024));
        }
    }

    /** The persisted disabled-set (a plain list so the YAML is human-readable). */
    public record DisabledDocs(List<String> paths) {
        public DisabledDocs {
            paths = (paths == null) ? List.of() : paths.stream().filter(Objects::nonNull).toList();
        }
    }

    private static final class StateFormat implements SiteSettingsFile.Format<Set<String>> {
        @Override
        public Optional<Set<String>> read(YamlStore yaml, Path file) throws IOException {
            return yaml.read(file, DisabledDocs.class)
                    .map(state -> Collections.unmodifiableSet(new LinkedHashSet<>(state.paths())));
        }

        @Override
        public void write(YamlStore yaml, Path file, Set<String> paths) throws IOException {
            yaml.write(file, new DisabledDocs(List.copyOf(paths)));
        }
    }

    /** The site's documents, sorted, each flagged with its disabled state as it is stored now, not as last served. */
    public List<DocumentEntry> list(String siteId) throws IOException {
        SiteSettingsFile.Reading<Set<String>> state = withheld.reread(siteId);
        return files.list(siteId, DOC_SUBTREE).stream()
                .map(rel -> new DocumentEntry(rel, files.size(siteId, DOC_SUBTREE + "/" + rel), isDisabled(state, rel)))
                .toList();
    }

    /**
     * Stores a document in memory under {@code doc/}, over one of the same name.
     *
     * @see #add(String, String, IncomingFile, boolean)
     */
    public void add(String siteId, String filename, byte[] bytes) throws IOException {
        add(siteId, filename, IncomingFile.of(bytes), true);
    }

    /**
     * Stores an uploaded document under {@code doc/} using a sanitized <em>leaf</em> filename, without holding it in
     * memory.
     *
     * @param replace whether a document of the same name may be overwritten; {@code false} holds for two uploads at
     *                once as well: one of them is refused
     * @throws FileAlreadyExistsException if there is one and {@code replace} is false
     * @throws IllegalArgumentException if the filename is unusable or the upload exceeds {@link #maxDocBytes()}
     * @throws SiteStorageCeilings.OverCeiling if it would take the site's files over their storage ceiling (a
     *                                         document lives in {@code static/}, so it counts like a static file)
     * @throws IOException              if the write fails
     */
    public void add(String siteId, String filename, IncomingFile file, boolean replace) throws IOException {
        String rel = DOC_SUBTREE + "/" + UploadNames.safeLeaf(filename);
        ceilings.write(siteId, file.size(), () -> files.size(siteId, rel), () -> {
            if (!replace && files.exists(siteId, rel)) {
                throw new FileAlreadyExistsException(rel);
            }
            files.write(siteId, rel, file, maxDocBytes);
        });
    }

    /** Deletes a document and clears any disabled flag on it. */
    public boolean delete(String siteId, String path) throws IOException {
        String rel = safeDocRel(path);
        boolean removed = files.delete(siteId, DOC_SUBTREE + "/" + rel);
        ceilings.changed(siteId);
        withheld.update(siteId, now -> now.known() && now.value().contains(rel)
                ? changed(now.value(), rel, false) : now.value());
        return removed;
    }

    /**
     * Enables/disables a document — a disabled file is withheld from the public but not deleted. Decided against the
     * state as it is stored now, so changes of different documents made at the same moment all hold.
     *
     * @return whether that changed the document's state
     */
    public boolean setDisabled(String siteId, String path, boolean disabled) throws IOException {
        String rel = safeDocRel(path);
        AtomicBoolean changed = new AtomicBoolean();
        withheld.update(siteId, now -> {
            Set<String> current = now.known() ? now.value() : everyDocument(siteId);
            // While the state is not known, what is withheld is written down even if this document already was.
            changed.set(!now.known() || current.contains(rel) != disabled);
            return changed.get() ? changed(current, rel, disabled) : now.value();
        });
        return changed.get();
    }

    /** Whether the document at {@code docRelPath} (relative to {@code doc/}) is currently withheld. */
    public boolean isDisabled(String siteId, String docRelPath) {
        return isDisabled(withheld.reading(siteId), docRelPath);
    }

    private static boolean isDisabled(SiteSettingsFile.Reading<Set<String>> state, String rel) {
        return !state.known() || state.value().contains(rel);
    }

    /** What is withheld while the state is not known, spelled out, so that changing one leaves the others withheld. */
    private Set<String> everyDocument(String siteId) {
        try {
            return new LinkedHashSet<>(files.list(siteId, DOC_SUBTREE));
        } catch (IOException e) {
            throw new UncheckedIOException("the site's documents", e);
        }
    }

    private static Set<String> changed(Set<String> paths, String rel, boolean disabled) {
        Set<String> next = new LinkedHashSet<>(paths);
        if (disabled) {
            next.add(rel);
        } else {
            next.remove(rel);
        }
        return Collections.unmodifiableSet(next);
    }

    /** Any change of the site that can touch the file, a peer's and a reload of files edited by hand included. */
    @EventListener
    @Order(KernelEventOrder.STORES)
    public void onSiteChanged(SiteChangedEvent event) {
        withheld.onSiteChanged(event);
    }

    /**
     * Whether {@code path} can name a document, relative to {@code doc/}. An upload always lands in {@code doc/} itself
     * under a sanitized name, but a restore or a hand on the server can put a file in a sub-folder or under any other
     * name, and visitors get it all the same; so every path {@link #list} gives is one, spaces and dots included. Only
     * what could lead elsewhere is not: an empty part, the parts {@code .} and {@code ..}, a backslash (a separator on
     * Windows) and control characters.
     */
    public static boolean isDocumentPath(String path) {
        if (path == null) {
            return false;
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")
                    || part.chars().anyMatch(c -> c < 0x20 || c == 0x7f || c == '\\')) {
                return false;
            }
        }
        return true;
    }

    /** {@code path}, checked before it reaches the store. */
    private static String safeDocRel(String path) {
        if (!isDocumentPath(path)) {
            throw new IllegalArgumentException("invalid document path");
        }
        return path;
    }
}
