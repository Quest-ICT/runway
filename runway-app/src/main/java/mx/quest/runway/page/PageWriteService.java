package mx.quest.runway.page;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;
import mx.quest.runway.event.HostWriteScope;
import mx.quest.runway.log.AuditActor;
import mx.quest.runway.storage.AtomicFiles;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.Yaml;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.TemplateCacheService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * The single write/create/delete/rename surface for tenant pages — {@link PageStore} stays a pure reader.
 * Keeping mutation in a focused service (rather than widening the read-only store) matches the kernel's
 * established pattern and gives one <b>choke point</b> that keeps both caches coherent after every change.
 *
 * <p>A page is three files under {@code sites/<siteId>/templates/}: {@code <slug>.meta.yml} (the routable
 * anchor — the only file {@link PageStore} reads), {@code <slug>.html} (the page body), and an optional
 * {@code <slug>.th.xml} (decoupled logic). Two invariants make the multi-file write safe even though
 * {@link AtomicFiles} is per-file:
 *
 * <ol>
 *   <li><b>Meta is written LAST.</b> A page becomes routable only once its meta exists, so a crash between
 *       files can never leave a routable page whose {@code .html} is missing (which would 404). On delete,
 *       meta is removed FIRST, so the page stops routing before its body is gone.</li>
 *   <li><b>Both caches are evicted after every mutation.</b> The {@link PageStore} record cache and the
 *       parsed-template cache ({@link TemplateCacheService#evictPage}) — the latter because the body/logic
 *       parse to one name-keyed entry that would otherwise serve stale HTML. Page edits
 *       use the targeted {@code evictPage}, never a site-wide {@code evictAll} (that is for chrome/master
 *       changes). The eviction is <b>not</b> called inline: every mutation publishes a {@link PageChangedEvent}
 *       and {@link PageCacheInvalidationListener} performs the two evictions — ONE eviction path. Spring events
 *       are synchronous, so the eviction has completed by the time the mutating call returns (the same
 *       "evict-before-return" guarantee as the old inline call), and the same event lets a cluster relay fan the
 *       edit out to peer nodes. Transient preview scratch pages (the reserved {@code rw-preview-} prefix) are
 *       excluded — they are per-request and never cluster-relevant.</li>
 * </ol>
 *
 * <p><b>Pending editorial work.</b> When a site requires review, an editor's change to a published page is kept
 * as a pending revision beside the page ({@link #saveRevision}, stored by {@link PendingRevisionStore}) and the
 * live files are untouched until it is approved. Deleting a page removes its pending work; renaming a page that
 * has any is refused.
 *
 * <p>Every path is resolved through {@link PathSafety#resolveConfined}, so a slug can never traverse out of
 * the tenant's templates directory. There is no {@code @Transactional}: this is the filesystem, not JDBC —
 * atomicity is per-file plus the meta-last/meta-first ordering.
 */
@Component
public class PageWriteService {

    private static final String TEMPLATES_DIR = "templates";
    private static final String META = ".meta.yml";
    private static final String HTML = ".html";
    private static final String THXML = ".th.xml";

    private final StorageLayout layout;
    private final YamlStore store;
    private final PageStore pages;
    private final TemplateCacheService templateCache;
    private final PageAuthoringValidator validator;
    private final ApplicationEventPublisher events;
    private final mx.quest.runway.log.SiteLogService siteLog; // nullable — audits content changes when present
    /** The page's pending editorial work ({@code templates/.pending/<slug>/}) — removed with the page, never renamed. */
    private final PendingRevisionStore pending;
    /**
     * Per-page monitors (striped) so two concurrent mutations of the same page can't interleave their
     * {@code .html}/{@code .th.xml}/{@code .meta.yml} writes and leave one file from each.
     *
     * <p>Two pages of any two sites can share a stripe, so a thread that holds one must never wait for another in an
     * order of its own: two such threads would wait for each other for good. Hence two rules. A preview's scratch
     * page takes none ({@link #exclusively}), because it is rendered while its real page's stripe is held; and an
     * operation over two pages takes both through {@link #withPageLocks}, always in the same order.
     */
    private final Object[] pageLocks = createLocks(64);
    /** One monitor per site (striped) for {@link #routed}. */
    private final Object[] routeLocks = createLocks(64);

    /**
     * Bare form for unit tests (no audit sink). A {@code null} publisher makes {@link #evict} fall back to
     * evicting the caches inline, so a test that constructs the service without a Spring context (and thus has
     * no {@link PageCacheInvalidationListener} wired) still sees the exact same eviction it always did.
     */
    public PageWriteService(StorageLayout layout, YamlStore store, PageStore pages,
                            TemplateCacheService templateCache, PageAuthoringValidator validator) {
        this(layout, store, pages, templateCache, validator, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PageWriteService(StorageLayout layout, YamlStore store, PageStore pages,
                            TemplateCacheService templateCache, PageAuthoringValidator validator,
                            ApplicationEventPublisher events,
                            mx.quest.runway.log.SiteLogService siteLog) {
        this.layout = Objects.requireNonNull(layout, "layout");
        this.store = Objects.requireNonNull(store, "store");
        this.pages = Objects.requireNonNull(pages, "pages");
        this.templateCache = Objects.requireNonNull(templateCache, "templateCache");
        this.validator = Objects.requireNonNull(validator, "validator");
        this.events = events;
        this.siteLog = siteLog;
        this.pending = new PendingRevisionStore(layout, store);
    }

    /**
     * Runs {@code action}, which checks that a page's address is free and then writes the page, while no other page of
     * the site does the same: two pages published at once on one address would each find it free. Always taken inside
     * the page's own monitor, never around one, and never while a page is rendered.
     */
    private <T> T routed(String siteId, java.util.function.Supplier<T> action) {
        synchronized (routeLocks[Math.floorMod(siteId.hashCode(), routeLocks.length)]) {
            return action.get();
        }
    }

    /** The store of pending editorial work (review state and pending revisions) for the pages this service writes. */
    public PendingRevisionStore pending() {
        return pending;
    }

    /**
     * Runs {@code action} holding the same per-page monitor every mutation of {@code (siteId, slug)} in this service
     * takes, so a multi-step editorial operation (check the review state, run the quality gate, write the live
     * files, drop the revision) cannot interleave with a concurrent save, delete or approval of the same page.
     * The monitor is re-entrant: {@code action} may call this service's own mutators for the same page.
     *
     * @return whatever {@code action} returns
     */
    public <T> T withPageLock(String siteId, String slug, java.util.function.Supplier<T> action) {
        // The write scope wraps the monitor: plugin event callbacks raised inside are delivered once it is released
        // (HostWriteScope), still before this call returns.
        try (HostWriteScope scope = HostWriteScope.enter()) {
            synchronized (lockFor(siteId, slug)) {
                return action.get();
            }
        }
    }

    /**
     * {@link #withPageLock} over two pages of a site: what moves a page from one id to another holds both, so nothing
     * is written to either between its checks and its writes. The monitors are taken in the order of their stripes,
     * whichever page is named first, so two of these can never wait for each other.
     *
     * @return whatever {@code action} returns
     */
    public <T> T withPageLocks(String siteId, String slug, String other, java.util.function.Supplier<T> action) {
        int one = stripe(siteId, slug);
        int two = stripe(siteId, other);
        try (HostWriteScope scope = HostWriteScope.enter()) {
            synchronized (pageLocks[Math.min(one, two)]) {
                synchronized (pageLocks[Math.max(one, two)]) { // the same monitor again when both share a stripe
                    return action.get();
                }
            }
        }
    }

    /**
     * Runs {@code action} under the page's monitor, or under none for a preview's scratch page: its id is unique to
     * the one call that writes, renders and deletes it, so there is nothing to serialize, and that call may already
     * hold the monitor of the page it previews.
     */
    private <T> T exclusively(String siteId, String slug, java.util.function.Supplier<T> action) {
        if (!isScratch(slug)) {
            return withPageLock(siteId, slug, action);
        }
        try (HostWriteScope scope = HostWriteScope.enter()) {
            return action.get();
        }
    }

    private static boolean isScratch(String slug) {
        return slug != null && slug.startsWith(PageAuthoringValidator.SCRATCH_SLUG_PREFIX);
    }

    /**
     * Whether the current thread holds the write monitor of {@code (siteId, slug)} — a test hook for the guarantee
     * that plugin event callbacks never run under a page lock. The monitors are striped, so this answers
     * for the stripe: {@code false} is exact, {@code true} may be a sibling page sharing it.
     */
    public boolean isPageLockHeldByCurrentThread(String siteId, String slug) {
        return Thread.holdsLock(lockFor(siteId, slug));
    }

    /**
     * Saves a <b>pending revision</b> of a published page — the live files are not touched, no page-changed event
     * fires and no cache is evicted, so the public page, its ETag and the sitemap stay exactly as they were. The
     * revision is validated exactly like a live save (route collision, unsafe path, missing master), so approving
     * it later cannot introduce a routing fault. Not audited here: the caller (the editorial workflow) journals
     * the submission.
     *
     * @throws PageAuthoringException if the revision fails the same validation a live save would, or the page
     *                                does not exist
     */
    public void saveRevision(String siteId, Page page, String html, String thxml) {
        String slug = requireSlug(page);
        Objects.requireNonNull(html, "html");
        if (pages.find(siteId, slug).isEmpty()) {
            throw new PageAuthoringException("no-such-page", "no such page: " + slug);
        }
        validator.validate(siteId, page);
        requireMasterIfLogic(templatesDir(siteId), page, thxml);
        synchronized (lockFor(siteId, slug)) {
            pending.writeRevision(siteId, page, html, thxml);
        }
    }

    /**
     * Writes (creates or overwrites) a page: validates, writes {@code .html} then {@code .th.xml} (or
     * removes a now-absent {@code .th.xml}), writes {@code .meta.yml} LAST, then evicts both caches.
     *
     * @param page the page to persist; its {@link Page#slug()} is the identity (must be set)
     * @param html the page body ({@code <slug>.html}); required
     * @param thxml the decoupled logic ({@code <slug>.th.xml}); {@code null}/blank removes it (a bare page)
     * @throws PageAuthoringException if the page fails validation (its master is missing, its slug/path is
     *                                unsafe or reserved, or it collides with a sibling's route)
     */
    public void save(String siteId, Page page, String html, String thxml) {
        save(siteId, page, html, thxml, AuditActor.current());
    }

    /** {@link #save(String, Page, String, String)}, audited as {@code actor}. */
    public void save(String siteId, Page page, String html, String thxml, AuditActor actor) {
        String slug = requireSlug(page);
        Objects.requireNonNull(html, "html");
        withPageLock(siteId, slug, () -> routed(siteId, () -> {
            check(siteId, page, thxml);
            doWrite(siteId, slug, templatesDir(siteId), page, html, thxml);
            return null;
        }));
        audit(siteId, slug, "page.saved", actor);
    }

    /**
     * The checks a {@link #save} makes before it writes, and nothing else.
     *
     * @throws PageAuthoringException as {@link #save} would
     */
    public void check(String siteId, Page page, String thxml) {
        validator.validate(siteId, page);
        requireMasterIfLogic(templatesDir(siteId), page, thxml);
    }

    /**
     * Creates a new page, refusing to overwrite an existing one (its meta already present).
     *
     * @throws PageAuthoringException if a page with this slug already exists, or validation fails
     */
    public void create(String siteId, Page page, String html, String thxml) {
        create(siteId, page, html, thxml, AuditActor.current());
    }

    /** {@link #create(String, Page, String, String)}, audited as {@code actor}. */
    public void create(String siteId, Page page, String html, String thxml, AuditActor actor) {
        withPageLock(siteId, requireSlug(page), () -> {
            checkCreate(siteId, page, thxml);
            save(siteId, page, html, thxml, actor);
            return null;
        });
    }

    /**
     * The checks a {@link #create} makes before it writes, and nothing else.
     *
     * @throws PageAuthoringException as {@link #create} would
     */
    public void checkCreate(String siteId, Page page, String thxml) {
        // The page's own rules first: an unsafe id must read as unsafe-slug, not reach the file system.
        requireNewId(page.slug());
        check(siteId, page, thxml);
        if (Files.exists(resolve(templatesDir(siteId), requireSlug(page) + META))) {
            throw new PageAuthoringException("already-exists", "a page already exists: " + page.slug());
        }
    }

    /** Whether the page has pending editorial work: it is in review, or has a pending revision. */
    public boolean hasPendingWork(String siteId, String slug) {
        return PathSafety.isSafeId(siteId) && PathSafety.isSafeId(slug) && pending.exists(siteId, slug);
    }

    /**
     * Deletes a page's three files, meta FIRST (so it stops routing immediately), then evicts both caches.
     *
     * @return {@code true} if a meta file was present and removed
     */
    public boolean delete(String siteId, String slug) {
        return delete(siteId, slug, AuditActor.current());
    }

    /** {@link #delete(String, String)}, audited as {@code actor}. */
    public boolean delete(String siteId, String slug, AuditActor actor) {
        if (!PathSafety.isSafeId(siteId) || !PathSafety.isSafeId(slug)) {
            return false;
        }
        // Audited inside the scope: plugin callbacks, which run when it ends, find the line written.
        try (HostWriteScope scope = HostWriteScope.enter()) {
            boolean removed = remove(siteId, slug);
            if (removed) {
                audit(siteId, slug, "page.deleted", actor);
            }
            return removed;
        }
    }

    /** Deletes the page's files and its pending work, and evicts it; writes no audit line. */
    private boolean remove(String siteId, String slug) {
        Path templates = templatesDir(siteId);
        return exclusively(siteId, slug, () -> { // serialized with a concurrent save of the same page
            boolean removed;
            Path meta = resolve(templates, slug + META); // meta first — page stops routing
            try {
                // The store keeps a lock per file it has written; a scratch page's files are never its business.
                removed = isScratch(slug) ? Files.deleteIfExists(meta) : store.delete(meta);
                Files.deleteIfExists(resolve(templates, slug + HTML));
                Files.deleteIfExists(resolve(templates, slug + THXML));
                if (!isScratch(slug)) {
                    pending.discard(siteId, slug); // a deleted page's review and pending revision go with it
                }
            } catch (IOException e) {
                throw new UncheckedIOException("deleting page " + siteId + "/" + slug, e);
            }
            evict(siteId, slug);
            return removed;
        });
    }

    /**
     * Records a content change to the site's audit log — scratch
     * preview pages skipped. No-op when there is no audit sink (unit tests) or the change was a preview. Written at
     * once ({@code auditNow}): the line is on disk before the caller learns that the page changed, so a flood of
     * other traffic cannot push it out of the log's queue.
     */
    private void audit(String siteId, String slug, String action, AuditActor actor) {
        if (siteLog == null || isScratch(slug)) {
            return;
        }
        siteLog.auditNow(siteId, actor.name(), action, actor.detail(slug));
    }

    /**
     * Renames a page: writes it under {@code toSlug}, re-pointing the default path when it was the derived
     * {@code /<fromSlug>} (a custom path is kept), and removes the old files. Everything {@link #checkRename} refuses
     * is refused before anything is touched, and both ids stay locked from the first check to the last write: an
     * edit of the page waits and then finds it gone, and nothing can be created under the new id meanwhile.
     *
     * @throws PageAuthoringException as {@link #checkRename}
     */
    public void rename(String siteId, String fromSlug, String toSlug) {
        rename(siteId, fromSlug, toSlug, AuditActor.current());
    }

    /** The rules for an id a page is given now; an older page whose id is longer than they allow stays editable. */
    private static void requireNewId(String slug) {
        if (!PathSafety.isStorableId(slug)) {
            throw new PageAuthoringException("unsafe-slug", "unsafe page id: " + slug);
        }
        if (isScratch(slug)) {
            throw new PageAuthoringException("reserved-slug", "the id prefix '"
                    + PageAuthoringValidator.SCRATCH_SLUG_PREFIX + "' is reserved for previews");
        }
    }

    /**
     * The checks a {@link #rename} makes before it writes, and nothing else.
     *
     * @return the page as the rename would leave it
     * @throws PageAuthoringException if the source is missing, {@code toSlug} is unsafe or taken, the page has pending
     *                                editorial work, its new address is another published page's, or its master is
     *                                missing
     */
    public Page checkRename(String siteId, String fromSlug, String toSlug) {
        Page from = pages.find(siteId, fromSlug)
                .orElseThrow(() -> new PageAuthoringException("no-such-page", "no page to rename: " + fromSlug));
        requireNewId(toSlug);
        if (Files.exists(resolve(templatesDir(siteId), toSlug + META))) {
            throw new PageAuthoringException("already-exists", "a page already exists: " + toSlug);
        }
        // Conservative: a page with pending editorial work (in review, or a pending revision) is not renamed. The
        // review is about a page at an address; moving it underneath an approver would leave the queue pointing at
        // nothing. Approve, send back and discard, or withdraw first.
        if (pending.exists(siteId, fromSlug)) {
            throw new PageAuthoringException("review-pending",
                    "the page has pending editorial work; resolve it before renaming: " + fromSlug);
        }
        // A rename is a change of ADDRESS, not of authorship — everything else travels with the page. Done
        // through the record's own transformation rather than rebuilt field by field here, because a rebuild
        // at this distance is how authorship was silently dropped once already.
        Page renamed = from.renamedTo(toSlug, ("/" + fromSlug).equals(from.path()) ? "/" + toSlug : from.path());
        // The page still answers at its old address, so it is left out of the pages the new one is compared with.
        validator.validate(siteId, renamed, fromSlug);
        requireMasterIfLogic(templatesDir(siteId), renamed, readLogic(siteId, fromSlug).orElse(null));
        return renamed;
    }

    /** {@link #rename(String, String, String)}, audited as {@code actor}. */
    public void rename(String siteId, String fromSlug, String toSlug, AuditActor actor) {
        withPageLocks(siteId, fromSlug, toSlug, () -> routed(siteId, () -> {
            Page renamed = checkRename(siteId, fromSlug, toSlug);
            Page from = pages.find(siteId, fromSlug)
                    .orElseThrow(() -> new PageAuthoringException("no-such-page", "no page to rename: " + fromSlug));
            String html = readBody(siteId, fromSlug)
                    .orElseThrow(() -> new PageAuthoringException("no-such-page", "page body missing: " + fromSlug));
            String thxml = readLogic(siteId, fromSlug).orElse(null);
            Path templates = templatesDir(siteId);
            // The old page goes FIRST: a rename keeps the page's route, so for a moment two published pages would
            // answer at one address, which is an error for whoever asks for it. If the new files then cannot be
            // written, the original is put back, so a failed rename loses nothing. The lock's write scope spans both
            // steps: plugin listeners see the two changes after both are done, never the page-less moment between.
            remove(siteId, fromSlug);
            try {
                doWrite(siteId, toSlug, templates, renamed, html, thxml);
            } catch (RuntimeException e) {
                doWrite(siteId, fromSlug, templates, from, html, thxml);
                throw e;
            }
            audit(siteId, fromSlug, "page.deleted", actor);
            audit(siteId, toSlug, "page.saved", actor);
            return null;
        }));
    }

    /**
     * Writes a transient <b>preview scratch</b> page, bypassing authoring validation — so a live preview
     * renders exactly what the author typed (a missing master, an unsaved draft, and all). The slug MUST be
     * under the reserved {@link PageAuthoringValidator#SCRATCH_SLUG_PREFIX}, so this can never write a real
     * routable page; callers make it unique per request and {@link #delete} it in a {@code finally}. Traversal
     * safety and cache eviction still apply. It takes no page monitor and is not forced to disk: the file lives as
     * long as one render, and after a crash {@link PreviewScratchSweeper} removes it.
     *
     * @throws PageAuthoringException if the slug is not under the reserved scratch prefix
     * @throws ScratchUnavailableException if the files cannot be written, which says nothing about the page
     */
    public void writeScratch(String siteId, Page page, String html, String thxml) {
        String slug = requireSlug(page);
        Objects.requireNonNull(html, "html");
        if (!isScratch(slug)) {
            throw new PageAuthoringException("reserved-slug",
                    "a scratch page must use the reserved '" + PageAuthoringValidator.SCRATCH_SLUG_PREFIX + "' prefix");
        }
        try {
            doWrite(siteId, slug, templatesDir(siteId), page, html, thxml);
        } catch (UncheckedIOException e) {
            throw new ScratchUnavailableException("writing a preview of a page of " + siteId, e.getCause());
        }
    }

    /**
     * Flips a page's draft/published state, rewriting only its {@code .meta.yml} (the body/logic are
     * untouched) and evicting the caches. Publishing ({@code draft=false}) re-validates so it can never
     * introduce a route collision with a sibling; a no-op when already in the requested state. A real flip is
     * recorded in the site's audit log as {@code page.published} / {@code page.unpublished} (a no-op is not).
     *
     * <p>The read-modify-write of the meta runs under the page's write monitor ({@link #withPageLock}), like every
     * other mutation here: an unpublish that arrives while an approval (or a save) of the same page is in progress
     * waits for it and then applies, instead of being silently overwritten by that operation's meta write, which
     * would leave the page live while the audit log said {@code page.unpublished}.
     *
     * @throws PageAuthoringException if the page is missing, or publishing would collide with a sibling route
     */
    public void setDraft(String siteId, String slug, boolean draft) {
        setDraft(siteId, slug, draft, AuditActor.current());
    }

    /** {@link #setDraft(String, String, boolean)}, audited as {@code actor}. */
    public void setDraft(String siteId, String slug, boolean draft, AuditActor actor) {
        boolean flipped = withPageLock(siteId, slug, () -> routed(siteId, () -> {
            Page page = pages.find(siteId, slug)
                    .orElseThrow(() -> new PageAuthoringException("no-such-page", "no such page: " + slug));
            if (page.draft() == draft) {
                return false;
            }
            // Same rule as rename: toggling visibility changes visibility and nothing else.
            Page updated = page.withDraft(draft);
            if (!draft) {
                validator.validate(siteId, updated); // publishing must not create an ambiguous route
            }
            try {
                store.write(resolve(templatesDir(siteId), slug + META), updated.withoutSlug());
            } catch (IOException e) {
                throw new UncheckedIOException("setting draft on " + siteId + "/" + slug, e);
            }
            evict(siteId, slug);
            return true;
        }));
        if (flipped) {
            audit(siteId, slug, draft ? "page.unpublished" : "page.published", actor);
        }
    }

    /** The raw {@code <slug>.html} source (for the editor), or empty if absent. */
    public Optional<String> readBody(String siteId, String slug) {
        return readSource(siteId, slug, HTML);
    }

    /** The raw {@code <slug>.th.xml} source (for the editor), or empty if the page has no decoupled logic. */
    public Optional<String> readLogic(String siteId, String slug) {
        return readSource(siteId, slug, THXML);
    }

    // --- internals ---------------------------------------------------------------------------------

    private void doWrite(String siteId, String slug, Path templates, Page page, String html, String thxml) {
        // Serialize per page: two authors saving the same slug at once would otherwise interleave the three
        // atomic renames and commit e.g. writer A's body with writer B's meta. meta stays LAST — the routable
        // anchor PageStore reads, so a page never becomes routable before its body/logic are in place.
        exclusively(siteId, slug, () -> {
            boolean scratch = isScratch(slug);
            try {
                Files.createDirectories(templates);
                put(resolve(templates, slug + HTML), html, scratch);
                Path logic = resolve(templates, slug + THXML);
                if (thxml != null && !thxml.isBlank()) {
                    put(logic, thxml, scratch);
                } else {
                    Files.deleteIfExists(logic);
                }
                Path meta = resolve(templates, slug + META); // meta LAST — the anchor
                if (scratch) {
                    ByteArrayOutputStream yaml = new ByteArrayOutputStream();
                    Yaml.write(yaml, page.withoutSlug());
                    Files.write(meta, yaml.toByteArray());
                } else {
                    store.write(meta, page.withoutSlug());
                }
            } catch (IOException e) {
                throw new UncheckedIOException("writing page " + siteId + "/" + slug, e);
            }
            evict(siteId, slug);
            return null;
        });
    }

    /** Writes a source: for good, or without waiting for the disk when it only lives as long as a render. */
    private static void put(Path file, String text, boolean scratch) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (scratch) {
            Files.write(file, bytes);
        } else {
            AtomicFiles.write(file, bytes);
        }
    }

    private static Object[] createLocks(int stripes) {
        Object[] locks = new Object[stripes];
        for (int i = 0; i < stripes; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    /** The stripe monitor guarding mutations of {@code (siteId, slug)} — same key ⇒ same monitor. */
    private Object lockFor(String siteId, String slug) {
        return pageLocks[stripe(siteId, slug)];
    }

    /**
     * The index of that monitor. Any text has one, an id no page can have included: whether the id is valid and names
     * a page is for the action under the lock to say.
     */
    private int stripe(String siteId, String slug) {
        return Math.floorMod(Objects.hash(siteId, slug), pageLocks.length);
    }

    /** A page that carries decoupled logic pulls its master's chrome seams, so the master must exist. */
    private void requireMasterIfLogic(Path templates, Page page, String thxml) {
        if (thxml == null || thxml.isBlank()) {
            return; // a bare/standalone page pulls no master
        }
        Path masterHtml = PathSafety.resolveConfined(templates, page.template() + HTML);
        if (!Files.isRegularFile(masterHtml)) {
            throw new PageAuthoringException("missing-master",
                    "the master '" + page.template() + "' does not exist");
        }
    }

    private Optional<String> readSource(String siteId, String slug, String suffix) {
        if (!PathSafety.isSafeId(siteId) || !PathSafety.isSafeId(slug)) {
            return Optional.empty();
        }
        Path file = resolve(templatesDir(siteId), slug + suffix);
        try {
            return Files.isRegularFile(file)
                    ? Optional.of(Files.readString(file, StandardCharsets.UTF_8))
                    : Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException("reading source " + siteId + "/" + slug + suffix, e);
        }
    }

    /**
     * Drops the mutated page from both caches by publishing a {@link PageChangedEvent} —
     * {@link PageCacheInvalidationListener} performs the eviction, so there is ONE eviction path (which a
     * cluster relay can also observe to fan the edit out to peer nodes). Publication is synchronous, so the
     * eviction has completed before this returns.
     *
     * <p>Two carve-outs preserve exact prior behaviour: (1) a transient preview scratch page (the reserved
     * {@code rw-preview-} prefix) is never broadcast — it is per-request, listing-excluded and not
     * cluster-relevant, but its caches are still evicted inline so a fresh preview never serves a stale parse;
     * (2) when there is no publisher (the bare unit-test constructor, which has no listener wired) the eviction
     * falls back to the inline calls the write path used before — same effect, no event.
     */
    private void evict(String siteId, String slug) {
        if (events == null || isScratch(slug)) {
            pages.evict(siteId, slug);
            templateCache.evictPage(siteId, slug);
            return;
        }
        events.publishEvent(new PageChangedEvent(siteId, slug));
    }

    private Path templatesDir(String siteId) {
        if (!PathSafety.isSafeId(siteId)) {
            throw new PageAuthoringException("unsafe-slug", "unsafe tenancy id: " + siteId);
        }
        return layout.siteDir(siteId).resolve(TEMPLATES_DIR);
    }

    private static Path resolve(Path templates, String fileName) {
        return PathSafety.resolveConfined(templates, fileName);
    }

    private static String requireSlug(Page page) {
        Objects.requireNonNull(page, "page");
        if (page.slug() == null) {
            throw new PageAuthoringException("unsafe-slug", "the page has no slug");
        }
        return page.slug();
    }
}
