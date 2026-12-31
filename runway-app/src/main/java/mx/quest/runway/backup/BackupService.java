package mx.quest.runway.backup;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import mx.quest.runway.event.HostWriteScope;
import mx.quest.runway.event.KernelEventOrder;
import mx.quest.runway.log.SiteLogConfig;
import mx.quest.runway.page.PageAuthoringValidator;
import mx.quest.runway.plugin.ContributionGuard;
import mx.quest.runway.plugin.LoadedPlugin;
import mx.quest.runway.plugin.PluginSettingDef;
import mx.quest.runway.plugin.PluginSiteData;
import mx.quest.runway.plugin.RunningPlugins;
import mx.quest.runway.plugin.SettingType;
import mx.quest.runway.site.SearchEngines;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.site.SiteBaseUrl;
import mx.quest.runway.site.SiteConsoleUrl;
import mx.quest.runway.site.SiteCspService;
import mx.quest.runway.site.SiteHosts;
import mx.quest.runway.site.SiteScriptHosts;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.BackupParticipant;
import mx.quest.runway.spi.RunwaySpi;
import mx.quest.runway.spi.model.SiteRef;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserFile;
import mx.quest.runway.storage.Yaml;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.storage.Zips;
import mx.quest.runway.web.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Per-site backup and restore — a complete, self-contained snapshot of a tenant (its data, presentation,
 * i18n, users, roles/grants, and plugin config), so it restores on any app version and renders identically
 * (the self-containment rule).
 *
 * <p>A backup is a zip: the site's <b>whole folder</b> under {@code site/} (the {@code site.yml} record,
 * {@code templates/}, {@code users.yml}, {@code roles.yml}/{@code permissions.yml}, {@code plugins/} config,
 * {@code static/}, …), each {@link BackupParticipant}'s out-of-folder data under {@code plugin-data/<key>/},
 * and a {@code manifest.yml}. Symlinks inside the site folder are <b>not followed</b> when archiving, so a
 * backup can never smuggle files from outside the tenant.
 *
 * <p><b>Restore is validated, staged, serialized and reversible.</b> Restore is per-site serialized (a
 * {@link ReentrantLock}). Entries extract into a hidden work area <b>outside the site namespace</b>
 * ({@code sites/.restore-work/<id>/staging} — a name {@link PathSafety#isSafeId} rejects, so it can never
 * collide with or be mistaken for a real tenant), every path {@linkplain PathSafety#resolveConfined
 * confined} (a zip-slip {@code ../} entry is rejected). Only once the archive is confirmed a real, non-empty
 * Runway backup (its {@code manifest.yml} and {@code site.yml} present) is the destructive swap done with
 * atomic same-filesystem renames (current → {@code .../old}, staged → live, drop old); a failure mid-swap
 * puts the original back, and a rollback that itself fails <b>keeps</b> the old copy for the startup
 * {@link BackupRestoreRecovery} sweep. A garbage, empty or non-Runway archive therefore <b>never</b> touches
 * the live site. Nor does an archive written by a <b>newer</b> Runway: the manifest's {@code formatVersion} is
 * checked the moment it is read ({@link UnsupportedBackupFormatException}; an absent field is format 1, so every
 * older archive restores). Caches are evicted immediately after the swap (before participant imports, which are
 * failure-tolerant), so no stale entry can serve the pre-restore site.
 *
 * <p><b>Zip-bomb defense.</b> Every entry is read through a per-entry decompression cap
 * ({@code runway.backups.max-entry-bytes}, {@link Zips#readBounded}/{@link Zips#copyBounded}), so a
 * crafted archive with a tiny, highly-compressible entry that inflates to gigabytes is refused past
 * the cap instead of exhausting the heap (in-memory entries: the manifest and plugin data) or the
 * staging disk (the streamed site tree). Defense-in-depth — restore is already gated to authenticated
 * operators — but the untrusted archive controls every entry name, so each read path is bounded.
 */
@Service
public class BackupService {

    private static final Logger log = LoggerFactory.getLogger(BackupService.class);
    private static final String SITE_PREFIX = "site/";
    private static final String PLUGIN_PREFIX = "plugin-data/";
    private static final String MANIFEST = "manifest.yml";
    /** Hidden restore scratch area under the sites root — a name {@code isSafeId} rejects, so never a tenant. */
    static final String WORK_DIR = ".restore-work";
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneId.systemDefault());

    private final StorageLayout layout;
    private final SiteStore sites;
    private final BackupParticipantRegistry participants;
    private final ApplicationEventPublisher events;
    private final BackupProperties.Retention retention;
    /** Per-entry decompression cap applied to every archive read on restore (zip-bomb guard). */
    private final long maxEntryBytes;
    /** The installed plugins, for their declared secret keys; {@code null} in the bare test form. */
    private final RunningPlugins runningPlugins;
    /** Which sites run third-party scripts the operator assigned, and what that asks of their addresses. */
    private final SiteScriptHosts scriptHosts;
    /** Optional off-host mirror target ({@code runway.backups.offsite-dir}); {@code null} when disabled. */
    private final Path offsiteDir;
    private final ConcurrentMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    public BackupService(StorageLayout layout, SiteStore sites, BackupParticipantRegistry participants,
                         ApplicationEventPublisher events) {
        this(layout, sites, participants, events, new BackupProperties());
    }

    public BackupService(StorageLayout layout, SiteStore sites, BackupParticipantRegistry participants,
                         ApplicationEventPublisher events, BackupProperties properties) {
        this(layout, sites, participants, events, properties, (RunningPlugins) null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public BackupService(StorageLayout layout, SiteStore sites, BackupParticipantRegistry participants,
                         ApplicationEventPublisher events, BackupProperties properties,
                         org.springframework.beans.factory.ObjectProvider<RunningPlugins> runningPlugins,
                         org.springframework.beans.factory.ObjectProvider<SiteScriptHosts> scriptHosts) {
        this(layout, sites, participants, events, properties, runningPlugins.getIfAvailable(),
                scriptHosts.getIfAvailable());
    }

    /** Without script hosts: no site has any. */
    public BackupService(StorageLayout layout, SiteStore sites, BackupParticipantRegistry participants,
                         ApplicationEventPublisher events, BackupProperties properties,
                         RunningPlugins runningPlugins) {
        this(layout, sites, participants, events, properties, runningPlugins, null);
    }

    /**
     * Full form. {@code runningPlugins} supplies each plugin's declared secret keys for a transfer export; with
     * none, a transfer still blanks anything stored encrypted (the {@code ENC(...)} safety net). {@code scriptHosts}
     * holds a restore to the rules Edit hosts has for a site with script hosts; {@code null}: no site has any.
     */
    public BackupService(StorageLayout layout, SiteStore sites, BackupParticipantRegistry participants,
                         ApplicationEventPublisher events, BackupProperties properties,
                         RunningPlugins runningPlugins, SiteScriptHosts scriptHosts) {
        this.scriptHosts = scriptHosts;
        this.runningPlugins = runningPlugins;
        this.layout = layout;
        this.sites = sites;
        this.participants = participants;
        this.events = events;
        this.retention = properties.getRetention();
        // A non-positive cap would reject every entry and break all restores — treat it as "use the default".
        this.maxEntryBytes = properties.getMaxEntryBytes() > 0
                ? properties.getMaxEntryBytes() : BackupProperties.DEFAULT_MAX_ENTRY_BYTES;
        String offsite = properties.getOffsiteDir();
        this.offsiteDir = (offsite == null || offsite.isBlank()) ? null : Path.of(offsite.trim());
    }

    /** A stored backup file: its name, size in bytes, and last-modified instant (ISO-8601). */
    public record StoredBackup(
            @Schema(description = "The backup's file name; it names the backup in every call.") String name,
            @Schema(description = "Its size in bytes.") long sizeBytes,
            @Schema(description = "When it was written, as an ISO 8601 instant.") String modifiedAt) {
    }

    // --- streaming backup / restore ----------------------------------------------------------------

    /**
     * Why an archive is being produced — the two uses a site archive is put to, which the console could not
     * previously tell apart.
     *
     * <h2>They are not the same file, and treating them as one is a trap</h2>
     * A <b>backup</b> must restore the site exactly: its sub-users and their password hashes, its per-plugin
     * credentials, the hosts it answers on. Anything less is not a backup.
     *
     * <p>A <b>transfer</b> goes to someone else — a contractor, a bug report, a published demo — and the same
     * completeness is a liability: it ships live reCAPTCHA secrets, tenant password hashes, and hostnames that
     * point back at the origin installation. Nothing in the archive marked which of the two it was, so the
     * safe use and the dangerous one were the same click.
     */
    public enum BackupPurpose {

        /** Everything, so the site comes back exactly as it was. The default, and what a scheduled backup takes. */
        RESTORE,

        /** Content and presentation, with credentials, tenant accounts and origin hostnames removed. */
        TRANSFER;

        /** Whether archives of this purpose carry secrets and accounts. */
        public boolean carriesSecrets() {
            return this == RESTORE;
        }
    }

    /** Streams a complete backup of {@code siteId} to {@code out} (the caller owns and closes {@code out}). */
    public void backup(String siteId, OutputStream out) throws IOException {
        backup(siteId, out, BackupPurpose.RESTORE);
    }

    /**
     * Streams an archive of {@code siteId} to {@code out} for the given {@code purpose}.
     *
     * <p>{@link BackupPurpose#TRANSFER} omits the tenant's accounts and permission deltas, blanks every value
     * its plugins declare as a secret, neutralises the hostnames in {@code site.yml}, drops traffic data, and
     * skips participant exports (a plugin's out-of-folder state — search indexes, form submissions — which is
     * either regenerable or personal data that must not travel). It also leaves out <b>plugin personal data</b>
     * ({@link #transferOmissions}): every path a loaded plugin declares under {@code siteData.personal}, and the
     * whole {@code plugins/<id>/} folder of any plugin that is not loaded (nobody can say what in it is personal),
     * and the pending editorial work under {@code templates/.pending/} ({@link #pendingWorkOmission}: reviewer
     * names and notes, unpublished drafts), and any plugin settings file that cannot be read ({@link
     * #unreadableSettings}). The manifest's {@code omitted} list names what was left out. What remains is the site's content,
     * presentation and settings: enough to stand it up somewhere else, and not enough to impersonate it.
     *
     * <p>A transfer archive restores through the ordinary restore path; the site simply comes up with no
     * sub-users (its assigned tenant superadmin still reaches it) and its secrets unset.
     *
     * @param siteId  the tenancy to archive
     * @param out     the stream to write to (the caller owns and closes it)
     * @param purpose whether this archive is for restoring this site or handing to someone else
     * @throws IOException if the archive cannot be written
     */
    public void backup(String siteId, OutputStream out, BackupPurpose purpose) throws IOException {
        requireSafe(siteId);
        ReentrantLock lock = lockFor(siteId);
        lock.lock();
        try {
            Path siteDir = layout.siteDir(siteId);
            BufferedOutputStream buffered = new BufferedOutputStream(out);
            ZipOutputStream zip = new ZipOutputStream(buffered);

            List<String> keys = purpose.carriesSecrets()
                    ? participants.all().stream().map(BackupParticipant::key).sorted().toList()
                    : List.of();
            Map<String, PluginSiteData> declarations = loadedSiteData();
            List<String> omitted = purpose.carriesSecrets() ? List.of() : omissions(siteDir, declarations);
            zip.putNextEntry(new ZipEntry(MANIFEST));
            Yaml.write(zip, new BackupManifest(siteId, RunwaySpi.VERSION, Instant.now().toString(), keys,
                    purpose.name(), BackupManifest.SUPPORTED_FORMAT_VERSION, omitted));
            zip.closeEntry();

            if (Files.isDirectory(siteDir)) {
                zipTree(zip, siteDir, purpose, declarations);
            }
            if (purpose.carriesSecrets()) {
                SiteRef ref = new SiteRef(siteId);
                for (BackupParticipant participant : participants.all()) {
                    // Deliberately NOT under the containment guard: a participant's export failure fails the whole backup
                    // (a backup is complete or it is not a backup). The message names the participant and its
                    // plugin, so the operator knows which plugin to fix, disable or report.
                    try {
                        participant.export(new ZipBackup.Writer(zip, participant.key()), ref);
                    } catch (IOException | RuntimeException failure) {
                        throw new IOException("backup participant '" + participant.key() + "' (plugin '"
                                + participants.guard().pluginOf(participant) + "') failed to export site '" + siteId
                                + "': " + failure.getMessage(), failure);
                    }
                }
            }
            zip.finish();      // finalize the archive without closing the caller's stream
            buffered.flush();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Restores {@code siteId} from the archive {@code in} — a validated, reversible replacement of the site.
     * A garbage / empty / non-Runway archive is rejected without touching the live site.
     *
     * @throws UnsupportedBackupFormatException if the archive declares a newer format than this build restores
     *                                          (the live site is untouched)
     * @throws IOException if the archive is not a valid Runway backup, is unreadable, or a zip entry escapes
     */
    public void restore(String siteId, InputStream in) throws IOException {
        restore(siteId, in, false);
    }

    /**
     * Restores {@code siteId} from {@code in} as {@code options} say: what becomes of the
     * site's accounts, whose routing it keeps, and whether it keeps its suspension and maintenance state. An archive
     * of another site is refused before the live site is touched, unless the options name that site
     * ({@link RestoreOptions#fromOtherSite}).
     *
     * @return what the restore did
     * @throws SiteMismatchException            if the archive names another site
     * @throws UnsupportedBackupFormatException if the archive declares a newer format than this build restores
     * @throws IOException if the archive is not a valid Runway backup, is unreadable, or a zip entry escapes
     */
    public RestoreReport restore(String siteId, InputStream in, RestoreOptions options) throws IOException {
        requireSafe(siteId);
        Objects.requireNonNull(options, "options");
        ReentrantLock lock = lockFor(siteId);
        // The write scope wraps the lock (HostWriteScope): plugin event callbacks for RESTORED run once the lock is
        // released — and after the participant imports, so a plugin reacting to the restore sees its data in place.
        try (HostWriteScope scope = HostWriteScope.enter()) {
            lock.lock();
            try {
                return doRestore(siteId, in, options);
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * Restores {@code siteId} from {@code in}, as {@link #restore(String, InputStream)}; with {@code keepRouting} the
     * site keeps the hosts and base URL it has now instead of the archive's. How a site is reached is the platform's
     * to set ({@code MANAGE_SITE_HOSTS}), so a site manager's restore never changes it: an archive is theirs to
     * write, and the default site's base URL is where the console's reset links go when {@code runway.console.hosts}
     * is unset.
     */
    public void restore(String siteId, InputStream in, boolean keepRouting) throws IOException {
        restore(siteId, in, keepRouting ? RestoreOptions.site(RestoreOptions.Users.REPLACE)
                : RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.ARCHIVE));
    }

    /**
     * Whether the current thread holds {@code siteId}'s backup lock — a test hook for the guarantee that plugin event
     * callbacks never run under a host lock.
     */
    public boolean isSiteLockHeldByCurrentThread(String siteId) {
        ReentrantLock lock = locks.get(siteId);
        return lock != null && lock.isHeldByCurrentThread();
    }

    private RestoreReport doRestore(String siteId, InputStream in, RestoreOptions options) throws IOException {
        // The live record is required only when an option needs it: a live site too damaged to parse still restores
        // with the archive's routing, as it always has. Checked here so a refusal comes before the archive is unpacked;
        // what is kept is read again at the swap.
        boolean needsLive = options.routing() == RestoreOptions.Routing.KEEP || options.keepLiveState()
                || options.searchEngines() == RestoreOptions.SearchEnginesChoice.KEEP;
        if (needsLive) {
            sites.find(siteId).orElseThrow(() -> new IOException("no site " + siteId));
        }
        requireRestoreChoice(options);
        boolean existed = sites.exists(siteId);
        List<String> warnings = new ArrayList<>();
        Staged staged = stageAndSwap(siteId, in, true, warnings,
                (manifest, staging) -> requireSameSite(expectedSite(siteId, options), manifest, staging),
                (archived, staging) -> {
                    if (existed && !sites.exists(siteId)) {
                        throw new IOException("the site " + siteId + " was deleted while its backup was unpacked");
                    }
                    Site live = needsLive ? sites.find(siteId).orElseThrow(() -> new IOException("no site " + siteId))
                            : readableRecord(siteId);
                    applyUsers(options.users(), staging, layout.siteDir(siteId));
                    if (existed) {
                        Path own = layout.siteDir(siteId);
                        // The warnings in the order the dry run gives them.
                        keepLogSettings(staging, own, warnings);
                        warnIfNoAccountsLeft(options.users(), bytesOf(own.resolve(USERS_FILE)),
                                bytesOf(staging.resolve(USERS_FILE)), warnings);
                        warnIfStrictPolicyChanges(bytesOf(own.resolve(CSP_SETTINGS)),
                                bytesOf(staging.resolve(CSP_SETTINGS)), warnings);
                    }
                    return settled(siteId, archived, live, options, warnings);
                });
        Settled record = staged.record();
        // The on-disk swap is what the caches track: RESTORED fans out NOW, before the (failure-tolerant) participant
        // imports, so a participant error can never leave stale caches serving the pre-restore site.
        List<RestoreReport.ParticipantOutcome> outcomes;
        try {
            events.publishEvent(new SiteChangedEvent(siteId, SiteChangedEvent.Kind.RESTORED));
            outcomes = importParticipants(siteId, staged.pluginData(), staged.manifest());
        } finally {
            // The site's previous copy is in there: gone whatever a listener does, since it must never be taken for the
            // site again (settle). Unless its logs could not be carried over yet: then it waits for the next restore or
            // start.
            if (staged.settled()) {
                deleteRecursively(staged.work());
            }
        }
        log.info("restored site '{}' from backup (users: {}, routing: {}, search engines: {} ({}))", siteId,
                lower(options.users()), lower(options.routing()), record.searchEngines().result(),
                record.searchEngines().mode());
        return report(siteId, staged.manifest(), staged.stats(), false, lower(options.users()),
                reportedAccounts(layout.siteDir(siteId).resolve(USERS_FILE), warnings), lower(options.routing()),
                record.site().hosts(), record.site().baseUrl(), record.site().consoleUrl(), record.released(), record.searchEngines(), outcomes,
                warnings);
    }

    /**
     * The restored site's record: the archive's, with what {@code options} keep of the site taken from {@code live},
     * its record at the moment of the swap. It is in the staged folder before the swap, so the restored site is never
     * served, nor left by a failure, with the archive's routing, state or search-engines setting where the site's own
     * was to stay.
     *
     * <p>What the archive's routing becomes is {@link #archivedRouting}'s to say.
     *
     * @param live the site's record now; may be {@code null} only when {@code options} keep nothing of it
     */
    private Settled settled(String siteId, Site archived, Site live, RestoreOptions options, List<String> warnings) {
        Site result = archived;
        List<String> released = List.of();
        if (options.routing() == RestoreOptions.Routing.KEEP) {
            result = result.withHosts(live.hosts()).withBaseUrl(live.baseUrl()).withConsoleUrl(live.consoleUrl());
            if (!result.equals(archived)) {
                log.info("restored site '{}' keeps its hosts and base URL (the backup's were {} and {})", siteId,
                        archived.hosts(), archived.baseUrl());
            }
        } else {
            Routed routed = archivedRouting(siteId, archived, live, options, warnings);
            result = routed.site();
            released = routed.released();
            if (!released.isEmpty()) {
                log.warn("restored site '{}' without host(s) {}: another site answers on them now", siteId, released);
            }
        }
        if (options.fromSite() != null) {
            result = result.withIdentity(live.id(), live.name());
        }
        if (options.keepLiveState()) {
            result = result.withStatus(live.status()).withMaintenance(live.maintenance(), live.maintenanceMessage());
        }
        if (options.searchEngines() == RestoreOptions.SearchEnginesChoice.KEEP) {
            result = result.withSearchEngines(live.searchEngines());
        }
        RestoreReport.SearchEnginesOutcome engines = outcome(options, archived.searchEngines(), live,
                result.searchEngines(), warnings);
        return new Settled(result, released, engines);
    }

    /** The search-engines part of a restore's report, with the warning when it makes a hidden site visible again. */
    private static RestoreReport.SearchEnginesOutcome outcome(RestoreOptions options, SearchEngines archived, Site live,
                                                              SearchEngines result, List<String> warnings) {
        RestoreReport.SearchEnginesOutcome outcome = new RestoreReport.SearchEnginesOutcome(
                options.searchEngines().key(), archived.key(), result.key(),
                live == null ? null : live.searchEngines().key());
        if (outcome.exposed()) {
            warnings.add("the site was hidden from search engines and is visible to them again, as the backup records "
                    + "it");
        }
        return outcome;
    }

    /**
     * @param site     the archive's record with the hosts and addresses the site will have
     * @param released the archive's hosts left out because another site answers on them
     */
    private record Routed(Site site, List<String> released) {
    }

    /**
     * The routing of a site restored with the archive's, for the restore and its dry run alike. An archive is its
     * uploader's to write and dates from when it was taken, so its addresses are held to what Edit hosts would accept,
     * each difference said in {@code warnings}:
     * <ul>
     *   <li>a host is read as the resolver reads it ({@link SiteHosts#key}); one that is no host name is left out, and
     *       so is a base URL that is none;</li>
     *   <li>another site may have been given one of the hosts since, and two sites must never answer on one, so the
     *       ones still free are kept and the others left out; the operator adds one again with Edit hosts once it is
     *       free;</li>
     *   <li>a site with script hosts keeps the console address it has, rather than none, and takes no name that the
     *       platform console could then not answer on ({@link #apartFromScripts}).</li>
     * </ul>
     * What is left is put to {@link RestoreOptions#routingCheck}.
     */
    private Routed archivedRouting(String siteId, Site archived, Site live, RestoreOptions options,
                                   List<String> warnings) {
        List<String> hosts = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        for (String host : archived.hosts()) {
            try {
                SiteHosts.normalize(List.of(SiteHosts.key(host))).stream().filter(h -> !hosts.contains(h))
                        .forEach(hosts::add);
            } catch (IllegalArgumentException notAHost) {
                // A name the site answers on now stays, however it came there: a restore must not take the site off it.
                String key = SiteHosts.key(host);
                if (live != null && live.hosts().stream().map(SiteHosts::key).anyMatch(key::equals)) {
                    if (!hosts.contains(key)) {
                        hosts.add(key);
                    }
                } else {
                    invalid.add(LogSafe.value(host, 80));
                }
            }
        }
        if (!invalid.isEmpty()) {
            warnings.add("restored without " + invalid + " from the backup's hosts: not a host name");
        }
        List<String> released = SiteHosts.claimedElsewhere(sites, siteId, hosts);
        if (!released.isEmpty()) {
            hosts.removeAll(released);
            warnings.add("restored without host(s) " + released + ": another site answers on them now");
        }
        Site result = archived.withHosts(hosts).withBaseUrl(archivedBaseUrl(archived.baseUrl(), live, warnings));
        if (scriptHosts != null && scriptHosts.assignedTo(siteId)) {
            result = apartFromScripts(siteId, result, live, warnings);
        }
        result = result.withConsoleUrl(consoleAddress(siteId, result, live, warnings));
        options.routingCheck().accept(live, result);
        return new Routed(result, released);
    }

    /** An archive's base URL in its stored form; {@code null} with a warning when it is not one the site has already. */
    private static String archivedBaseUrl(String archived, Site live, List<String> warnings) {
        try {
            return SiteBaseUrl.normalize(archived);
        } catch (IllegalArgumentException invalid) {
            if (live != null && archived.equals(live.baseUrl())) {
                return archived;
            }
            warnings.add("the backup's base URL (" + LogSafe.value(archived, 120) + ") is not one, so the site has none "
                    + "and its links use its first host");
            return null;
        }
    }

    /**
     * The archive's routing for a site with script hosts, less what would undo what the site was given to have them:
     * <ul>
     *   <li>when neither console address could be used, the site keeps its own and its pages stay off that name, since
     *       a console on the public hosts would share its origin with the third party's scripts;</li>
     *   <li>when no name of {@code runway.console.hosts} would be left for the platform console, the ones the site does
     *       not have now stay out of its hosts.</li>
     * </ul>
     */
    private Site apartFromScripts(String siteId, Site restored, Site live, List<String> warnings) {
        Site result = restored;
        if (consoleAddress(siteId, result, live, new ArrayList<>()) == null && live != null) {
            String console = SiteConsoleUrl.host(live).map(SiteHosts::key).orElse(null);
            if (console != null && SiteHosts.claimedElsewhere(sites, siteId, List.of(console)).isEmpty()) {
                result = result.withHosts(result.hosts().stream().filter(host -> !host.equals(console)).toList());
                if (console.equals(SiteHosts.key(SiteConsoleUrl.baseHost(result)))) {
                    result = result.withBaseUrl(null);
                }
                warnings.add("the site keeps its console address " + live.consoleUrl() + ", which its script hosts "
                        + "need; the backup has the site's pages on that name, so that part of it was left out");
            }
        }
        if (!scriptHosts.leavesThePlatformConsole(result)) {
            List<String> now = live == null ? List.of() : live.hosts().stream().map(SiteHosts::key).toList();
            List<String> kept = scriptHosts.platformConsoleNames(result).stream().filter(h -> !now.contains(h)).toList();
            if (!kept.isEmpty()) {
                result = result.withHosts(result.hosts().stream().filter(host -> !kept.contains(host)).toList());
                warnings.add("restored without host(s) " + kept + ": the platform console needs a name of "
                        + "runway.console.hosts that serves no site with script hosts");
            }
        }
        return result;
    }

    /**
     * The console address of a site restored with the archive's routing: the archive's when it can be used, else the
     * one the site has now, so a restore never quietly puts the console back on the public hosts. {@code null}, with a
     * warning when there was one, if neither can be: another site has the host, or the site's pages are on it.
     *
     * @param restored the record with the archive's hosts and base URL as they will be, and its console address
     * @param live     the site's record now, or {@code null}
     */
    private String consoleAddress(String siteId, Site restored, Site live, List<String> warnings) {
        String current = live == null ? null : live.consoleUrl();
        for (String candidate : java.util.Arrays.asList(restored.consoleUrl(), current)) {
            if (candidate == null) {
                continue;
            }
            try {
                Site with = restored.withConsoleUrl(SiteConsoleUrl.normalize(candidate));
                SiteConsoleUrl.requireApart(with);
                if (SiteHosts.claimedElsewhere(sites, siteId, SiteConsoleUrl.host(with).stream().toList()).isEmpty()) {
                    return with.consoleUrl();
                }
            } catch (IllegalArgumentException unusable) {
                // the next candidate, or none
            }
        }
        if (restored.consoleUrl() != null || current != null) {
            warnings.add("the site has no console address of its own now: the backup's or the site's cannot be used with "
                    + "these hosts, so the console answers on the public hosts; set one with Edit hosts");
        }
        return null;
    }

    /**
     * A dry run of {@link #restore(String, InputStream, RestoreOptions)}:
     * reads the archive once under the same per-entry cap, applies the same format gate, validity checks and
     * site-mismatch refusal, and reports what the restore would do. Writes nothing, takes no lock and never touches
     * the site's work folder. Whether a plugin's import would succeed cannot be known beforehand: such participants
     * are reported as {@code offered}.
     *
     * @throws SiteMismatchException            if the archive names another site
     * @throws UnsupportedBackupFormatException if the archive declares a newer format than this build restores
     * @throws IOException if the site does not exist or the archive is not a valid Runway backup
     */
    public RestoreReport inspect(String siteId, InputStream in, RestoreOptions options) throws IOException {
        requireSafe(siteId);
        Objects.requireNonNull(options, "options");
        requireRestoreChoice(options);
        if (!sites.exists(siteId)) {
            throw new java.nio.file.NoSuchFileException("no site " + siteId);
        }
        Scan scan = scan(in);
        requireSameSite(expectedSite(siteId, options), scan.manifest(), scan.site());
        List<String> warnings = notInstalled(scan);
        warnIfLogSettingsDiffer(logSettings(layout.siteDir(siteId).resolve(LOG_SETTINGS)), logSettings(scan.logYaml()),
                warnings);
        warnIfNoAccountsLeft(options.users(), bytesOf(layout.siteDir(siteId).resolve(USERS_FILE)), scan.usersYaml(),
                warnings);
        warnIfStrictPolicyChanges(bytesOf(layout.siteDir(siteId).resolve(CSP_SETTINGS)), scan.cspYaml(), warnings);
        List<RestoreReport.Account> users = switch (options.users()) {
            case REPLACE -> archivedAccounts(scan, false, warnings);
            case DISABLE -> accounts(parseUsers(scan.usersYaml()).stream().map(u -> u.withEnabled(false)).toList(),
                    warnings);
            case KEEP -> reportedAccounts(layout.siteDir(siteId).resolve(USERS_FILE), warnings);
            case NONE -> List.of();
        };
        List<String> hosts;
        String baseUrl;
        String consoleUrl;
        List<String> released = List.of();
        if (options.routing() == RestoreOptions.Routing.ARCHIVE) {
            Routed routed = archivedRouting(siteId, siteRecord(scan.siteYaml()), readableRecord(siteId), options,
                    warnings);
            hosts = routed.site().hosts();
            baseUrl = routed.site().baseUrl();
            consoleUrl = routed.site().consoleUrl();
            released = routed.released();
        } else {
            Site live = sites.find(siteId).orElseThrow(() -> new IOException("no site " + siteId));
            hosts = live.hosts();
            baseUrl = live.baseUrl();
            consoleUrl = live.consoleUrl();
        }
        SearchEngines archived = scan.site().searchEngines();
        boolean keep = options.searchEngines() == RestoreOptions.SearchEnginesChoice.KEEP;
        Site now = keep ? sites.find(siteId).orElseThrow(() -> new IOException("no site " + siteId))
                : readableRecord(siteId);
        RestoreReport.SearchEnginesOutcome engines = outcome(options, archived, now,
                keep ? now.searchEngines() : archived, warnings);
        return report(siteId, scan.manifest(), scan.stats(), true, lower(options.users()), users,
                lower(options.routing()), hosts, baseUrl, consoleUrl, released, engines, offered(scan), warnings);
    }

    /**
     * A dry run of {@link #createFromBackup(String, String, List, InputStream, RestoreOptions.Users)}: the same id and
     * host checks, and the archive read as {@link #inspect} reads it.
     *
     * @throws IllegalStateException    if a site with {@code newId} already exists
     * @throws IllegalArgumentException if a host is malformed or already belongs to another site, or for {@code KEEP}
     */
    public RestoreReport inspectCreate(String newId, List<String> hosts, InputStream in, RestoreOptions.Users users)
            throws IOException {
        return inspectCreate(newId, hosts, in, users, RestoreOptions.SearchEnginesChoice.FROM_BACKUP);
    }

    /**
     * A dry run of {@link #createFromBackup(String, String, List, InputStream, RestoreOptions.Users,
     * RestoreOptions.SearchEnginesChoice)}, with the new site's search-engines choice.
     *
     * @throws IllegalArgumentException for {@code KEEP} (accounts or search engines), which a new site has nothing to
     *                                  keep for
     */
    public RestoreReport inspectCreate(String newId, List<String> hosts, InputStream in, RestoreOptions.Users users,
                                       RestoreOptions.SearchEnginesChoice searchEngines) throws IOException {
        return inspectCreate(newId, hosts, in, users, searchEngines, true);
    }

    /** {@link #inspectCreate(String, List, InputStream, RestoreOptions.Users, RestoreOptions.SearchEnginesChoice)},
     *  without the archive's base URL when {@code takeBaseUrl} is false, as {@link #createFromBackup} then does. */
    public RestoreReport inspectCreate(String newId, List<String> hosts, InputStream in, RestoreOptions.Users users,
                                       RestoreOptions.SearchEnginesChoice searchEngines, boolean takeBaseUrl)
            throws IOException {
        requireNewSiteChoice(searchEngines);
        if (users == RestoreOptions.Users.KEEP) {
            throw new IllegalArgumentException("a new site has no accounts to keep: use replace, disable or none");
        }
        requireSafe(newId);
        if (sites.exists(newId)) {
            throw new IllegalStateException("a site with id '" + newId + "' already exists");
        }
        List<String> normalized = SiteHosts.normalize(hosts);
        SiteHosts.requireUnclaimed(sites, newId, normalized);
        Scan scan = scan(in);
        List<String> warnings = notInstalled(scan);
        List<RestoreReport.Account> accounts = switch (users) {
            case REPLACE -> archivedAccounts(scan, false, warnings);
            case DISABLE -> accounts(parseUsers(scan.usersYaml()).stream().map(u -> u.withEnabled(false)).toList(),
                    warnings);
            case NONE, KEEP -> List.of();
        };
        SearchEngines archived = scan.site().searchEngines();
        return report(newId, scan.manifest(), scan.stats(), true, lower(users), accounts, "new",
                normalized, newSiteBaseUrl(scan.site().baseUrl(), takeBaseUrl, warnings), null, List.of(),
                new RestoreReport.SearchEnginesOutcome(searchEngines.key(), archived.key(),
                        newSiteSearchEngines(searchEngines, archived).key()), offered(scan), warnings);
    }

    /** What a dry run reads from an archive. */
    private record Scan(BackupManifest manifest, ArchivedSite site, byte[] siteYaml, byte[] usersYaml, byte[] logYaml,
                        byte[] cspYaml, java.util.Set<String> pluginKeys,
                        ArchiveStats stats) {
    }

    /**
     * Reads an archive once, in memory and under the per-entry cap, as {@link #stageAndSwap} does: the same format
     * gate, the same confinement check on site paths, the same validity rule. Only the manifest, {@code site.yml},
     * {@code users.yml}, {@code log.yml} and {@code csp.yml} are kept; every other entry is counted and drained.
     */
    private Scan scan(InputStream in) throws IOException {
        BackupManifest manifest = null;
        byte[] siteYaml = null;
        byte[] usersYaml = null;
        byte[] logYaml = null;
        byte[] cspYaml = null;
        java.util.Set<String> keys = new java.util.LinkedHashSet<>();
        int siteFiles = 0;
        int entries = 0;
        long total = 0;
        long largest = 0;
        Path confinement = Path.of("staging");
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(in))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                long size;
                if (name.equals(MANIFEST)) {
                    byte[] bytes = Zips.readBounded(zip, maxEntryBytes);
                    size = bytes.length;
                    manifest = Yaml.read(new ByteArrayInputStream(bytes), BackupManifest.class);
                    requireSupportedFormat(manifest);
                } else if (name.startsWith(SITE_PREFIX)) {
                    String rel = name.substring(SITE_PREFIX.length());
                    PathSafety.resolveConfined(confinement, rel);   // the real restore refuses an escaping path
                    if (rel.equals("site.yml") || rel.equals(USERS_FILE) || rel.equals(LOG_SETTINGS)
                            || rel.equals(CSP_SETTINGS)) {
                        byte[] bytes = Zips.readBounded(zip, maxEntryBytes);
                        size = bytes.length;
                        switch (rel) {
                            case "site.yml" -> siteYaml = bytes;
                            case USERS_FILE -> usersYaml = bytes;
                            case CSP_SETTINGS -> cspYaml = bytes;
                            default -> logYaml = bytes;
                        }
                    } else {
                        size = Zips.copyBounded(zip, OutputStream.nullOutputStream(), maxEntryBytes);
                    }
                    siteFiles++;
                } else if (name.startsWith(PLUGIN_PREFIX)) {
                    String rest = name.substring(PLUGIN_PREFIX.length());
                    int slash = rest.indexOf('/');
                    if (slash > 0 && slash < rest.length() - 1) {
                        keys.add(rest.substring(0, slash));
                    }
                    size = Zips.copyBounded(zip, OutputStream.nullOutputStream(), maxEntryBytes);
                } else {
                    size = Zips.copyBounded(zip, OutputStream.nullOutputStream(), maxEntryBytes);
                }
                entries++;
                total += size;
                largest = Math.max(largest, size);
            }
        }
        if (manifest == null || siteFiles == 0 || siteYaml == null) {
            throw new IOException("not a valid Runway site backup (missing manifest.yml or site content)");
        }
        siteRecord(siteYaml); // the real restore refuses what is not a site record
        return new Scan(manifest, parseArchivedSite(siteYaml), siteYaml, usersYaml, logYaml, cspYaml, keys,
                new ArchiveStats(entries, total, largest));
    }

    /** The archive's accounts for a dry run; unreadable is a warning, as it would not fail the real restore. */
    private static List<RestoreReport.Account> archivedAccounts(Scan scan, boolean disabled, List<String> warnings) {
        try {
            return accounts(parseUsers(scan.usersYaml()).stream().map(u -> disabled ? u.withEnabled(false) : u)
                    .toList(), warnings);
        } catch (IOException unreadable) {
            warnings.add("the backup's users.yml could not be read, so its accounts are not listed");
            return List.of();
        }
    }

    private List<String> notInstalled(Scan scan) {
        List<String> warnings = new ArrayList<>();
        warnUnknownSetting(scan.site(), warnings);
        for (String key : participantKeys(scan.manifest(), scan.pluginKeys())) {
            if (participants.find(key).isEmpty()) {
                warnings.add("participant '" + key + "' is not installed here, so its data stays unrestored");
            }
        }
        return warnings;
    }

    private List<RestoreReport.ParticipantOutcome> offered(Scan scan) {
        return participantKeys(scan.manifest(), scan.pluginKeys()).stream()
                .map(key -> new RestoreReport.ParticipantOutcome(key,
                        participants.find(key).isPresent() ? "offered" : "not-installed")).toList();
    }

    /** The files that hold a site's people, roles and grants. */
    private static final String USERS_FILE = "users.yml";
    private static final List<String> ACCOUNT_FILES = List.of(USERS_FILE, "roles.yml", "permissions.yml");

    /** A check or change made on the staged site after validation and before the swap. */
    @FunctionalInterface
    private interface StagingStep {
        void apply(BackupManifest manifest, Path staging) throws IOException;
    }

    /**
     * Refuses an archive of a site other than {@code expected}: the manifest's site id and the archived
     * {@code site.yml}'s id must each be absent or that one.
     */
    private static void requireSameSite(String expected, BackupManifest manifest, Path staging) throws IOException {
        requireSameSite(expected, manifest, readArchivedSite(staging.resolve("site.yml")));
    }

    private static void requireSameSite(String expected, BackupManifest manifest, ArchivedSite archived)
            throws SiteMismatchException {
        for (String named : java.util.Arrays.asList(manifest.siteId(), archived.id())) {
            if (named != null && !named.isBlank() && !named.equals(expected)) {
                throw new SiteMismatchException(expected, named);
            }
        }
    }

    /** The site the archive must be of: {@code siteId} itself, or the one the caller named on purpose. */
    private static String expectedSite(String siteId, RestoreOptions options) {
        return options.fromSite() == null ? siteId : options.fromSite();
    }

    /** Applies the accounts choice to the staged site: keep the live site's files, disable, or drop the archive's. */
    private static void applyUsers(RestoreOptions.Users mode, Path staging, Path liveDir) throws IOException {
        switch (mode) {
            case REPLACE -> { }
            case KEEP -> {
                for (String name : ACCOUNT_FILES) {
                    Path own = liveDir.resolve(name);
                    Path archived = staging.resolve(name);
                    if (Files.isRegularFile(own, LinkOption.NOFOLLOW_LINKS)) {
                        Files.copy(own, archived, StandardCopyOption.REPLACE_EXISTING);
                    } else {
                        Files.deleteIfExists(archived);
                    }
                }
            }
            case DISABLE -> {
                Path users = staging.resolve(USERS_FILE);
                List<User> archived = readUsers(users);
                if (!archived.isEmpty()) {
                    try (OutputStream out = Files.newOutputStream(users)) {
                        Yaml.write(out, new UserFile(archived.stream().map(u -> u.withEnabled(false)).toList()));
                    }
                }
            }
            case NONE -> {
                for (String name : ACCOUNT_FILES) {
                    Files.deleteIfExists(staging.resolve(name));
                }
            }
            default -> throw new IllegalStateException("unknown users mode " + mode);
        }
    }

    /** The site's log settings ({@link SiteLogConfig}): how long its access and audit logs are kept. */
    private static final String LOG_SETTINGS = "log.yml";

    /**
     * Puts the live site's log settings in the staged copy, whatever the archive brings and whatever the options say.
     * The site's logs stay with it through a restore, and these settings say how much of them the next daily clean-up
     * deletes: taking the archive's would let a backup from another server, or one written for it, cut the audit log
     * short. Read under the site's lock, right before the swap. A site made from a backup has no logs to lose and takes
     * the archive's.
     */
    private static void keepLogSettings(Path staging, Path liveDir, List<String> warnings) throws IOException {
        Path own = liveDir.resolve(LOG_SETTINGS);
        Path archived = staging.resolve(LOG_SETTINGS);
        warnIfLogSettingsDiffer(logSettings(own), logSettings(archived), warnings);
        deleteRecursively(archived);
        if (Files.isRegularFile(own, LinkOption.NOFOLLOW_LINKS)) {
            Files.copy(own, archived);
        }
    }

    private static final String CSP_SETTINGS = "csp.yml";
    /** A restore's warning: the site had accounts, and the archive (a transfer copy, for one) brought none. */
    public static final String NO_ACCOUNTS_LEFT = "the backup carries no accounts, so the site has none of its own now";
    /** A restore's warning: the archive switched the site's strict policy off. */
    public static final String STRICT_POLICY_OFF = "the strict policy was on for this site and is off now, as in the "
            + "backup";
    /** A restore's warning: the archive switched the site's strict policy on. */
    public static final String STRICT_POLICY_ON = "the strict policy was off for this site and is on now, as in the "
            + "backup";

    /** Says that a restore that brings the archive's accounts leaves a site that had some with none. */
    private static void warnIfNoAccountsLeft(RestoreOptions.Users users, byte[] own, byte[] archived,
                                             List<String> warnings) {
        if (users == RestoreOptions.Users.KEEP) {
            return;
        }
        try {
            if (parseUsers(archived).isEmpty() && !parseUsers(own).isEmpty()) {
                warnings.add(NO_ACCOUNTS_LEFT);
            }
        } catch (IOException unreadable) {
            // The report says elsewhere that the accounts could not be read.
        }
    }

    /** The strict policy is content's to bring (the archive's pages were written for it), but never silently. */
    private static void warnIfStrictPolicyChanges(byte[] own, byte[] archived, List<String> warnings) {
        boolean before = SiteCspService.asksForStrict(own);
        if (before != SiteCspService.asksForStrict(archived)) {
            warnings.add(before ? STRICT_POLICY_OFF : STRICT_POLICY_ON);
        }
    }

    /** A settings file's content, for a comparison only; {@code null} when it is absent or cannot be read. */
    private static byte[] bytesOf(Path file) {
        try {
            return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(file) : null;
        } catch (IOException unreadable) {
            return null;
        }
    }

    private static void warnIfLogSettingsDiffer(SiteLogConfig own, SiteLogConfig archived, List<String> warnings) {
        if (!own.sameAs(archived)) {
            warnings.add("the site keeps its own log settings (" + own.describe() + "); the backup's ("
                    + archived.describe() + ") were not taken");
        }
    }

    private static SiteLogConfig logSettings(Path file) {
        try {
            return logSettings(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? Files.readAllBytes(file) : null);
        } catch (IOException unreadable) {
            return SiteLogConfig.DEFAULT;
        }
    }

    /** The settings in a {@code log.yml}; the defaults when it is absent or cannot be read, as the site then has. */
    private static SiteLogConfig logSettings(byte[] yaml) {
        try {
            SiteLogConfig read = yaml == null || yaml.length == 0 ? null
                    : Yaml.read(new ByteArrayInputStream(yaml), SiteLogConfig.class);
            return read == null ? SiteLogConfig.DEFAULT : read;
        } catch (RuntimeException unreadable) {
            return SiteLogConfig.DEFAULT;
        }
    }

    /** The users in a {@code users.yml}, read directly (never through a cache); empty when absent. */
    private static List<User> readUsers(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (InputStream in = Files.newInputStream(file)) {
            return parseUsers(in.readAllBytes());
        }
    }

    private static List<User> parseUsers(byte[] yaml) throws IOException {
        if (yaml == null || yaml.length == 0) {
            return List.of();
        }
        try {
            UserFile file = Yaml.read(new ByteArrayInputStream(yaml), UserFile.class);
            return file == null ? List.of() : file.users();
        } catch (RuntimeException unreadable) {
            throw new IOException("the backup's users.yml is not readable", unreadable);
        }
    }

    /**
     * The parts of an archived {@code site.yml} a restore decides on: its id, hosts, base URL and search-engines
     * setting. Read as plain YAML,
     * not as a site record, so an archive from an older Runway, with fields since added or renamed, is still judged.
     */
    private record ArchivedSite(String id, List<String> hosts, String baseUrl, SearchEngines searchEngines,
                                String unknownSearchEngines) {
    }

    /**
     * The archive's {@code site.yml} as the site record it will be. Refused before the swap when it is not one (a
     * status that does not exist, no name or default language): in place, the site would answer nothing and could not
     * be edited.
     *
     * @throws IOException when it is not a site record
     */
    private static Site siteRecord(byte[] yaml) throws IOException {
        Site record;
        try {
            record = Yaml.read(new ByteArrayInputStream(yaml), Site.class);
        } catch (RuntimeException unreadable) {
            throw new IOException("not a valid Runway site backup (site.yml is not a site record)", unreadable);
        }
        if (record == null) {
            throw new IOException("not a valid Runway site backup (site.yml is empty)");
        }
        return record;
    }

    private static void warnUnknownSetting(ArchivedSite site, List<String> warnings) {
        if (site.unknownSearchEngines() != null) {
            warnings.add("the backup's searchEngines value '" + site.unknownSearchEngines() + "' is neither visible "
                    + "nor hidden, so it reads as hidden");
        }
    }

    private static ArchivedSite readArchivedSite(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return new ArchivedSite(null, List.of(), null, SearchEngines.VISIBLE, null);
        }
        try (InputStream in = Files.newInputStream(file)) {
            return parseArchivedSite(in.readAllBytes());
        }
    }

    private static ArchivedSite parseArchivedSite(byte[] yaml) throws IOException {
        Object parsed;
        try {
            parsed = yaml == null || yaml.length == 0 ? null : Yaml.read(new ByteArrayInputStream(yaml), Map.class);
        } catch (RuntimeException unreadable) {
            throw new IOException("not a valid Runway site backup (site.yml is unreadable)", unreadable);
        }
        if (!(parsed instanceof Map<?, ?> map)) {
            return new ArchivedSite(null, List.of(), null, SearchEngines.VISIBLE, null);
        }
        List<String> hosts = map.get("hosts") instanceof List<?> list
                ? list.stream().filter(java.util.Objects::nonNull).map(Object::toString).toList() : List.of();
        // The setting as the site record reads it: absent is visible (an archive from before it existed).
        // An unknown value reads as hidden, and goes to the report cut short: it is the archive's text, not ours to log.
        String setting = map.get("searchEngines") == null ? "" : map.get("searchEngines").toString();
        Optional<SearchEngines> known = setting.isBlank() ? Optional.of(SearchEngines.VISIBLE)
                : SearchEngines.parseStrict(setting);
        return new ArchivedSite(map.get("id") == null ? null : map.get("id").toString(), hosts,
                map.get("baseUrl") == null ? null : map.get("baseUrl").toString(), known.orElse(SearchEngines.HIDDEN),
                known.isPresent() ? null : LogSafe.value(setting, 40));
    }

    /** The accounts in {@code file} for a report; an unreadable file is a warning, never a failed restore. */
    private static List<RestoreReport.Account> reportedAccounts(Path file, List<String> warnings) {
        try {
            return accounts(readUsers(file), warnings);
        } catch (IOException | RuntimeException unreadable) {
            warnings.add("the site's users.yml could not be read, so its accounts are not listed");
            return List.of();
        }
    }

    /**
     * Accounts as a report shows them: username, tier and whether enabled; never a hash or an address. One whose name
     * reads as an API token's is a warning: a restore brings a site's accounts back as they were, but no new account may
     * have such a name.
     */
    private static List<RestoreReport.Account> accounts(List<User> users, List<String> warnings) {
        users.stream().map(User::username).filter(User::reservedUsername).forEach(name -> warnings.add("the account '"
                + LogSafe.value(name, 80) + "' has a name reserved for API tokens: in the audit log it reads as one"));
        return users.stream().map(u -> new RestoreReport.Account(u.username(), tier(u), u.enabled())).toList();
    }

    private static String tier(User user) {
        for (String tier : List.of(mx.quest.runway.security.Roles.SUPERADMIN, mx.quest.runway.security.Roles.ADMIN,
                mx.quest.runway.security.Roles.OPERATOR)) {
            if (user.roles().contains(tier)) {
                return tier;
            }
        }
        return null;
    }

    private static String lower(Enum<?> value) {
        return value.name().toLowerCase(java.util.Locale.ROOT);
    }

    private static RestoreReport report(String siteId, BackupManifest manifest, ArchiveStats stats, boolean dryRun,
                                        String usersMode, List<RestoreReport.Account> accounts, String routingMode,
                                        List<String> hosts, String baseUrl, String consoleUrl, List<String> released,
                                        RestoreReport.SearchEnginesOutcome searchEngines,
                                        List<RestoreReport.ParticipantOutcome> participants, List<String> warnings) {
        return new RestoreReport(siteId, manifest.siteId(), manifest.purpose(), manifest.formatVersion(), dryRun,
                new RestoreReport.UsersOutcome(usersMode, accounts),
                new RestoreReport.RoutingOutcome(routingMode, hosts == null ? List.of() : hosts, baseUrl, released,
                        consoleUrl),
                searchEngines, participants, stats.entries(), stats.totalBytes(), stats.largestBytes(), warnings);
    }

    /** How many files an archive holds and how big they are uncompressed. */
    private record ArchiveStats(int entries, long totalBytes, long largestBytes) {
    }

    /** The site's record, or {@code null} when it is absent or cannot be parsed. */
    private Site readableRecord(String siteId) {
        try {
            sites.evict(siteId);
            return sites.find(siteId).orElse(null);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * Creates a <b>new</b> site {@code newId} from an uploaded backup — the inverse of restore. The archive is
     * staged and its {@code site.yml} rewritten to the new identity ({@code newId} + {@code name} + {@code hosts})
     * <em>before the folder is put in place</em>, so the clone is fully independent of the source site (which may
     * still exist). Locales and base URL are carried over from the backup.
     *
     * @throws IllegalStateException if a site with {@code newId} already exists
     * @throws IllegalArgumentException if a host is malformed or already belongs to another site ({@link SiteHosts})
     * @throws UnsupportedBackupFormatException if the archive declares a newer format than this build restores
     *                                          (nothing is created)
     * @throws IOException           if the archive is not a valid Runway backup
     */
    public Site createFromBackup(String newId, String name, List<String> hosts, InputStream in) throws IOException {
        createFromBackup(newId, name, hosts, in, RestoreOptions.Users.REPLACE);
        return sites.find(newId).orElseThrow(() -> new IOException("the created site has no record"));
    }

    /**
     * Creates a new site from a backup, as {@link #createFromBackup(String, String, List, InputStream)}, with the
     * accounts choice: {@code REPLACE} brings the archive's people, roles and grants as they were,
     * {@code DISABLE} brings them disabled, {@code NONE} brings none (the site's superadmins still reach it).
     *
     * @return what was created
     * @throws IllegalArgumentException for {@code KEEP}, which a new site has nothing to keep for
     */
    public RestoreReport createFromBackup(String newId, String name, List<String> hosts, InputStream in,
                                          RestoreOptions.Users users) throws IOException {
        return createFromBackup(newId, name, hosts, in, users, RestoreOptions.SearchEnginesChoice.FROM_BACKUP);
    }

    /**
     * Creates a new site from a backup with the accounts choice and the search-engines choice: {@code FROM_BACKUP}
     * starts the site as the archive records it, {@code HIDDEN} starts it hidden whatever the archive says (a staging
     * copy of a public site is then never indexable). The setting is part of the one atomic write of the new
     * {@code site.yml}, so no request ever sees the copy visible.
     *
     * @throws IllegalArgumentException for {@code KEEP} (accounts or search engines)
     */
    public RestoreReport createFromBackup(String newId, String name, List<String> hosts, InputStream in,
                                          RestoreOptions.Users users,
                                          RestoreOptions.SearchEnginesChoice searchEngines) throws IOException {
        return createFromBackup(newId, name, hosts, in, users, searchEngines, true);
    }

    /**
     * {@link #createFromBackup(String, String, List, InputStream, RestoreOptions.Users,
     * RestoreOptions.SearchEnginesChoice)}, saying whether the new site takes the archive's base URL.
     *
     * @param takeBaseUrl {@code false} for a caller who may not decide where a site's links point: the new site then
     *                    has none and its links use its first host, with a warning in the report when the archive had one
     */
    public RestoreReport createFromBackup(String newId, String name, List<String> hosts, InputStream in,
                                          RestoreOptions.Users users,
                                          RestoreOptions.SearchEnginesChoice searchEngines, boolean takeBaseUrl)
            throws IOException {
        requireNewSiteChoice(searchEngines);
        if (users == RestoreOptions.Users.KEEP) {
            throw new IllegalArgumentException("a new site has no accounts to keep: use replace, disable or none");
        }
        requireSafe(newId);
        // Refuse a malformed or taken host before staging the upload; the claim is checked again at the save.
        List<String> normalizedHosts = SiteHosts.normalize(hosts);
        SiteHosts.requireUnclaimed(sites, newId, normalizedHosts);
        hosts = normalizedHosts;
        // The write scope wraps the lock (HostWriteScope): plugin event callbacks run once it is released.
        try (HostWriteScope scope = HostWriteScope.enter()) {
            return createFromBackupLocked(newId, name, hosts, in, users, searchEngines, takeBaseUrl);
        }
    }

    /** A restore takes the archive's search-engines setting or keeps the site's; {@code HIDDEN} is for a new site. */
    private static void requireRestoreChoice(RestoreOptions options) {
        if (options.searchEngines() == RestoreOptions.SearchEnginesChoice.HIDDEN) {
            throw new IllegalArgumentException("a restore takes the archive's search-engines setting or keeps the "
                    + "site's: use from-backup or keep");
        }
    }

    private static void requireNewSiteChoice(RestoreOptions.SearchEnginesChoice searchEngines) {
        if (searchEngines == RestoreOptions.SearchEnginesChoice.KEEP) {
            throw new IllegalArgumentException("a new site has no search-engines setting to keep: use from-backup or "
                    + "hidden");
        }
    }

    private static String newSiteBaseUrl(String archived, boolean take, List<String> warnings) {
        if (take || archived == null) {
            return archivedBaseUrl(archived, null, warnings);
        }
        warnings.add("the new site has no base URL: the backup's (" + LogSafe.value(archived, 120) + ") was left out, "
                + "because setting one needs MANAGE_TENANCIES");
        return null;
    }

    private static SearchEngines newSiteSearchEngines(RestoreOptions.SearchEnginesChoice choice,
                                                      SearchEngines archived) {
        return choice == RestoreOptions.SearchEnginesChoice.HIDDEN ? SearchEngines.HIDDEN : archived;
    }

    private RestoreReport createFromBackupLocked(String newId, String name, List<String> hosts, InputStream in,
                                                 RestoreOptions.Users users,
                                                 RestoreOptions.SearchEnginesChoice searchEngines,
                                                 boolean takeBaseUrl) throws IOException {
        ReentrantLock lock = lockFor(newId);
        lock.lock();
        try {
            // Inside the lock: a concurrent create of the same id can't slip past the guard and clobber the
            // site the first one just wrote (the swap would otherwise move a live folder aside and replace it).
            if (sites.exists(newId)) {
                throw new IllegalStateException("a site with id '" + newId + "' already exists");
            }
            List<String> warnings = new ArrayList<>();
            // A new site starts its own logs.
            Staged staged = stageAndSwap(newId, in, false, warnings,
                    (manifest, staging) -> applyUsers(users, staging, null), (source, staging) -> {
                        // The archive's record carries the SOURCE identity: the new one is written before the swap.
                        // Another site may have taken the id or a host while the upload was staged.
                        if (sites.exists(newId)) {
                            throw new IllegalStateException("a site with id '" + newId + "' already exists");
                        }
                        SiteHosts.requireUnclaimed(sites, newId, hosts);
                        String siteName = (name == null || name.isBlank()) ? source.name() : name.strip();
                        // The editorial level travels: a site that required review keeps requiring it in its copy. So
                        // does the search-engines setting: a copy of a hidden site starts hidden, and so does any copy
                        // asked to.
                        Site created = new Site(newId, siteName, hosts, source.defaultLocale(), source.locales(),
                                newSiteBaseUrl(source.baseUrl(), takeBaseUrl, warnings), SiteStatus.ACTIVE, false,
                                null, source.editorial(),
                                newSiteSearchEngines(searchEngines, source.searchEngines()));
                        return new Settled(created, List.of(), new RestoreReport.SearchEnginesOutcome(
                                searchEngines.key(), source.searchEngines().key(), created.searchEngines().key()));
                    });
            Site created = staged.record().site();
            try {
                // A backup import: mark it so birth-time default seeders (e.g. the favicon) stand down — an
                // imported site must be a faithful copy of its backup, never gaining a default the source lacked.
                events.publishEvent(SiteChangedEvent.createdFromBackup(newId));
                List<RestoreReport.ParticipantOutcome> outcomes = importParticipants(newId, staged.pluginData(),
                        staged.manifest());
                log.info("created site '{}' from an uploaded backup (users: {}, search engines: {})", newId,
                        lower(users), created.searchEngines().key());
                return report(newId, staged.manifest(), staged.stats(), false, lower(users),
                        reportedAccounts(layout.siteDir(newId).resolve(USERS_FILE), warnings), "new", created.hosts(),
                        created.baseUrl(), null, List.of(), staged.record().searchEngines(), outcomes, warnings);
            } catch (RuntimeException failed) {
                // Announcing the new site failed: undo it, so no phantom blocks a retry.
                sites.evict(newId);
                deleteRecursively(layout.siteDir(newId));
                throw failed;
            } finally {
                deleteRecursively(staged.work());
            }
        } finally {
            lock.unlock();
        }
    }

    /** The result of staging a backup: the manifest, the plugin data to import, and the work dir to clean up. */
    private record Staged(BackupManifest manifest, Map<String, Map<String, byte[]>> pluginData, Path work,
                          boolean settled, ArchiveStats stats, Settled record) {
    }

    /**
     * What the swapped-in site is.
     *
     * @param site          its record, as written to {@code site.yml}
     * @param released      the archive's hosts left out because another site answers on them
     * @param searchEngines the setting before, in the archive and now
     */
    private record Settled(Site site, List<String> released, RestoreReport.SearchEnginesOutcome searchEngines) {
    }

    /**
     * Decides the record the staged site goes live with, from the archive's. Runs under {@link SiteHosts#CLAIMS} and
     * the site's own lock, right before the swap and under the same hold, so nothing it read can change in between: a
     * site hidden, suspended or given other hosts while a large archive was unpacked keeps that.
     */
    @FunctionalInterface
    private interface Settling {
        Settled apply(Site archived, Path staging) throws IOException;
    }

    /**
     * Extracts + validates the archive into a staging dir and atomically swaps it into {@code siteId}'s folder.
     * Publishes no event and imports no participant data — the caller owns the lifecycle (restore vs create),
     * so create can rewrite the identity before anything observes the swapped-in files. {@code keepTransient}: the
     * live site's logs and stats stay with it (a restore), or are dropped (a new site starts its own). The previous copy
     * stays in the work folder, which the caller deletes: removing a large one is not done under the locks.
     */
    private Staged stageAndSwap(String siteId, InputStream in, boolean keepTransient, List<String> warnings,
                                StagingStep step, Settling settling) throws IOException {
        Path siteDir = layout.siteDir(siteId);
        Path work = workDir(siteId);
        Path staging = work.resolve("staging");
        Path old = work.resolve("old");
        if (Files.exists(work, LinkOption.NOFOLLOW_LINKS)) {
            // A previous swap may have left the site's logs (or, after a crash, the site itself) here: finish it
            // first, and refuse rather than delete it when that fails.
            try {
                settle(siteDir, work);
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
        }
        deleteRecursively(work);
        Files.createDirectories(staging);
        // TOCTOU guard: between the delete above and this create, a local attacker could plant a symlink at
        // `work`/`staging` and redirect the extraction outside the storage tree (resolveConfined below is lexical
        // and would not notice). Verify the freshly-created staging really lives under the work root — a planted
        // symlink makes its real path escape that prefix, and we abort before writing a single entry.
        Path expectedWorkRoot = layout.sites().toRealPath().resolve(WORK_DIR);
        if (!staging.toRealPath().startsWith(expectedWorkRoot)) {
            deleteRecursively(work);
            throw new IOException("restore staging resolved outside the work root — refusing (possible symlink attack)");
        }

        Map<String, Map<String, byte[]>> pluginData = new LinkedHashMap<>();
        BackupManifest manifest = null;
        int stagedFiles = 0;
        int entries = 0;
        long total = 0;
        long largest = 0;
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(in))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                long size;
                if (name.equals(MANIFEST)) {
                    // Bound the manifest read too — a bomb wearing manifest.yml's name would otherwise OOM the parser.
                    byte[] bytes = Zips.readBounded(zip, maxEntryBytes);
                    size = bytes.length;
                    manifest = Yaml.read(new ByteArrayInputStream(bytes), BackupManifest.class);
                    // Refuse a newer archive format as soon as we know it — before streaming the rest to disk.
                    requireSupportedFormat(manifest);
                } else if (name.startsWith(SITE_PREFIX)) {
                    Path target = PathSafety.resolveConfined(staging, name.substring(SITE_PREFIX.length()));
                    Files.createDirectories(target.getParent());
                    // Stream to disk under the per-entry cap so a highly-compressible entry can't fill the staging disk.
                    try (OutputStream fileOut = Files.newOutputStream(target)) {
                        size = Zips.copyBounded(zip, fileOut, maxEntryBytes);
                    }
                    restoreModificationTime(target, entry);
                    stagedFiles++;
                } else if (name.startsWith(PLUGIN_PREFIX)) {
                    // Read into memory under the per-entry cap — the heap-exhaustion vector this guard closes.
                    byte[] bytes = Zips.readBounded(zip, maxEntryBytes);
                    size = bytes.length;
                    collectPluginEntry(pluginData, name.substring(PLUGIN_PREFIX.length()), bytes);
                } else {
                    // Unrecognized entry: bound-drain it. Leaving it unread makes the next getNextEntry() inflate
                    // the whole (possibly bomb) entry while skipping — an unbounded CPU/time DoS past validation.
                    size = Zips.copyBounded(zip, OutputStream.nullOutputStream(), maxEntryBytes);
                }
                entries++;
                total += size;
                largest = Math.max(largest, size);
            }
        } catch (RuntimeException | IOException ex) {
            deleteRecursively(work);
            throw ex;
        }

        // VALIDATE before the destructive swap — a recognizable, non-empty Runway backup. A garbage / empty /
        // non-Runway archive stages no manifest or no site.yml, so it is rejected with the live site untouched.
        if (manifest == null || stagedFiles == 0 || !Files.isRegularFile(staging.resolve("site.yml"))) {
            deleteRecursively(work);
            throw new IOException("not a valid Runway site backup (missing manifest.yml or site content)");
        }
        Path recordFile = staging.resolve("site.yml");
        Site archived;
        boolean rewrite;
        try {
            step.apply(manifest, staging);   // the caller's checks and changes, with the live site still untouched
            byte[] yaml = Files.readAllBytes(recordFile);
            archived = siteRecord(yaml);
            ArchivedSite raw = parseArchivedSite(yaml);
            warnUnknownSetting(raw, warnings);
            rewrite = raw.unknownSearchEngines() != null; // so the value is not logged at every later read
        } catch (IOException | RuntimeException refused) {
            deleteRecursively(work);
            throw refused;
        }
        warnings.addAll(warnParticipantDrift(siteId, manifest, pluginData));
        BackupManifest read = manifest;
        ArchiveStats stats = new ArchiveStats(entries, total, largest);
        synchronized (SiteHosts.CLAIMS) {
            return sites.locked(siteId, () -> {
                Settled record;
                try {
                    record = settling.apply(archived, staging);
                    if (!record.site().equals(archived) || rewrite) {
                        try (OutputStream out = Files.newOutputStream(recordFile)) {
                            Yaml.write(out, record.site());
                        }
                    }
                } catch (IOException | RuntimeException refused) {
                    deleteRecursively(work);
                    throw refused;
                }
                boolean settled = swapIntoPlace(siteDir, staging, old, keepTransient);
                return new Staged(read, pluginData, work, settled, stats, record);
            });
        }
    }

    /**
     * The format gate: an archive with no {@code formatVersion} is format 1 (every archive written before the field
     * existed); anything up to {@link BackupManifest#SUPPORTED_FORMAT_VERSION} restores; a higher version was
     * written by a newer Runway and is refused, because this build could silently drop what it does not
     * understand. Below 1 is not a version any Runway writes, so the archive is not a valid backup.
     */
    private static void requireSupportedFormat(BackupManifest manifest) throws IOException {
        if (manifest == null) {
            return; // an empty manifest entry: rejected after staging as "not a valid Runway site backup"
        }
        int format = manifest.formatVersion();
        if (format > BackupManifest.SUPPORTED_FORMAT_VERSION) {
            throw new UnsupportedBackupFormatException(format, BackupManifest.SUPPORTED_FORMAT_VERSION);
        }
        if (format < 1) {
            throw new IOException("not a valid Runway site backup (formatVersion " + format + ")");
        }
    }

    /** Imports each plugin participant's data (failure-tolerant — a bad participant never fails the restore). */
    private List<RestoreReport.ParticipantOutcome> importParticipants(String siteId,
                                                                    Map<String, Map<String, byte[]>> pluginData,
                                                                    BackupManifest manifest) {
        Map<String, String> outcome = new LinkedHashMap<>();
        for (String key : participantKeys(manifest, pluginData.keySet())) {
            outcome.put(key, participants.find(key).isPresent() ? "imported" : "not-installed");
        }
        SiteRef ref = new SiteRef(siteId);
        for (BackupParticipant participant : participants.all()) {
            try {
                participant.importInto(new ZipBackup.Reader(pluginData.getOrDefault(participant.key(), Map.of())), ref);
            } catch (RuntimeException | LinkageError | IOException e) {
                // Contained: the site files ARE restored; this participant's data is not. Logged (with the stack, once a
                // minute per participant), counted against its plugin, and the next participant still runs.
                participants.guard().record(participant, ContributionGuard.Axis.BACKUP_IMPORT, participant.key(), e);
                if (outcome.containsKey(participant.key())) {
                    outcome.put(participant.key(), "failed");
                }
            }
        }
        return outcome.entrySet().stream()
                .map(e -> new RestoreReport.ParticipantOutcome(e.getKey(), e.getValue())).toList();
    }

    // --- stored backups (deployment-root backups/<siteId>/) ---------------------------------------

    /** Ends the name of a backup still being written, so that no list, retention or restore takes it for one. */
    private static final String UNFINISHED = ".part";

    /** Removes what a backup that never finished (a full disk, a stopped server) left in {@code dir}. */
    private static void clearUnfinished(Path dir) throws IOException {
        List<Path> dead;
        try (Stream<Path> entries = Files.list(dir)) {
            dead = entries.filter(p -> p.getFileName().toString().endsWith(".zip" + UNFINISHED)).toList();
        }
        for (Path file : dead) {
            Files.deleteIfExists(file);
        }
    }

    /**
     * Creates a backup file under the deployment-root {@code backups/<siteId>/} and returns its name. It gets that name
     * only once complete: a failure leaves nothing behind that looks like a backup.
     */
    public String create(String siteId) throws IOException {
        requireSafe(siteId);
        Path dir = backupDir(siteId);
        Files.createDirectories(dir);
        String name = "backup-" + STAMP.format(Instant.now()) + ".zip";
        Path file = dir.resolve(name);
        ReentrantLock lock = lockFor(siteId);
        lock.lock(); // so an unfinished file found here is a dead one, never another thread's
        try {
            clearUnfinished(dir);
            Path unfinished = dir.resolve(name + UNFINISHED);
            try {
                try (OutputStream out = Files.newOutputStream(unfinished)) {
                    backup(siteId, out);
                }
                move(unfinished, file);
            } catch (IOException | RuntimeException failed) {
                Files.deleteIfExists(unfinished);
                throw failed;
            }
        } finally {
            lock.unlock();
        }
        log.info("created backup '{}' for site '{}'", name, siteId);
        prune(siteId);
        mirrorOffsite(siteId, name, file);
        return name;
    }

    /**
     * Copies a freshly-written backup to the configured off-host directory ({@code <offsite-dir>/<siteId>/<name>})
     * and prunes the off-host copies under the same retention. <b>Best-effort:</b> a failure (target unmounted /
     * read-only) is logged and swallowed — the local backup already succeeded, so an off-host hiccup must not
     * report the backup as failed. No-op when no off-host directory is configured.
     */
    private void mirrorOffsite(String siteId, String name, Path localFile) {
        if (offsiteDir == null) {
            return;
        }
        ReentrantLock lock = lockFor(siteId); // one copy of a site at a time, so none removes another's unfinished file
        lock.lock();
        try {
            Path dir = PathSafety.resolveWithin(offsiteDir, siteId); // siteId already validated safe
            Files.createDirectories(dir);
            try {
                clearUnfinished(dir);
            } catch (IOException kept) {
                log.debug("unfinished off-host copies of site '{}' stay: {}", siteId, kept.toString());
            }
            copyWhole(localFile, dir.resolve(name));
            log.info("mirrored backup '{}' for site '{}' to off-host {}", name, siteId, dir);
            pruneOffsiteDir(dir, siteId);
        } catch (IOException | RuntimeException e) {
            log.warn("off-host backup mirror failed for site '{}' (local backup succeeded): {}", siteId, e.toString());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Copies {@code from} so that {@code to} appears only when it is whole. A share may let files be created and never
     * renamed or deleted, a usual guard against ransomware: there the copy goes straight to its name.
     */
    static void copyWhole(Path from, Path to) throws IOException {
        Path unfinished = to.resolveSibling(to.getFileName() + UNFINISHED);
        try {
            Files.copy(from, unfinished, StandardCopyOption.REPLACE_EXISTING);
            move(unfinished, to);
        } catch (IOException | RuntimeException failed) {
            boolean whole = Files.exists(unfinished) && Files.size(unfinished) == Files.size(from);
            try {
                Files.deleteIfExists(unfinished);
            } catch (IOException stays) {
                failed.addSuppressed(stays);
            }
            if (!whole) {
                throw failed;
            }
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Applies the retention policy to the off-host copies of one site (same rules as {@link #prune}). */
    private void pruneOffsiteDir(Path dir, String siteId) {
        if (retention.getMaxCount() <= 0 && retention.getMaxAgeDays() <= 0) {
            return;
        }
        List<Path> zips;
        try (Stream<Path> entries = Files.list(dir)) {
            zips = entries.filter(p -> p.getFileName().toString().endsWith(".zip"))
                    .sorted(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed()) // newest first
                    .toList();
        } catch (IOException e) {
            log.warn("could not list off-host backups for site '{}' to prune: {}", siteId, e.toString());
            return;
        }
        List<Path> victims = new java.util.ArrayList<>();
        int max = retention.getMaxCount();
        if (max > 0 && zips.size() > max) {
            victims.addAll(zips.subList(max, zips.size()));
        }
        int ageDays = retention.getMaxAgeDays();
        if (ageDays > 0) {
            Instant cutoff = Instant.now().minus(java.time.Duration.ofDays(ageDays));
            for (Path p : zips) {
                try {
                    if (Files.getLastModifiedTime(p).toInstant().isBefore(cutoff) && !victims.contains(p)) {
                        victims.add(p);
                    }
                } catch (IOException ignored) {
                    // an unreadable mtime just means we don't age-prune that file this pass
                }
            }
        }
        for (Path victim : victims) {
            try {
                if (Files.deleteIfExists(victim)) {
                    log.info("pruned off-host backup '{}' for site '{}'", victim.getFileName(), siteId);
                }
            } catch (IOException e) {
                log.warn("could not prune off-host backup '{}': {}", victim, e.toString());
            }
        }
    }

    /**
     * Applies the {@link BackupProperties.Retention} policy to a site's stored backups: drops those beyond
     * the newest {@code maxCount}, then those older than {@code maxAgeDays}. The just-written backup is the
     * newest and is therefore never pruned. Best-effort — a prune failure is logged, never propagated, so a
     * successful backup is never reported as failed because cleanup of an <em>old</em> file hiccuped.
     *
     * <p>Runs under the per-site lock so a concurrent {@code create}/{@code restore} on the same site cannot
     * race the deletions.
     */
    private void prune(String siteId) {
        if (retention.getMaxCount() <= 0 && retention.getMaxAgeDays() <= 0) {
            return; // both dimensions off — accumulate without bound (the pre-retention behaviour)
        }
        ReentrantLock lock = lockFor(siteId);
        lock.lock();
        try {
            List<StoredBackup> stored = list(siteId); // newest first
            List<StoredBackup> victims = new java.util.ArrayList<>();
            int max = retention.getMaxCount();
            if (max > 0 && stored.size() > max) {
                victims.addAll(stored.subList(max, stored.size()));
            }
            int ageDays = retention.getMaxAgeDays();
            if (ageDays > 0) {
                Instant cutoff = Instant.now().minus(java.time.Duration.ofDays(ageDays));
                for (StoredBackup b : stored) {
                    if (Instant.parse(b.modifiedAt()).isBefore(cutoff) && !victims.contains(b)) {
                        victims.add(b);
                    }
                }
            }
            for (StoredBackup victim : victims) {
                if (delete(siteId, victim.name())) {
                    log.info("pruned stored backup '{}' for site '{}' (retention policy)", victim.name(), siteId);
                }
            }
        } catch (RuntimeException e) {
            log.warn("backup retention prune failed for site '{}' (backup itself succeeded)", siteId, e);
        } finally {
            lock.unlock();
        }
    }

    /** The stored backups for a site, newest first. */
    public List<StoredBackup> list(String siteId) {
        if (!PathSafety.isSafeId(siteId)) {
            return List.of();
        }
        Path dir = backupDir(siteId);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.filter(p -> p.getFileName().toString().endsWith(".zip"))
                    .map(BackupService::describe)
                    .sorted(Comparator.comparing(StoredBackup::name).reversed())
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("listing backups for " + siteId, e);
        }
    }

    /** The path to a stored backup for download, or empty if the name is unsafe or the file is absent. */
    public Optional<Path> file(String siteId, String name) {
        Path resolved = resolveBackup(siteId, name);
        return (resolved != null && Files.isRegularFile(resolved)) ? Optional.of(resolved) : Optional.empty();
    }

    /** Deletes a stored backup; {@code true} if one was removed. */
    public boolean delete(String siteId, String name) {
        Path resolved = resolveBackup(siteId, name);
        if (resolved == null) {
            return false;
        }
        try {
            return Files.deleteIfExists(resolved);
        } catch (IOException e) {
            throw new UncheckedIOException("deleting backup " + name, e);
        }
    }

    /** Restores a site from one of its stored backups. */
    public void restoreStored(String siteId, String name) throws IOException {
        restoreStored(siteId, name, false);
    }

    /** Restores a site from one of its stored backups; {@code keepRouting} as {@link #restore(String, InputStream, boolean)}. */
    public void restoreStored(String siteId, String name, boolean keepRouting) throws IOException {
        restoreStored(siteId, name, keepRouting ? RestoreOptions.site(RestoreOptions.Users.REPLACE)
                : RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.ARCHIVE));
    }

    /** Restores a site from one of its stored backups, as {@link #restore(String, InputStream, RestoreOptions)}. */
    public RestoreReport restoreStored(String siteId, String name, RestoreOptions options) throws IOException {
        try (InputStream in = Files.newInputStream(storedFile(siteId, name))) {
            return restore(siteId, in, options);
        }
    }

    /** A dry run of {@link #restoreStored(String, String, RestoreOptions)}. */
    public RestoreReport inspectStored(String siteId, String name, RestoreOptions options) throws IOException {
        try (InputStream in = Files.newInputStream(storedFile(siteId, name))) {
            return inspect(siteId, in, options);
        }
    }

    private Path storedFile(String siteId, String name) throws IOException {
        Path resolved = resolveBackup(siteId, name);
        if (resolved == null || !Files.isRegularFile(resolved)) {
            throw new java.nio.file.NoSuchFileException("no such backup: " + name);
        }
        return resolved;
    }

    // --- internals ---------------------------------------------------------------------------------

    /** Archives every regular file under {@code root}, never following a symlink out of the tenant folder. */
    private void zipTree(ZipOutputStream zip, Path root, BackupPurpose purpose,
                         Map<String, PluginSiteData> declarations) throws IOException {
        for (Path file : files(root)) {
            String rel = root.relativize(file).toString().replace('\\', '/');
            if (isTransient(rel)) {
                continue; // logs and usage stats are transient — they never travel in a content backup
            }
            if (!purpose.carriesSecrets() && (isWithheldFromTransfer(rel) || pendingWorkOmission(rel) != null
                    || personalDataOmission(rel, declarations) != null || unreadableSettings(rel, file))) {
                continue;
            }
            // Opened before the archive gets an entry for it: a page or picture deleted since the walk is simply not in
            // the backup, instead of ending it with half an entry written.
            try (InputStream content = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] sanitised = purpose.carriesSecrets() ? null : sanitiseForTransfer(rel, file);
                ZipEntry entry = new ZipEntry(SITE_PREFIX + rel);
                // Carry the file's modification time in the archive. A page's <lastmod> in the sitemap derives
                // from its mtime, so a restore that stamped everything "now" told every search engine that the
                // whole site had just been rewritten — the one signal a sitemap exists to give, made false by
                // an operation that changed no content at all. (Also fixes the flip side: a restored site
                // looked freshly edited in the console's own listings.)
                entry.setLastModifiedTime(Files.getLastModifiedTime(file));
                zip.putNextEntry(entry);
                if (sanitised != null) {
                    zip.write(sanitised);
                } else {
                    content.transferTo(zip);
                }
                zip.closeEntry();
            } catch (NoSuchFileException gone) {
                log.debug("'{}' was deleted while its site was backed up", rel);
            }
        }
    }

    /**
     * The regular files under {@code root}, sorted: no directory, no symlink (even to a regular file) and nothing
     * followed out of the tenant folder. The site keeps working while it is read, so a file or folder that goes away
     * meanwhile is passed over; any other failure still fails the backup. Scratch pages and the temporary files of a
     * save in progress ({@link #isScratch}) are no part of the site.
     */
    private static List<Path> files(Path root) throws IOException {
        List<Path> found = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && !isScratch(root.relativize(file).toString().replace('\\', '/'))) {
                    found.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (failure instanceof NoSuchFileException && !file.equals(root)) {
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                return failure == null ? FileVisitResult.CONTINUE : visitFileFailed(dir, failure);
            }
        });
        found.sort(null);
        return found;
    }

    /** A page rendered for a preview or a check and then deleted, or a file being saved ({@code AtomicFiles}). */
    private static boolean isScratch(String rel) {
        return rel.startsWith("templates/" + PageAuthoringValidator.SCRATCH_SLUG_PREFIX)
                || BEING_SAVED.matcher(rel.substring(rel.lastIndexOf('/') + 1)).matches();
    }

    /** {@code .<file name>.<number>.tmp}, as {@code AtomicFiles} names a file before the rename that saves it. */
    private static final Pattern BEING_SAVED = Pattern.compile("\\..+\\.\\d+\\.tmp");

    /** Transient per-site data (access/audit logs, bandwidth stats) excluded from the content backup. */
    private static boolean isTransient(String rel) {
        return TRANSIENT_DIRS.stream().anyMatch(dir -> rel.equals(dir) || rel.startsWith(dir + "/"));
    }

    private static void collectPluginEntry(Map<String, Map<String, byte[]>> into, String rest, byte[] bytes) {
        int slash = rest.indexOf('/');
        if (slash > 0 && slash < rest.length() - 1) {
            into.computeIfAbsent(rest.substring(0, slash), k -> new LinkedHashMap<>())
                    .put(rest.substring(slash + 1), bytes);
        }
    }

    private List<String> warnParticipantDrift(String siteId, BackupManifest manifest,
                                              Map<String, Map<String, byte[]>> data) {
        List<String> warnings = new ArrayList<>();
        for (String key : participantKeys(manifest, data.keySet())) {
            if (participants.find(key).isEmpty()) {
                log.warn("backup of '{}' carries data of participant '{}' which is not installed — it stays "
                        + "unrestored", siteId, key);
                warnings.add("participant '" + key + "' is not installed here, so its data stays unrestored");
            }
        }
        return warnings;
    }

    /** Every participant the archive names or carries data for, manifest order first. */
    private static java.util.Set<String> participantKeys(BackupManifest manifest, java.util.Collection<String> data) {
        java.util.Set<String> keys = new java.util.LinkedHashSet<>();
        if (manifest.participants() != null) {
            keys.addAll(manifest.participants());
        }
        keys.addAll(data);
        return keys;
    }

    /**
     * Atomic same-filesystem swap: current → old, staged → live; restore the original on failure. The caller deletes
     * the work folder, {@code old} with it, once this returns {@code true}.
     *
     * <p><b>The site's logs and usage stats stay with the site</b> when {@code keepTransient} (a restore): a backup
     * never carries them, so the swap alone would start the audit journal again from nothing — and a restore is
     * exactly the act a journal must survive. They stay inside {@code old} until the new copy is in place, then
     * {@link #settle} merges them in. Until that has succeeded the work folder is kept: the next restore of the
     * site, or the next start ({@link BackupRestoreRecovery}), settles it again, so neither a crash nor a failed
     * merge loses them. Whatever an archive carries under those names is discarded first: a backup never writes
     * them, so a crafted one must not plant journal lines.
     *
     * <p>The log writer and the bandwidth flush create these folders on demand, so a write landing between the two
     * renames recreates the site folder and the second rename fails. That folder (it holds no {@code site.yml}) is
     * set aside as {@code late} and the rename retried once; its lines are merged like the others.
     *
     * @return whether the work folder holds nothing more of the site's and may be deleted
     */
    private static boolean swapIntoPlace(Path siteDir, Path staging, Path old, boolean keepTransient)
            throws IOException {
        for (String name : TRANSIENT_DIRS) {
            deleteRecursively(staging.resolve(name));
        }
        Path work = old.getParent();
        Path late = work.resolve(LATE_DIR);
        try {
            if (Files.exists(siteDir)) {
                move(siteDir, old);
            }
            try {
                move(staging, siteDir);
            } catch (IOException recreated) {
                if (!setAsideIfNotASite(siteDir, late)) {
                    throw recreated;
                }
                move(staging, siteDir);
            }
        } catch (IOException swapFailed) {
            if (Files.exists(old)) {
                try {
                    settle(siteDir, work); // rolls the original back, with any lines written meanwhile
                } catch (IOException | UncheckedIOException rollbackFailed) {
                    // Leave `old` in place as the recovery copy — the startup sweep rolls it forward. Do NOT
                    // delete it (it may hold the ONLY copy of the original site).
                    swapFailed.addSuppressed(rollbackFailed);
                }
            }
            throw swapFailed;
        }
        if (keepTransient) {
            try {
                settle(siteDir, work);
            } catch (IOException | UncheckedIOException e) {
                // The restore itself succeeded. The site's previous logs stay in the work folder for the next try.
                log.warn("could not carry the logs of site folder {} over the restore yet; the next restore of "
                        + "the site or the next start does", siteDir, e);
                return false;
            }
        }
        return true;
    }

    /**
     * Finishes what a swap left in its work folder: the site's previous copy ({@code old}) and the lines written
     * while the site folder was away ({@code late}). Used after a swap, before the next restore of the same site,
     * and by the startup sweep. A site folder holding no {@code site.yml} is never taken for the site.
     * <ul>
     *   <li>{@code old} and no site folder: the swap never completed — {@code old} goes back, followed by the
     *       {@code late} lines;</li>
     *   <li>{@code old} and the site: the swap completed — the {@code late} and then the {@code old} lines go
     *       before the site's own;</li>
     *   <li>no {@code old}: a rollback put the original back — the {@code late} lines go after its own.</li>
     * </ul>
     * Each merged file is removed from the work folder, so a run that fails half-way can simply be repeated.
     *
     * @return whether the previous copy was rolled back into place
     * @throws IOException when a move or a merge fails; the work folder must then be kept
     */
    static boolean settle(Path siteDir, Path workDir) throws IOException {
        Path old = workDir.resolve("old");
        Path late = workDir.resolve(LATE_DIR);
        if (!Files.exists(old, LinkOption.NOFOLLOW_LINKS)) {
            mergeTransient(late, siteDir, false);
            return false;
        }
        setAsideIfNotASite(siteDir, late);
        if (!Files.exists(siteDir, LinkOption.NOFOLLOW_LINKS)) {
            move(old, siteDir);
            mergeTransient(late, siteDir, false);
            return true;
        }
        mergeTransient(late, siteDir, true);
        mergeTransient(old, siteDir, true);
        return false;
    }

    /** The site folder's transient sub-folders, as {@link #isTransient(String)} names them. */
    static final List<String> TRANSIENT_DIRS = List.of("logs", "stats");

    /** Beside {@code old} in a restore's work folder: a site folder a late write recreated mid-swap. */
    static final String LATE_DIR = "late";

    /**
     * Moves {@code siteDir} to {@code aside} when it exists but holds no {@code site.yml} — a folder a log or stats
     * write recreated, not a site — merging it after whatever {@code aside} already holds.
     *
     * @return whether {@code siteDir} was set aside
     */
    static boolean setAsideIfNotASite(Path siteDir, Path aside) throws IOException {
        if (!Files.isDirectory(siteDir, LinkOption.NOFOLLOW_LINKS) || Files.exists(siteDir.resolve("site.yml"))) {
            return false;
        }
        if (Files.exists(aside, LinkOption.NOFOLLOW_LINKS)) {
            mergeTransient(siteDir, aside, false);
            deleteRecursively(siteDir);
        } else {
            move(siteDir, aside);
        }
        return true;
    }

    /**
     * Moves the transient files under {@code from} ({@link #TRANSIENT_DIRS}) into the site folder {@code into}.
     * A file {@code into} lacks is moved; a log both have is joined, {@code from}'s lines first when
     * {@code fromIsOlder} (the journal is read in file order, so the order of the lines is the order of the events);
     * a stats file both have keeps {@code into}'s, which the bandwidth service rewrites whole from memory. Symlinks
     * and other non-regular files are left behind. Missing folders are a no-op. A line the log writer appends to a
     * joined file during the copy is lost: a window of one file copy, during a restore.
     */
    static void mergeTransient(Path from, Path into, boolean fromIsOlder) throws IOException {
        if (!Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(into, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        for (String name : TRANSIENT_DIRS) {
            Path root = from.resolve(name);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            List<Path> files;
            try (Stream<Path> walk = Files.walk(root)) {
                files = walk.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).toList();
            }
            for (Path file : files) {
                Path target = into.resolve(name).resolve(root.relativize(file).toString());
                Files.createDirectories(target.getParent());
                if (moveIfAbsent(file, target)) {
                    continue;
                }
                if (name.equals("logs") && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    // Streamed through a sibling file: today's access log of a busy site can be large.
                    Path joined = target.resolveSibling(target.getFileName() + ".joining");
                    try (OutputStream out = Files.newOutputStream(joined)) {
                        Files.copy(fromIsOlder ? file : target, out);
                        Files.copy(fromIsOlder ? target : file, out);
                    }
                    move(joined, target);
                }
                Files.delete(file); // merged (or superseded): a re-run must not join it twice
            }
        }
    }

    /**
     * Moves {@code file} to {@code target} unless {@code target} exists, atomically: a hard link fails when the
     * name is taken, where a rename would replace a log the writer has just created. Falls back to a checked move
     * on a filesystem without hard links.
     *
     * @return whether the file was moved
     */
    private static boolean moveIfAbsent(Path file, Path target) throws IOException {
        try {
            Files.createLink(target, file);
        } catch (FileAlreadyExistsException taken) {
            return false;
        } catch (UnsupportedOperationException noLinks) {
            try {
                Files.move(file, target); // no REPLACE_EXISTING: refuses an existing target
                return true;
            } catch (FileAlreadyExistsException taken) {
                return false;
            }
        }
        Files.delete(file);
        return true;
    }

    /** A same-filesystem rename, atomic where the filesystem supports it. */
    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to);
        }
    }

    private static StoredBackup describe(Path file) {
        try {
            return new StoredBackup(file.getFileName().toString(), Files.size(file),
                    Files.getLastModifiedTime(file).toInstant().toString());
        } catch (IOException e) {
            throw new UncheckedIOException("reading backup metadata " + file, e);
        }
    }

    private ReentrantLock lockFor(String siteId) {
        return locks.computeIfAbsent(siteId, k -> new ReentrantLock());
    }

    /**
     * A deleted site leaves nothing in the restore work folder: a previous copy waiting there for its logs would come
     * back as the site at the next start ({@link #settle}). A restore under way holds the site's lock; it finds the site
     * gone at its swap and cleans up after itself.
     */
    @EventListener
    @Order(KernelEventOrder.RESOURCES)
    public void onSiteDeleted(SiteChangedEvent event) {
        if (event.kind() != SiteChangedEvent.Kind.DELETED) {
            return;
        }
        ReentrantLock lock = lockFor(event.siteId());
        if (lock.tryLock()) {
            try {
                deleteRecursively(workDir(event.siteId()));
            } catch (UncheckedIOException e) {
                log.warn("could not remove the restore work folder of the deleted site '{}': {}", event.siteId(),
                        e.toString());
            } finally {
                lock.unlock();
            }
        }
    }

    private Path workDir(String siteId) {
        return layout.sites().resolve(WORK_DIR).resolve(siteId);
    }

    private Path backupDir(String siteId) {
        return PathSafety.resolveConfined(layout.backups(), siteId);
    }

    /** Resolves a stored backup path, or {@code null} if the site id or name is unsafe. */
    private Path resolveBackup(String siteId, String name) {
        if (!PathSafety.isSafeId(siteId) || name == null || !name.endsWith(".zip")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.contains("..")) {
            return null;
        }
        return PathSafety.resolveConfined(backupDir(siteId), name);
    }

    private static void requireSafe(String siteId) {
        if (!PathSafety.isSafeId(siteId)) {
            throw new IllegalArgumentException("unsafe site id: " + siteId);
        }
    }

    static void deleteRecursively(Path dir) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new UncheckedIOException("deleting " + path, e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("walking " + dir, e);
        }
    }

    /**
     * Restores a staged file's modification time from its archive entry, when the archive carries one.
     *
     * <p>Best-effort by design: an archive written before entry times were stored, or one produced by another
     * tool, simply has none — and a filesystem may refuse the call. Neither is a reason to fail a restore, so
     * the file keeps its "now" stamp and the restore proceeds. Failing here would trade a cosmetic freshness
     * signal for the operator's actual data recovery, which is the wrong way round.
     *
     * <p>Set on the staged copy rather than after the swap, so the times are already correct at the moment the
     * site becomes visible — there is no window where a restored site advertises itself as freshly rewritten.
     */
    private static void restoreModificationTime(Path target, ZipEntry entry) {
        java.nio.file.attribute.FileTime modified = entry.getLastModifiedTime();
        if (modified == null) {
            return;
        }
        try {
            Files.setLastModifiedTime(target, modified);
        } catch (IOException ignored) {
            log.debug("could not restore the modification time of {} — keeping the current one", target);
        }
    }

    // --- transfer sanitisation ----------------------------------------------------------------------

    /**
     * What a transfer copy of {@code siteId} would leave out <b>as personal data or unpublished work</b> if it were
     * made now: each declared personal path that exists (as declared — a file, or a folder ending in {@code /}),
     * {@code plugins/<id>/} for each plugin folder whose plugin is not loaded, and {@code templates/.pending/} when
     * any pending revision or review record exists. Sorted; empty when there is nothing of the kind. Shown on the backup screen, and recorded as the manifest's {@code omitted} list in the copy itself.
     *
     * @throws IllegalArgumentException if {@code siteId} is unsafe
     * @throws IOException              if the site folder cannot be walked
     */
    public List<String> transferOmissions(String siteId) throws IOException {
        requireSafe(siteId);
        return omissions(layout.siteDir(siteId), loadedSiteData());
    }

    /** The {@code siteData} declaration of every plugin loaded this boot, by id; empty in the bare test form. */
    private Map<String, PluginSiteData> loadedSiteData() {
        Map<String, PluginSiteData> out = new LinkedHashMap<>();
        if (runningPlugins != null) {
            for (LoadedPlugin plugin : runningPlugins.installed()) {
                out.put(plugin.id(), plugin.descriptor().siteData());
            }
        }
        return out;
    }

    private List<String> omissions(Path siteDir, Map<String, PluginSiteData> declarations) throws IOException {
        if (!Files.isDirectory(siteDir)) {
            return List.of();
        }
        java.util.TreeSet<String> omitted = new java.util.TreeSet<>();
        for (Path file : files(siteDir)) {
            String rel = siteDir.relativize(file).toString().replace('\\', '/');
            String label = pendingWorkOmission(rel);
            if (label == null) {
                label = personalDataOmission(rel, declarations);
            }
            if (label == null && unreadableSettings(rel, file)) {
                label = rel;
            }
            if (label != null) {
                omitted.add(label);
            }
        }
        return List.copyOf(omitted);
    }

    /**
     * Why {@code rel} (a path in the site folder) is left out of a transfer copy as plugin personal data — the label
     * the manifest records: the covering declaration (for example {@code plugins/<id>/submissions.tsv}), or
     * {@code plugins/<id>/} for a plugin that is not loaded — or {@code null} to keep it. Only files inside a
     * plugin's subtree are concerned; the plugin's settings file ({@code plugins/<id>.yml}) keeps the secret-blanking
     * rule instead.
     */
    static String personalDataOmission(String rel, Map<String, PluginSiteData> declarations) {
        if (!rel.startsWith("plugins/")) {
            return null;
        }
        String rest = rel.substring("plugins/".length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            return null; // plugins/<id>.yml, or a stray file directly in plugins/
        }
        String pluginId = rest.substring(0, slash);
        PluginSiteData data = declarations.get(pluginId);
        if (data == null) {
            return "plugins/" + pluginId + "/"; // fail-safe: an unloaded plugin's folder cannot be judged, so it stays
        }
        String declared = data.declarationCovering(rest.substring(slash + 1));
        return declared == null ? null : "plugins/" + pluginId + "/" + declared;
    }

    /**
     * Whether {@code rel} is a plugin's settings file ({@code plugins/<id>.yml}) that is not a readable set of
     * settings. A transfer copy leaves it out and lists it: nobody can tell which of its values are secrets, so it can
     * be neither blanked nor handed over as it is.
     */
    private static boolean unreadableSettings(String rel, Path file) {
        if (!rel.startsWith("plugins/") || !rel.endsWith(".yml") || rel.indexOf('/', "plugins/".length()) >= 0) {
            return false;
        }
        try (InputStream in = Files.newInputStream(file)) {
            Object parsed = Yaml.read(in, Object.class);
            return parsed != null && !(parsed instanceof Map);
        } catch (IOException | RuntimeException unreadable) {
            return true;
        }
    }

    /** The label a transfer copy's manifest records for the left-out pending editorial work. */
    static final String PENDING_OMISSION = "templates/" + mx.quest.runway.page.PendingRevisionStore.PENDING_DIR + "/";

    /**
     * {@link #PENDING_OMISSION} when {@code rel} lies under {@code templates/.pending/} — or {@code null} to keep it.
     *
     * <p>A transfer copy leaves out <b>all pending editorial work</b>: each {@code review.yml} names site accounts
     * ({@code submittedBy}, {@code returnedBy} — often email addresses) and carries the reviewer's free-text note,
     * and the revisions themselves are unpublished drafts. The recipient gets the site as it is published; a full
     * backup still carries {@code .pending} so a restore brings the review queue back. Listed in the manifest's
     * {@code omitted} like plugin personal data, so the recipient can see it was withheld rather than absent.
     */
    static String pendingWorkOmission(String rel) {
        return rel.startsWith(PENDING_OMISSION) ? PENDING_OMISSION : null;
    }

    /** Tenant files that never travel in a transfer archive, and why each one is dangerous to hand over. */
    private static boolean isWithheldFromTransfer(String rel) {
        return rel.equals("users.yml")            // sub-user records — including their password hashes
                || rel.equals("permissions.yml")  // grants naming users the recipient will not have anyway
                || rel.equals("bandwidth.csv")    // traffic history: the recipient's business, not theirs
                || YamlStore.isSetAside(rel);     // a malformed settings file: its secrets cannot be told and blanked
    }

    /**
     * The bytes to write for {@code rel} in a transfer archive, or {@code null} to copy the file unchanged.
     *
     * <p>Two files carry values that are either secret or specific to the origin installation:
     * <ul>
     *   <li>{@code plugins/<id>.yml} — every value the plugin <b>declares</b> as a secret, plus anything
     *       already stored encrypted, is blanked. Declared rather than guessed: matching key names like
     *       {@code *key} or {@code *secret} would miss whatever the next plugin calls its credential, and a
     *       sanitiser that misses one is worse than none, because it is trusted.</li>
     *   <li>{@code site.yml} — the hostnames and base URL, which otherwise point the recipient's install back
     *       at the origin's domain (and, if they ever go live, at traffic that is not theirs).</li>
     * </ul>
     *
     * <p>Keys are blanked rather than removed, so the shape of the file still shows the recipient what has to
     * be filled in — an absent key looks like a setting that does not exist.
     *
     * <p>Unknown keys are preserved: per-site plugin config may carry hand-edited entries the current schema
     * does not describe, and a transfer must not quietly discard an operator's data.
     */
    private byte[] sanitiseForTransfer(String rel, Path file) throws IOException {
        if (rel.equals("site.yml")) {
            return neutraliseSiteRecord(file);
        }
        if (rel.startsWith("plugins/") && rel.endsWith(".yml")) {
            return blankDeclaredSecrets(rel.substring("plugins/".length(), rel.length() - 4), file);
        }
        return null;
    }

    /**
     * Rewrites {@code site.yml} with placeholder hostnames and base URL.
     *
     * <p>Derived from the site id rather than a constant, so two sites transferred from the same installation
     * do not collide when both are imported side by side. {@code example.com} is reserved for exactly this
     * (RFC 2606), so a placeholder that is accidentally left in place resolves nowhere instead of at somebody
     * else's real domain.
     */
    private byte[] neutraliseSiteRecord(Path file) throws IOException {
        Map<String, Object> record = readYamlMap(file);
        if (record == null) {
            // Its hosts could not be replaced, and an archive without a readable record restores nowhere.
            throw new IOException("the site's site.yml cannot be read, so no transfer copy can be made of it");
        }
        Object id = record.get("id");
        String placeholder = (id == null ? "site" : id.toString().trim()) + ".example.com";
        if (record.containsKey("hosts")) {
            record.put("hosts", List.of(placeholder));
        }
        if (record.containsKey("baseUrl")) {
            record.put("baseUrl", "https://" + placeholder);
        }
        record.remove("consoleUrl"); // the new home gives the console an address of its own, or none
        return writeYaml(record);
    }

    /**
     * Blanks every value in a per-site plugin config that the plugin declares as a secret, plus any value
     * already stored encrypted.
     *
     * <p>The encrypted check is the safety net for the case the declaration cannot cover: the plugin is not
     * installed on this instance (so its schema is unavailable), or it was renamed. An {@code ENC(...)} value
     * is self-identifying, and it is exactly the shape a credential takes here — so even with no schema at
     * all, a stored secret does not leave.
     */
    private byte[] blankDeclaredSecrets(String pluginId, Path file) throws IOException {
        Map<String, Object> config = readYamlMap(file);
        if (config == null) {
            return new byte[0]; // holds no settings, or became unreadable since it was looked at: never copied as it is
        }
        List<String> blanked = new java.util.ArrayList<>();
        blankSecretsIn(config, "", declaredSecretKeys(pluginId), blanked);
        if (blanked.isEmpty()) {
            return null;
        }
        log.info("transfer export: blanked {} secret value(s) in {}: {}", blanked.size(), file.getFileName(),
                blanked);
        return writeYaml(config);
    }

    /**
     * Blanks every secret value in {@code node}, <b>at any depth</b>, recording each path blanked.
     *
     * <h2>Why this recurses, and why it did not at first</h2>
     * The first version walked only the top level, on the assumption that a per-site plugin config is a flat
     * map of dotted keys. That is the shape the <em>generic settings form</em> writes — and it is not the
     * shape a plugin with its own store writes. The bundled protection plugin persists a nested record
     * ({@code captcha:} &rarr; {@code secretKey: ENC(...)}), declares no {@code siteSettings} schema at all,
     * and was therefore copied into transfer archives <b>verbatim</b>: neither the declared-key check nor the
     * {@code ENC(} check could see a value one level down.
     *
     * <p>That is the failure this whole feature exists to prevent, and it was invisible because the test
     * fixture was written by hand in the flat shape rather than taken from what the product actually stores.
     *
     * <h2>Four independent nets, because any one of them can miss</h2>
     * <ol>
     *   <li><b>Declared</b> — the plugin's {@code siteSettings} {@code type: secret} keys, matched against
     *       both the full dotted path and the leaf name, so a schema written either way is honoured.</li>
     *   <li><b>Encrypted</b> — any {@code ENC(...)} string. Self-identifying, so it works with no schema.</li>
     *   <li><b>Named</b> — a leaf whose name contains {@code secret}, {@code password}, {@code passwd},
     *       {@code token}, {@code credential}, {@code apikey} or {@code privatekey}. Deliberately NOT a bare
     *       {@code key}: {@code siteKey}, {@code publicKey} and {@code sortKey} are not secrets, and blanking
     *       a working setting is its own kind of harm. These words essentially never name a non-secret, and
     *       this net is what covers a plugin that stores a secret in PLAINTEXT and declares nothing — which
     *       neither of the nets above can see.</li>
     *   <li><b>Recursion into lists</b>, so a secret inside a sequence of maps is not missed either.</li>
     * </ol>
     *
     * <p>Every blank is logged with its path. A sanitiser is trusted the moment it exists, so what it did —
     * and by implication what it did not do — has to be visible to the operator who is about to hand the file
     * over.
     */
    @SuppressWarnings("unchecked")
    private static void blankSecretsIn(Map<String, Object> node, String prefix, Set<String> declared,
                                       List<String> blanked) {
        for (Map.Entry<String, Object> entry : node.entrySet()) {
            String leaf = entry.getKey();
            String path = prefix.isEmpty() ? leaf : prefix + "." + leaf;
            Object value = entry.getValue();

            if (value instanceof Map<?, ?> child) {
                blankSecretsIn((Map<String, Object>) child, path, declared, blanked);
                continue;
            }
            if (value instanceof List<?> items) {
                for (Object item : items) {
                    if (item instanceof Map<?, ?> childItem) {
                        blankSecretsIn((Map<String, Object>) childItem, path, declared, blanked);
                    }
                }
                continue;
            }
            if (isSecret(path, leaf, value, declared)) {
                entry.setValue("");
                blanked.add(path);
            }
        }
    }

    /** Whether one leaf value must not travel — see {@link #blankSecretsIn} for the four nets. */
    private static boolean isSecret(String path, String leaf, Object value, Set<String> declared) {
        if (declared.contains(path) || declared.contains(leaf)) {
            return true;
        }
        if (value instanceof String text && text.startsWith("ENC(")) {
            return true;
        }
        return looksSecret(leaf);
    }

    /**
     * Whether a key NAME is unambiguously a credential.
     *
     * <p>Separators and case are stripped so {@code secret-key}, {@code secretKey} and {@code SECRET_KEY} all
     * match. The word list is deliberately short and unambiguous; adding {@code key} would sweep up
     * {@code siteKey} (a reCAPTCHA site key is public by design — it is embedded in the page) and every
     * {@code sortKey}/{@code cacheKey} in existence.
     */
    private static boolean looksSecret(String leaf) {
        String name = leaf.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
        for (String word : SECRET_WORDS) {
            if (name.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** Key-name fragments that name a credential and essentially nothing else. */
    private static final List<String> SECRET_WORDS =
            List.of("secret", "password", "passwd", "token", "credential", "apikey", "privatekey");

    /** The {@code siteSettings} keys {@code pluginId} declares as {@link SettingType#SECRET}; empty if absent. */
    private Set<String> declaredSecretKeys(String pluginId) {
        if (runningPlugins == null) {
            return Set.of();
        }
        for (LoadedPlugin plugin : runningPlugins.installed()) {
            if (plugin.id().equals(pluginId)) {
                Set<String> keys = new java.util.LinkedHashSet<>();
                for (PluginSettingDef def : plugin.descriptor().siteSettings()) {
                    if (SettingType.SECRET.name().equalsIgnoreCase(def.type())) {
                        keys.add(def.key());
                    }
                }
                return keys;
            }
        }
        return Set.of();
    }

    /** Reads a flat YAML mapping, or {@code null} when it is unreadable or not a mapping (copy it through). */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readYamlMap(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            Object parsed = Yaml.read(in, Map.class);
            return parsed instanceof Map ? new java.util.LinkedHashMap<>((Map<String, Object>) parsed) : null;
        } catch (IOException | RuntimeException unreadable) {
            log.warn("could not read {} for a transfer copy", file);
            return null;
        }
    }

    private static byte[] writeYaml(Map<String, Object> value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Yaml.write(bytes, value);
        return bytes.toByteArray();
    }
}
