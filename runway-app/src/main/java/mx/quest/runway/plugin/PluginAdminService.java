package mx.quest.runway.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import mx.quest.runway.storage.AtomicFiles;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.Zips;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * The on-disk plugin lifecycle and the drift read model behind the operator's plugin-management screen. It is
 * the <b>authority for the next boot</b>: every mutation (install / enable / disable / uninstall) changes the
 * {@code external/plugins} tree, and {@link #list()} predicts what that tree would load by running the
 * <b>same</b> discovery + {@link PluginResolution} the loader uses at startup — so the "Blocked" badge can
 * never disagree with what would actually load. It is <b>not</b> a hot-reloader: nothing here touches the live
 * context (restart-to-install is the locked decision), so every change shows as drift until a restart.
 *
 * <p>The read model joins two views: the <b>frozen runtime</b> ({@link PluginManager#installed()} — what loaded
 * <em>this</em> boot) and a <b>fresh disk read</b> (what would load <em>next</em> boot). Their difference is the
 * drift that lights the "restart required" banner.
 *
 * <p>All mutations are kernel-owned and operate only under the plugins root resolved traversal-safely by
 * {@link StorageLayout#pluginDir(String)}; an id that is unsafe or would escape the root is rejected before any
 * filesystem touch. They run one at a time ({@link #exclusively}), and a folder is put in place or taken away by
 * rename ({@link PluginFolders}), so none leaves a half-written plugin. Authority to <em>call</em> these methods is
 * enforced by the caller (a platform op reserved to the application master/wildcard admin); this service assumes an
 * already-authorized caller.
 */
@Service
public class PluginAdminService {

    private static final Logger log = LoggerFactory.getLogger(PluginAdminService.class);
    private static final String DESCRIPTOR = "plugin.yml";
    private static final String TEMPLATES = "templates";
    private static final String ADMIN_FRAGMENT = "admin.html";
    private static final String APP_ADMIN_FRAGMENT = "admin-app.html";

    private final StorageLayout layout;
    private final RunningPlugins runningPlugins;
    /** Per-entry decompression cap for an uploaded plugin archive — bounds a zip bomb while comfortably fitting a
     *  bundled library jar (default 128 MiB). Operator-gated, so the default is generous; override if needed. */
    private final long maxEntryBytes;
    /** The most entries an uploaded plugin archive may hold: a plugin is a jar, its descriptor and a few files. */
    static final int MAX_ARCHIVE_ENTRIES = 10_000;
    /** The archive's whole unpacked size may be at most this many times the per-entry cap (default 1 GiB). */
    static final int TOTAL_ENTRY_MULTIPLE = 8;
    /** How much of an archive's {@code plugin.yml} {@link #archivedId} reads. */
    private static final long MAX_DESCRIPTOR_BYTES = 1024 * 1024;

    /** One plugin change at a time: the console and the admin API share it. */
    private final ReentrantLock changes = new ReentrantLock();
    private final PluginFolders folders = new PluginFolders();

    /** This boot's contained failures and refused contributions per plugin; {@code null} outside a context. */
    private final ContributionGuard guard;
    /** This boot's compliance warnings per plugin; {@code null} outside a context. */
    private final PluginCompliance compliance;

    /** The form without this boot's health data (unit tests). */
    public PluginAdminService(StorageLayout layout, RunningPlugins runningPlugins, long maxEntryBytes) {
        this(layout, runningPlugins, maxEntryBytes, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PluginAdminService(StorageLayout layout, RunningPlugins runningPlugins,
            @Value("${runway.plugins.max-entry-bytes:134217728}") long maxEntryBytes, ContributionGuard guard,
            PluginCompliance compliance) {
        this.layout = layout;
        this.runningPlugins = runningPlugins;
        this.maxEntryBytes = maxEntryBytes;
        this.guard = guard;
        this.compliance = compliance;
    }

    /**
     * What the next boot would load: the loader's own pre-resolution refusals (quarantine markers — read without
     * clearing stale ones, so this read model never changes the disk — and the linkage scanner's), the same
     * {@link PluginResolution} the loader runs, then the loader's before-refresh surface check over the loadable set
     * and, if it refused any, the resolution once more. One code path with the loader, so the badge cannot disagree.
     */
    private PluginResolution.Result resolveNextBoot(List<LoadedPlugin> discovered, Set<String> linksHost) {
        Map<String, String> preBlocked = new LinkedHashMap<>(
                PluginQuarantine.blocked(layout.external(), discovered, false));
        PluginContextInitializer.scanLinkage(discovered, PluginAdminService.class.getClassLoader(), preBlocked,
                linksHost, false);
        PluginResolution.Result resolution = PluginResolution.resolve(discovered, preBlocked);
        Map<String, String> surface = surfaceRefusals(resolution.loadable());
        if (surface.isEmpty()) {
            return resolution;
        }
        surface.forEach(preBlocked::putIfAbsent);
        return PluginResolution.resolve(discovered, preBlocked);
    }

    /** The last surface-check result, keyed by the fingerprint of every jar it loaded (the check loads classes). */
    private record SurfaceMemo(List<String> fingerprint, Map<String, String> refusals) {
    }

    private volatile SurfaceMemo surfaceMemo;

    /**
     * The before-refresh surface check over {@code loadable}, as the loader runs it — through a throwaway class loader
     * (closed afterwards) — remembered until any jar of the set changes, so viewing the plugins screen does not reload
     * plugin classes on every visit.
     */
    private Map<String, String> surfaceRefusals(List<LoadedPlugin> loadable) {
        List<String> fingerprint = PluginContextInitializer.jarFingerprint(loadable);
        SurfaceMemo memo = surfaceMemo;
        if (memo != null && memo.fingerprint().equals(fingerprint)) {
            return memo.refusals();
        }
        Map<String, String> refusals = PluginContextInitializer.surfaceRefusalsInThrowawayLoader(loadable,
                PluginAdminService.class.getClassLoader());
        surfaceMemo = new SurfaceMemo(fingerprint, Map.copyOf(refusals));
        return refusals;
    }

    // ---- read model -------------------------------------------------------------------------------------

    /**
     * Every installed plugin folder as a {@link PluginInstallation} row, id-sorted, joining the frozen runtime
     * (loaded this boot) with a fresh disk read + resolution (loadable / blocked next boot). Rows also include
     * any plugin that is running this boot but whose folder is gone (a pending uninstall), so the operator sees
     * it will unload on restart.
     */
    public List<PluginInstallation> list() {
        Path root = layout.plugins();
        Set<String> folders = PluginLoader.installedPluginIds(root);
        List<LoadedPlugin> discovered = PluginLoader.discover(root);          // enabled + valid, next-boot candidates
        Set<String> linkage = new java.util.HashSet<>();
        PluginResolution.Result resolution = resolveNextBoot(discovered, linkage);
        Set<String> loadableNext = ids(resolution.loadable());
        Map<String, String> blockedNext = resolution.blocked();
        Set<String> runningNow = ids(runningPlugins.installed());
        Map<String, List<String>> requiredBy = dependentsByTarget(discovered);

        Set<String> allIds = new TreeSet<>(folders);
        allIds.addAll(runningNow); // a removed-but-still-running plugin is a real row (pending uninstall)

        List<PluginInstallation> rows = new ArrayList<>(allIds.size());
        for (String id : allIds) {
            rows.add(row(root, id, folders.contains(id), runningNow.contains(id),
                    loadableNext.contains(id), blockedNext.get(id), requiredBy.getOrDefault(id, List.of()),
                    linkage.contains(id)));
        }
        return List.copyOf(rows);
    }

    private PluginInstallation row(Path root, String id, boolean present, boolean loaded,
                                   boolean loadableNext, String blockedReason, List<String> requiredBy,
                                   boolean linksHost) {
        Classification classification = present ? classify(root, id) : Classification.absentButRunning();
        boolean enabledOnDisk = classification.enabled();
        boolean wellFormed = classification.wellFormed();
        // The next-boot fate of this folder: it would be running iff it is in the loadable set.
        boolean drift = loadableNext != loaded;

        PluginStatus status;
        if (present && !wellFormed) {
            status = PluginStatus.MALFORMED;
        } else if (blockedReason != null) {
            status = PluginStatus.BLOCKED;
        } else if (present && !enabledOnDisk) {
            status = PluginStatus.DISABLED;
        } else if (loaded && !drift) {
            status = PluginStatus.LOADED;
        } else {
            status = PluginStatus.PENDING; // newly added / re-enabled / removed-while-running
        }
        boolean hasSettings = classification.descriptor() != null
                && !classification.descriptor().settings().isEmpty();
        ContributionGuard.PluginHealth health = loaded && guard != null ? guard.health(id)
                : ContributionGuard.PluginHealth.CLEAN;
        List<String> warnings = loaded && compliance != null ? compliance.warnings(id) : List.of();
        // From the marker, not from the blocked reason: a quarantined plugin that is also disabled is not a candidate
        // for the next boot, so it has no reason, but it would be blocked as soon as it is enabled.
        boolean quarantined = present && wellFormed && PluginQuarantine.read(layout.external(), id)
                .filter(marker -> PluginQuarantine.isBuild(marker, classification.descriptor(), root.resolve(id)))
                .isPresent();
        return new PluginInstallation(id, classification.name(id), classification.version(), enabledOnDisk,
                wellFormed, loaded, present, blockedReason, classification.malformedReason(), requiredBy,
                status, drift, hasSettings, EssentialAllowlist.contains(id), health.failures(), health.lastError(),
                health.lastErrorAt(), health.degraded(), warnings, linksHost, quarantined);
    }

    /** Whether the next boot would load a different set of plugins than is running now (the drift banner). */
    public boolean restartRequired() {
        Path root = layout.plugins();
        Set<String> loadableNext = ids(resolveNextBoot(PluginLoader.discover(root), new java.util.HashSet<>())
                .loadable());
        Set<String> runningNow = ids(runningPlugins.installed());
        return !loadableNext.equals(runningNow);
    }

    /** The ids of enabled, valid plugins that {@code requires:} {@code id} — uninstalling it would block them. */
    public List<String> requiredBy(String id) {
        return dependentsByTarget(PluginLoader.discover(layout.plugins())).getOrDefault(id, List.of());
    }

    /**
     * Whether the plugin ships an <b>admin fragment</b> ({@code templates/admin.html}) — the optional
     * status/actions panel the console renders below the plugin's per-tenant settings form (fed by the plugin's
     * own beans via {@code __plugin__/<id>/admin}). Convention over a descriptor key; the id is traversal-safe.
     * Only a plugin running this boot counts: see {@link #adminFragmentNotRunning} for one that is not yet.
     */
    public boolean hasAdminFragment(String id) {
        return runningPluginShips(id, ADMIN_FRAGMENT);
    }

    /**
     * Whether the plugin ships an <b>application-realm</b> admin fragment ({@code templates/admin-app.html}) — the
     * panel the <b>app-level</b> plugin settings page ({@code /__app/plugins/<id>/settings}) renders below the
     * generic form. This is a REALM-SCOPED variant of {@link #hasAdminFragment}: a plain {@code admin.html} is
     * tenant-oriented (it renders on the per-site settings page), so the app page must key off a distinct file —
     * otherwise a plugin's per-tenant panel would leak into the application console (and, for a security plugin like
     * {@code protection}, its app-level operator-login config would render on a tenant route). Convention over a
     * descriptor key; the id is traversal-safe. Only a plugin running this boot counts, as for {@link #hasAdminFragment}.
     */
    public boolean hasAppAdminFragment(String id) {
        return runningPluginShips(id, APP_ADMIN_FRAGMENT);
    }

    /**
     * Whether the installed plugin {@code id} ships an admin fragment ({@code admin-app.html} when {@code appRealm},
     * else {@code admin.html}) that cannot render because the plugin is not running this boot: uploaded or updated
     * since the last restart, disabled, or blocked. The settings page then says where its panel went instead of
     * leaving a gap. Both answers are false for a plugin that ships no such fragment.
     */
    public boolean adminFragmentNotRunning(String id, boolean appRealm) {
        String file = appRealm ? APP_ADMIN_FRAGMENT : ADMIN_FRAGMENT;
        return Files.isRegularFile(layout.pluginDir(id).resolve(TEMPLATES).resolve(file))
                && !runningPluginShips(id, file);
    }

    /**
     * Whether the RUNNING plugin {@code id} has {@code templates/<file>} in its install dir. A fragment renders
     * through {@code PluginTemplateResolver}, which resolves only a loaded plugin's templates, so a file on disk is
     * not enough: a plugin uploaded but not yet loaded (the next restart loads it) would otherwise fail the whole
     * settings page. The id is checked traversal-safe first.
     */
    private boolean runningPluginShips(String id, String file) {
        layout.pluginDir(id); // throws on an unsafe id
        for (LoadedPlugin plugin : runningPlugins.installed()) {
            if (plugin.id().equals(id)) {
                return Files.isRegularFile(plugin.installDir().resolve(TEMPLATES).resolve(file));
            }
        }
        return false;
    }

    /**
     * The parsed descriptor of an installed plugin (well-formed or not), or empty when no such folder exists —
     * the source of the {@code settings:} schema the settings form renders. The id is resolved traversal-safely.
     */
    public java.util.Optional<PluginDescriptor> descriptor(String id) {
        Path folder = layout.pluginDir(id); // throws on an unsafe id
        Path descriptorFile = folder.resolve(DESCRIPTOR);
        if (!Files.isRegularFile(descriptorFile)) {
            return java.util.Optional.empty();
        }
        try {
            return java.util.Optional.of(parse(descriptorFile));
        } catch (RuntimeException unreadable) {
            return java.util.Optional.empty();
        }
    }

    // ---- mutations --------------------------------------------------------------------------------------

    /**
     * Installs (or upgrades) a plugin from an uploaded zip whose contents are the plugin folder — its
     * {@code plugin.yml} at the archive root or under a single wrapping directory, alongside the jar(s) and any
     * {@code lib/ templates/ static/ i18n/}. The descriptor is parsed and validated <b>before</b> anything is
     * committed; the content is then placed at {@code external/plugins/<id>/} (the id taken from the descriptor,
     * so the folder name always equals the id — the loader's hard rule), replacing a prior install of the same
     * id. The plugin does <b>not</b> load until the next restart.
     *
     * <p>An upgrade keeps the plugin <b>enabled or disabled</b> as it was: that is the operator's choice, of which the
     * package's own {@code plugin.yml} knows nothing, so its {@code enabled:} line is set as the installed one's was. On
     * a first install the package decides. A quarantine marker is
     * cleared only when it is about another build (another version or other jars): the build that broke a start stays
     * quarantined when it is installed again.
     *
     * <p>An archive whose id is an <b>essential</b> one ({@link EssentialAllowlist}) is refused before anything is
     * moved: the essential plugin's exemptions (no linkage scan or surface check, cannot be disabled or uninstalled,
     * its failure takes every tenant page to 503) are claimed by id, so the only copy the platform treats as essential
     * is the one the Runway installer/seed delivers.
     *
     * @return the descriptor as installed; its {@link PluginDescriptor#isEnabled()} says whether the next start loads
     *         the plugin
     * @throws IllegalArgumentException if the archive has no {@code plugin.yml}, the descriptor is invalid or names an
     *                                  essential plugin, or an entry path would escape the extraction root (zip-slip)
     * @throws UncheckedIOException     if the server could not write its files; the prior version is then in place
     */
    public PluginDescriptor install(InputStream zip) {
        return install(zip, id -> { });
    }

    /**
     * {@link #install(InputStream)}, asking {@code allowed} with the archive's plugin id before anything installed is
     * touched, under the lock of {@link #exclusively}: whatever it throws stops the install and leaves this method.
     */
    public PluginDescriptor install(InputStream zip, Consumer<String> allowed) {
        Path staging = createTempDir("runway-plugin-install");
        try {
            extractZip(zip, staging);
            Path descriptorFile = checkedDescriptor(staging);
            PluginDescriptor descriptor = parse(descriptorFile);
            Path target = layout.pluginDir(descriptor.id()); // traversal-safe; id already validated safe
            // The new version is built whole beside the installed one, outside the lock (a copy may take a while);
            // the change itself is two renames.
            Path work = folders.open(layout.plugins(), descriptor.id());
            try {
                Path incoming = folders.stage(descriptorFile.getParent(), work);
                return exclusively(() -> {
                    allowed.accept(descriptor.id());
                    folders.recover(layout.plugins());
                    boolean enabled = enabledOnceInstalled(descriptor);
                    if (enabled != descriptor.isEnabled()) {
                        writeEnabled(incoming.resolve(DESCRIPTOR), descriptor.id(), enabled);
                    }
                    PluginDescriptor installed = parse(incoming.resolve(DESCRIPTOR));
                    folders.swapIn(work, target);
                    folders.clearOldStaging(layout.plugins(), descriptor.id());
                    clearOutdatedQuarantine(installed, target);
                    log.info("installed plugin '{}' v{}{} (applies on restart)", installed.id(), installed.version(),
                            installed.isEnabled() ? "" : ", disabled");
                    return installed;
                });
            } finally {
                folders.close(work);
            }
        } finally {
            folders.deleteQuietly(staging);
        }
    }

    /** Deletes {@code installed}'s quarantine marker unless it is about this very build. */
    private void clearOutdatedQuarantine(PluginDescriptor installed, Path folder) {
        if (PluginQuarantine.read(layout.external(), installed.id())
                .filter(marker -> PluginQuarantine.isBuild(marker, installed, folder)).isPresent()) {
            log.warn("plugin '{}' v{} is the build that broke an earlier start: it stays quarantined until Retry",
                    installed.id(), installed.version());
        } else if (PluginQuarantine.clear(layout.external(), installed.id())) {
            log.info("cleared the quarantine marker of plugin '{}' (another build was installed)", installed.id());
        }
    }

    /**
     * Whether the plugin {@code packaged} describes is enabled once installed: as the installed one is, on or off, since
     * that is the operator's choice; for a first install, as the package says.
     */
    public boolean enabledOnceInstalled(PluginDescriptor packaged) {
        return descriptor(packaged.id()).map(PluginDescriptor::isEnabled).orElse(packaged.isEnabled());
    }

    /**
     * Runs {@code change} with no other plugin change of this node at the same time. Every change here takes this lock
     * itself; a caller that checks a plugin's state before changing it holds it around both.
     */
    public <T> T exclusively(Supplier<T> change) {
        changes.lock();
        try {
            return change.get();
        } finally {
            changes.unlock();
        }
    }

    /**
     * The id of the plugin in {@code archive}, read from its {@code plugin.yml} without unpacking the rest; empty when
     * there is none to read (an install then says why).
     */
    public java.util.Optional<String> archivedId(Path archive) {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            ZipEntry descriptor = null;
            Path found = null;
            for (ZipEntry entry : java.util.Collections.list(zip.entries())) {
                Path path = Path.of(entry.getName()).normalize();
                if (entry.isDirectory() || path.getNameCount() > 2 || !path.endsWith(DESCRIPTOR)) {
                    continue;
                }
                // As findDescriptor: at the root, else in the first wrapping folder by name (the folders are compared,
                // not the whole paths: "a" comes before "a-b", but "a/plugin.yml" after "a-b/plugin.yml").
                if (found == null || path.getNameCount() < found.getNameCount()
                        || path.getNameCount() == 2 && found.getNameCount() == 2
                        && path.getName(0).compareTo(found.getName(0)) < 0) {
                    descriptor = entry;
                    found = path;
                }
            }
            if (descriptor == null) {
                return java.util.Optional.empty();
            }
            try (InputStream in = zip.getInputStream(descriptor)) {
                return java.util.Optional.ofNullable(PluginDescriptor.read(
                        new java.io.ByteArrayInputStream(Zips.readBounded(in, MAX_DESCRIPTOR_BYTES))).id());
            }
        } catch (IOException | RuntimeException unreadable) {
            return java.util.Optional.empty();
        }
    }

    /**
     * The descriptor {@link #install} would install from {@code zip}, with every check {@code install} makes (a
     * {@code plugin.yml}, a valid descriptor, not an essential plugin's id, no entry escaping the extraction root),
     * changing nothing: the archive is extracted to a temporary folder that is deleted before this returns.
     *
     * @throws IllegalArgumentException as {@link #install}
     */
    public PluginDescriptor inspect(InputStream zip) {
        Path staging = createTempDir("runway-plugin-inspect");
        try {
            extractZip(zip, staging);
            return parse(checkedDescriptor(staging));
        } finally {
            folders.deleteQuietly(staging);
        }
    }

    /** The extracted archive's {@code plugin.yml}, checked as an install checks it. */
    private Path checkedDescriptor(Path staging) {
        Path descriptorFile = findDescriptor(staging);
        if (descriptorFile == null) {
            throw new IllegalArgumentException("uploaded archive contains no " + DESCRIPTOR);
        }
        PluginDescriptor descriptor = parse(descriptorFile);
        descriptor.validate(); // throws with a precise reason on a bad id/version/requirement/realm
        if (EssentialAllowlist.contains(descriptor.id())) {
            // The essential exemptions (no linkage scan, no surface checks, cannot be disabled or uninstalled,
            // fail-closed 503 when it fails) are claimed by id alone; an upload must never acquire them.
            throw new IllegalArgumentException("plugin '" + descriptor.id() + "' is Runway's essential "
                    + "security-floor plugin; it is delivered with each Runway release by the installer, never "
                    + "uploaded from the console. To repair or replace it, copy seed/plugins/" + descriptor.id()
                    + "/ from the Runway home over external/plugins/" + descriptor.id() + "/ (or re-run the "
                    + "release's installer) and restart");
        }
        return descriptorFile;
    }

    /**
     * Enables or disables a plugin by rewriting the single {@code enabled:} line in its {@code plugin.yml}
     * (preserving every other line and comment verbatim), appending the key if absent. Applies on restart.
     *
     * @throws IllegalArgumentException if the id is unsafe/escapes the root, no such plugin folder exists, or the
     *                                  plugin is an essential security-floor plugin being disabled
     */
    public void setEnabled(String id, boolean enabled) {
        if (!enabled && EssentialAllowlist.contains(id)) {
            throw new IllegalArgumentException("plugin '" + id + "' is an essential security-floor plugin and "
                    + "cannot be disabled — it provides the platform's abuse/brute-force protection");
        }
        exclusively(() -> {
            Path descriptorFile = requireFolder(id).resolve(DESCRIPTOR);
            if (!Files.isRegularFile(descriptorFile)) {
                throw new IllegalArgumentException("plugin '" + id + "' has no " + DESCRIPTOR);
            }
            writeEnabled(descriptorFile, id, enabled);
            log.info("plugin '{}' {} (applies on restart)", id, enabled ? "enabled" : "disabled");
            return null;
        });
    }

    /** Sets the one top-level {@code enabled:} line of a {@code plugin.yml}, leaving every other line as it is. */
    private static void writeEnabled(Path descriptorFile, String id, boolean enabled) {
        List<String> lines = readLines(descriptorFile);
        String replacement = "enabled: " + enabled;
        boolean replaced = false;
        for (int i = 0; i < lines.size(); i++) {
            // Only a TOP-LEVEL enabled: (no leading indentation) — never a nested `enabled:` under, say, a
            // settings entry, which this would otherwise corrupt (it matched the first such line anywhere).
            if (lines.get(i).matches("(?i)enabled\\s*:.*")) {
                lines.set(i, replacement);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            lines.add(replacement);
        }
        byte[] content = (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8);
        requireReadsAs(content, id, enabled);
        try {
            AtomicFiles.write(descriptorFile, content);
        } catch (IOException e) {
            throw new UncheckedIOException("writing " + descriptorFile, e);
        }
    }

    /** Refuses a rewrite that would not say what was asked: a file in YAML's bracket form has no line to set. */
    private static void requireReadsAs(byte[] content, String id, boolean enabled) {
        PluginDescriptor rewritten;
        try {
            rewritten = PluginDescriptor.read(new java.io.ByteArrayInputStream(content));
        } catch (RuntimeException unreadable) {
            rewritten = null;
        }
        if (rewritten == null || rewritten.isEnabled() != enabled) {
            throw new IllegalArgumentException("the " + DESCRIPTOR + " of plugin '" + id + "' is written in a form "
                    + "whose enabled: line cannot be set; add a line 'enabled: " + enabled + "' to it by hand");
        }
    }

    /**
     * <b>Retry</b> a quarantined plugin: deletes its quarantine marker, so the next boot tries to wire it again.
     * If it still breaks the startup, it is quarantined again (and the platform relaunches without it).
     *
     * @return whether a marker existed
     * @throws IllegalArgumentException if the id is unsafe
     */
    public boolean retry(String id) {
        if (!PathSafety.isSafeId(id)) {
            throw new IllegalArgumentException("unsafe plugin id: " + id);
        }
        boolean cleared = exclusively(() -> PluginQuarantine.clear(layout.external(), id));
        if (cleared) {
            log.info("cleared the quarantine marker of plugin '{}' — it will be tried again on the next boot", id);
        }
        return cleared;
    }

    /** Whether {@code id} has a quarantine marker, which {@link #retry} would clear, whatever its state is. */
    public boolean hasQuarantineMarker(String id) {
        return PluginQuarantine.marked(layout.external(), id);
    }

    /**
     * Removes a plugin's install folder, whole or not at all. App-level settings
     * ({@code external/plugin-settings/<id>.yml}) and tenant-generated data live <b>outside</b> the install dir and
     * are intentionally <b>not</b> touched, so a later reinstall resumes with its configuration. Applies on restart.
     *
     * @throws IllegalArgumentException if the id is unsafe/escapes the root, no such plugin folder exists, or the
     *                                  plugin is an essential security-floor plugin
     */
    public void uninstall(String id) {
        if (EssentialAllowlist.contains(id)) {
            throw new IllegalArgumentException("plugin '" + id + "' is an essential security-floor plugin and "
                    + "cannot be uninstalled from the console");
        }
        exclusively(() -> {
            folders.remove(layout.plugins(), id, requireFolder(id));
            log.info("uninstalled plugin '{}' (applies on restart)", id);
            return null;
        });
    }

    // ---- internals --------------------------------------------------------------------------------------

    /** The disk classification of one present folder: does it parse/validate, is it enabled, and its labels. */
    private record Classification(boolean wellFormed, boolean enabled, PluginDescriptor descriptor,
                                  String malformedReason) {
        static Classification absentButRunning() {
            // Running this boot but its folder is gone: it loaded, so it was well-formed, and no folder says enabled
            // any more; the row is flagged via present=false / drift and shows as PENDING (uninstall).
            return new Classification(true, false, null, null);
        }

        String name(String id) {
            return descriptor != null && descriptor.name() != null && !descriptor.name().isBlank()
                    ? descriptor.name() : id;
        }

        String version() {
            return descriptor != null && descriptor.version() != null ? descriptor.version() : "?";
        }
    }

    private Classification classify(Path root, String id) {
        Path descriptorFile = root.resolve(id).resolve(DESCRIPTOR);
        if (!Files.isRegularFile(descriptorFile)) {
            return new Classification(false, false, null, "no " + DESCRIPTOR);
        }
        PluginDescriptor descriptor;
        try {
            descriptor = parse(descriptorFile);
        } catch (RuntimeException e) {
            return new Classification(false, false, null, "unreadable " + DESCRIPTOR + ": " + rootMessage(e));
        }
        try {
            descriptor.validate();
        } catch (RuntimeException e) {
            return new Classification(false, descriptor.isEnabled(), descriptor, rootMessage(e));
        }
        if (!descriptor.id().equals(id)) {
            return new Classification(false, descriptor.isEnabled(), descriptor,
                    "descriptor id '" + descriptor.id() + "' ≠ folder name '" + id + "'");
        }
        return new Classification(true, descriptor.isEnabled(), descriptor, null);
    }

    /** target id → ids of enabled, valid plugins whose {@code requires:} names it. */
    private static Map<String, List<String>> dependentsByTarget(List<LoadedPlugin> discovered) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (LoadedPlugin plugin : discovered) {
            for (PluginRequirement requirement : plugin.descriptor().requirements()) {
                out.computeIfAbsent(requirement.id(), k -> new ArrayList<>()).add(plugin.id());
            }
        }
        out.replaceAll((target, dependents) -> {
            dependents.sort(Comparator.naturalOrder());
            return List.copyOf(dependents);
        });
        return out;
    }

    private Path requireFolder(String id) {
        Path folder = layout.pluginDir(id); // throws on unsafe/escaping id
        if (!Files.isDirectory(folder)) {
            throw new IllegalArgumentException("no plugin installed with id '" + id + "'");
        }
        return folder;
    }

    private static PluginDescriptor parse(Path descriptorFile) {
        try (InputStream in = Files.newInputStream(descriptorFile)) {
            return PluginDescriptor.read(in);
        } catch (IOException e) {
            throw new UncheckedIOException("reading " + descriptorFile, e);
        }
    }

    private static Set<String> ids(List<LoadedPlugin> plugins) {
        Set<String> ids = new java.util.HashSet<>();
        plugins.forEach(plugin -> ids.add(plugin.id()));
        return ids;
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.toString() : root.getMessage();
    }

    // ---- filesystem helpers (zip-slip-safe) -------------------------------------------------------------

    /**
     * Unpacks an uploaded archive under {@code destRoot}, refusing an entry that escapes it and bounding what the
     * unpacking may write: each entry to {@code maxEntryBytes}, the whole archive to {@value #TOTAL_ENTRY_MULTIPLE}
     * times that, and the count to {@value #MAX_ARCHIVE_ENTRIES} entries. A small upload of many highly compressed
     * entries would otherwise fill the temporary folder, each entry staying under its own cap.
     *
     * @throws IllegalArgumentException for an archive that cannot be unpacked
     * @throws UncheckedIOException     when the server cannot write its temporary files
     */
    private void extractZip(InputStream zip, Path destRoot) {
        Path normalizedRoot = destRoot.toAbsolutePath().normalize();
        long budget = maxEntryBytes * TOTAL_ENTRY_MULTIPLE;
        int entries = 0;
        try (ZipInputStream zin = new ZipInputStream(zip, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                if (++entries > MAX_ARCHIVE_ENTRIES) {
                    throw new IllegalArgumentException("the archive holds more than " + MAX_ARCHIVE_ENTRIES
                            + " entries");
                }
                Path resolved = normalizedRoot.resolve(entry.getName()).normalize();
                if (!resolved.startsWith(normalizedRoot)) {
                    throw new IllegalArgumentException("archive entry escapes the extraction root: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                } else {
                    Files.createDirectories(resolved.getParent());
                    // Bounded per-entry copy — a plain Files.copy would let a decompression bomb fill the disk.
                    try (OutputStream out = Files.newOutputStream(resolved)) {
                        long cap = Math.min(maxEntryBytes, budget);
                        try {
                            budget -= Zips.copyBounded(zin, new ServerWrites(out), cap);
                        } catch (IOException over) {
                            // Only the cap's own refusal is the budget running out; a corrupt entry or a full disk
                            // stays what it is.
                            if (cap < maxEntryBytes && String.valueOf(over.getMessage()).contains("exceeds the")) {
                                throw new IllegalArgumentException("the archive unpacks to more than "
                                        + maxEntryBytes * TOTAL_ENTRY_MULTIPLE + " bytes");
                            }
                            throw over;
                        }
                    }
                }
                zin.closeEntry();
            }
        } catch (IOException e) {
            if (isServerFault(e)) {
                throw new UncheckedIOException("unpacking the plugin archive", e);
            }
            throw new IllegalArgumentException("unpacking the plugin archive", e);
        }
    }

    /** Whether creating a file failed for the server's own reasons, not for a name or a shape the archive holds. */
    private static boolean isServerFault(IOException e) {
        if (e instanceof AccessDeniedException) {
            return true;
        }
        String reason = e instanceof FileSystemException file ? file.getReason() : null;
        return reason != null && (reason.contains("No space left") || reason.contains("Read-only")
                || reason.contains("quota") || reason.contains("Too many open files"));
    }

    /**
     * Writes whose failure is the server's (a full disk, say), told apart from an archive that cannot be read: it
     * leaves as an {@link UncheckedIOException}, which the reading side's handler does not take for its own.
     */
    private static final class ServerWrites extends OutputStream {

        private final OutputStream out;

        ServerWrites(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            try {
                out.write(bytes, offset, length);
            } catch (IOException e) {
                throw new UncheckedIOException("unpacking the plugin archive", e);
            }
        }
    }

    /** Finds {@code plugin.yml} at the archive root or under a single wrapping directory; {@code null} if none. */
    private static Path findDescriptor(Path root) {
        Path atRoot = root.resolve(DESCRIPTOR);
        if (Files.isRegularFile(atRoot)) {
            return atRoot;
        }
        try (var entries = Files.list(root)) {
            for (Path child : entries.filter(Files::isDirectory).sorted().toList()) {
                Path candidate = child.resolve(DESCRIPTOR);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("scanning uploaded archive for " + DESCRIPTOR, e);
        }
        return null;
    }

    private static Path createTempDir(String prefix) {
        try {
            return Files.createTempDirectory(prefix);
        } catch (IOException e) {
            throw new UncheckedIOException("creating a temp dir", e);
        }
    }

    private static List<String> readLines(Path file) {
        try {
            return new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("reading " + file, e);
        }
    }

    /** Exposed only so the controller can echo back the traversal-safe resolved id in error messages. */
    String safeId(String id) {
        return PathSafety.requireSafeId(id);
    }
}
