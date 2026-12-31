package mx.quest.runway.ops.backups;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.backup.BackupService;
import mx.quest.runway.backup.RestoreOptions;
import mx.quest.runway.backup.RestoreReport;
import mx.quest.runway.backup.SiteMismatchException;
import mx.quest.runway.backup.UnsupportedBackupFormatException;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.platform.ScriptHostOperations;
import mx.quest.runway.ops.sites.LinkOrigin;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.site.SiteHosts;
import mx.quest.runway.site.SiteScriptHosts;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.PathSafety;
import org.springframework.stereotype.Service;

/**
 * Backups and restores: stored backups, live archives, restore and creating a
 * site from a backup, for a platform caller acting on any site and for a site's own caller. Each call checks its
 * caller, then acts, then writes its log line: the platform activity log for a platform caller, the site's audit log
 * for the site's own.
 *
 * <p><b>Who may.</b>
 * <table>
 *   <caption>Permissions</caption>
 *   <tr><th>Call</th><th>Platform caller</th><th>Site caller</th></tr>
 *   <tr><td>list stored</td><td>{@code VIEW_TENANCIES}, {@code MANAGE_TENANCIES}, {@code RESTORE_SITES} or
 *       {@code DOWNLOAD_FULL_BACKUPS}</td><td>{@code MANAGE_BACKUPS}</td></tr>
 *   <tr><td>store a new backup</td><td>{@code MANAGE_TENANCIES}, {@code RESTORE_SITES} or
 *       {@code DOWNLOAD_FULL_BACKUPS}</td><td>{@code MANAGE_BACKUPS}</td></tr>
 *   <tr><td>delete stored</td><td>{@code MANAGE_TENANCIES}</td><td>{@code MANAGE_BACKUPS}</td></tr>
 *   <tr><td>download stored (always full)</td><td>{@code DOWNLOAD_FULL_BACKUPS}</td>
 *       <td>{@code DOWNLOAD_FULL_BACKUP}</td></tr>
 *   <tr><td>live archive, transfer</td><td>{@code MANAGE_TENANCIES} or {@code DOWNLOAD_FULL_BACKUPS}</td>
 *       <td>{@code MANAGE_BACKUPS}</td></tr>
 *   <tr><td>live archive, full</td><td>{@code DOWNLOAD_FULL_BACKUPS}</td><td>{@code DOWNLOAD_FULL_BACKUP}</td></tr>
 *   <tr><td>restore</td><td>{@code RESTORE_SITES}; also {@code MANAGE_TENANCIES} when it takes a base URL, first
 *       host or console address from the archive that moves the site's links ({@link LinkOrigin})</td><td>{@code RESTORE_SITE}</td></tr>
 *   <tr><td>create a site from a backup</td><td>{@code CREATE_SITES}; the archive's base URL comes along only with
 *       {@code MANAGE_TENANCIES}</td><td>—</td></tr>
 * </table>
 * A full archive carries password hashes and encrypted secrets, so it has keys of its own. Restoring replaces the
 * site's accounts unless told to keep them, so the restore keys are account control too.
 *
 * <p><b>Refusals.</b> {@code site.not-found}, {@code backup.not-found}, {@code backup.site-mismatch} (409, the
 * archive names another site), {@code backup.newer-format} (422), {@code backup.invalid} (422, not a Runway backup or
 * over the per-entry cap), {@code backup.invalid-option} (400).
 */
@Service
public class BackupOperations {

    private final OperationGuard guard;
    private final BackupService backups;
    private final SiteStore sites;
    private final AppActivityLog activity;
    private final SiteLogService siteLog;
    private final PlatformSettingsStore platform;
    private final SiteScriptHosts scriptRules;

    public BackupOperations(OperationGuard guard, BackupService backups, SiteStore sites, AppActivityLog activity,
                            SiteLogService siteLog, PlatformSettingsStore platform, SiteScriptHosts scriptRules) {
        this.scriptRules = scriptRules;
        this.platform = platform;
        this.guard = guard;
        this.backups = backups;
        this.sites = sites;
        this.activity = activity;
        this.siteLog = siteLog;
    }

    /** What a live archive is for. */
    public enum Purpose {
        /** Everything, password hashes and encrypted secrets included: the site comes back exactly as it was. */
        FULL,
        /** Content and presentation, without accounts, secrets or hostnames: for handing a site to someone else. */
        TRANSFER
    }

    // ---- stored backups ------------------------------------------------------------------------------------

    /** The site's stored backups, newest first. */
    public List<BackupService.StoredBackup> list(Caller caller, String siteId) {
        String site = requireSite(caller, siteId);
        requireAny(caller, new Permission[] {Permissions.VIEW_TENANCIES, Permissions.MANAGE_TENANCIES,
                Permissions.RESTORE_SITES, Permissions.DOWNLOAD_FULL_BACKUPS}, Permissions.MANAGE_BACKUPS);
        return backups.list(site);
    }

    /** Refuses unless the caller may store a new backup of the site; for the API to check before queueing the job. */
    public void checkCreate(Caller caller, String siteId) {
        requireSite(caller, siteId);
        requireAny(caller, new Permission[] {Permissions.MANAGE_TENANCIES, Permissions.RESTORE_SITES,
                Permissions.DOWNLOAD_FULL_BACKUPS}, Permissions.MANAGE_BACKUPS);
    }

    /**
     * Takes a full backup of the site and stores it on the server. Older stored backups are pruned by the retention
     * setting.
     *
     * @return the stored backup
     */
    public BackupService.StoredBackup create(Caller caller, String siteId) {
        checkCreate(caller, siteId);
        String name;
        try {
            name = backups.create(siteId);
        } catch (IOException e) {
            throw new UncheckedIOException("could not store a backup of " + siteId, e);
        }
        log(caller, siteId, "backup.saved", siteId + "/" + name, name);
        return backups.list(siteId).stream().filter(b -> b.name().equals(name)).findFirst()
                .orElse(new BackupService.StoredBackup(name, 0, null));
    }

    /** Deletes a stored backup. */
    public BackupService.StoredBackup delete(Caller caller, String siteId, String name, Mode mode) {
        String site = requireSite(caller, siteId);
        requireAny(caller, new Permission[] {Permissions.MANAGE_TENANCIES}, Permissions.MANAGE_BACKUPS);
        BackupService.StoredBackup stored = stored(site, name);
        if (mode.applies() && backups.delete(site, stored.name())) {
            log(caller, site, "backup.deleted", site + "/" + stored.name(), stored.name());
        }
        return stored;
    }

    /**
     * A stored backup's file, for download. Stored backups are always full archives. Written to the log as
     * {@code backup.downloaded}.
     */
    public Path download(Caller caller, String siteId, String name) {
        String site = requireSite(caller, siteId);
        requireAny(caller, new Permission[] {Permissions.DOWNLOAD_FULL_BACKUPS}, Permissions.DOWNLOAD_FULL_BACKUP);
        BackupService.StoredBackup stored = stored(site, name);
        Path file = backups.file(site, stored.name()).orElseThrow(() -> notFound(stored.name()));
        log(caller, site, "backup.downloaded", site + " full " + stored.name(), "full " + stored.name());
        return file;
    }

    // ---- live archives -------------------------------------------------------------------------------------

    /** Refuses unless the caller may take a live archive of this purpose; call before the response is committed. */
    public void checkArchive(Caller caller, String siteId, Purpose purpose) {
        requireSite(caller, siteId);
        if (purpose == Purpose.FULL) {
            requireAny(caller, new Permission[] {Permissions.DOWNLOAD_FULL_BACKUPS}, Permissions.DOWNLOAD_FULL_BACKUP);
        } else {
            requireAny(caller, new Permission[] {Permissions.MANAGE_TENANCIES, Permissions.DOWNLOAD_FULL_BACKUPS},
                    Permissions.MANAGE_BACKUPS);
        }
    }

    /** Writes a live archive of the site to {@code out} (which the caller closes) and logs the download. */
    public void archive(Caller caller, String siteId, Purpose purpose, OutputStream out) throws IOException {
        checkArchive(caller, siteId, purpose);
        backups.backup(siteId, out, purpose == Purpose.FULL ? BackupService.BackupPurpose.RESTORE
                : BackupService.BackupPurpose.TRANSFER);
        String what = purpose.name().toLowerCase(java.util.Locale.ROOT);
        log(caller, siteId, "backup.downloaded", siteId + " " + what, what);
    }

    // ---- restore -------------------------------------------------------------------------------------------

    /**
     * Where a restore reads from: one of the site's stored backups, or an uploaded file.
     *
     * @param storedName a stored backup's name, or {@code null}
     * @param upload     a completed upload's file, or {@code null}
     */
    public record Source(String storedName, Path upload) {
        public Source {
            if ((storedName == null) == (upload == null)) {
                throw new OperationException(Kind.INVALID, "backup.invalid-option", "Name exactly one source: a "
                        + "stored backup's name, or an upload's id.", "backup", Map.of());
            }
        }
    }

    /**
     * The checks a restore makes before acting: realm and site, the restore key, the source's existence and the
     * options. The API calls it before queueing the job, so a refusal is an answer, not a failed job.
     *
     * @param users   {@code replace}, {@code keep} or {@code disable}; required
     * @param routing {@code keep} or {@code archive}; required of a platform caller, ignored for a site caller (a
     *                site's restore always keeps routing, suspension and maintenance)
     */
    public RestoreOptions checkRestore(Caller caller, String siteId, Source source, String users, String routing) {
        return checkRestore(caller, siteId, source, users, routing, null);
    }

    /**
     * {@link #checkRestore(Caller, String, Source, String, String)} with the search-engines choice.
     *
     * @param searchEngines {@code from-backup} (the default when {@code null} or blank: the archive's setting) or
     *                      {@code keep} (the site's own setting stays)
     */
    public RestoreOptions checkRestore(Caller caller, String siteId, Source source, String users, String routing,
                                       String searchEngines) {
        return checkRestore(caller, siteId, source, users, routing, searchEngines, null);
    }

    /**
     * {@link #checkRestore(Caller, String, Source, String, String, String)} for a backup of another site.
     *
     * @param fromSite the id of the site the backup is of, when the caller means to bring another site's content in;
     *                 {@code null} or blank otherwise. Platform callers only. The site then keeps its name, routing,
     *                 suspension, maintenance and search-engines setting, so {@code routing} and {@code searchEngines}
     *                 may be left out and are refused when they ask for the backup's.
     */
    public RestoreOptions checkRestore(Caller caller, String siteId, Source source, String users, String routing,
                                       String searchEngines, String fromSite) {
        if (fromSite != null && !fromSite.isBlank()) {
            return checkRestoreFromOther(caller, siteId, source, users, routing, searchEngines, fromSite.strip());
        }
        RestoreOptions.SearchEnginesChoice engines = searchEnginesChoice(searchEngines);
        return checkRestoreOptions(caller, siteId, source, users, routing).withSearchEngines(engines);
    }

    private RestoreOptions checkRestoreFromOther(Caller caller, String siteId, Source source, String users,
                                                 String routing, String searchEngines, String fromSite) {
        // Every check of an ordinary restore first; its routing is the site's own, so nothing about it can be refused.
        RestoreOptions own = checkRestoreOptions(caller, siteId, source, users,
                routing == null || routing.isBlank() ? "keep" : routing);
        if (caller.realm() == Realm.TENANT) {
            throw new OperationException(Kind.INVALID, "backup.invalid-option", "'fromSite' is for a platform token: a "
                    + "site restores only its own backups.", "fromSite", Map.of());
        }
        if (!PathSafety.isSafeId(fromSite) || fromSite.equals(siteId)) {
            throw new OperationException(Kind.INVALID, "backup.invalid-option", "'fromSite' is the id of the other site "
                    + "the backup is of. Leave it out to restore a backup of '" + siteId + "' itself.", "fromSite",
                    Map.of());
        }
        if (own.routing() != RestoreOptions.Routing.KEEP) {
            throw keptWithFromSite("routing");
        }
        if (searchEngines != null && !searchEngines.isBlank()
                && searchEnginesChoice(searchEngines) != RestoreOptions.SearchEnginesChoice.KEEP) {
            throw keptWithFromSite("searchEngines");
        }
        return RestoreOptions.fromOtherSite(own.users(), fromSite);
    }

    private static OperationException keptWithFromSite(String field) {
        return new OperationException(Kind.INVALID, "backup.invalid-option", "With 'fromSite' the site keeps its own "
                + "hosts and search-engines setting: leave '" + field + "' out or send 'keep'.", field, Map.of());
    }

    private RestoreOptions checkRestoreOptions(Caller caller, String siteId, Source source, String users,
                                               String routing) {
        String site = requireSite(caller, siteId);
        requireAny(caller, new Permission[] {Permissions.RESTORE_SITES}, Permissions.RESTORE_SITE);
        if (source.storedName() != null) {
            stored(site, source.storedName());
        }
        RestoreOptions.Users accounts = choice(RestoreOptions.Users.class, users, "users",
                "replace, keep or disable");
        if (accounts == RestoreOptions.Users.NONE) {
            throw invalidOption("users", "replace, keep or disable");
        }
        if (caller.realm() == Realm.TENANT) {
            return RestoreOptions.site(accounts);
        }
        // The archive's hosts and base URL are its uploader's to write, so taking them is held to the same rule as
        // setting them: who may move the site's links, and what a site with script hosts must keep. The restore already
        // keeps the site's own value where it can, so the second refuses only when there is none to keep.
        return RestoreOptions.platform(accounts, choice(RestoreOptions.Routing.class, routing, "routing",
                "keep or archive")).withRoutingCheck((before, after) -> {
                    LinkOrigin.require(guard, caller, before, after,
                            platform.get().defaultSite().filter(site::equals).isPresent());
                    if (scriptRules.assignedTo(site)) {
                        ScriptHostOperations.requirePublicHost(after);
                        ScriptHostOperations.requireRoom(scriptRules, after);
                    }
                });
    }

    /**
     * Restores the site, or in a dry run reports what the restore would do without changing
     * anything. Written to the log as {@code site.restored} with the choices.
     */
    public RestoreReport restore(Caller caller, String siteId, Source source, String users, String routing,
                                 Mode mode) {
        return restore(caller, siteId, source, users, routing, null, mode);
    }

    /**
     * {@link #restore(Caller, String, Source, String, String, Mode)} with the search-engines choice:
     * {@code from-backup} (the default) or {@code keep}.
     */
    public RestoreReport restore(Caller caller, String siteId, Source source, String users, String routing,
                                 String searchEngines, Mode mode) {
        return restore(caller, siteId, source, users, routing, searchEngines, null, mode);
    }

    /** The restore with {@code fromSite}, as {@link #checkRestore(Caller, String, Source, String, String, String, String)}. */
    public RestoreReport restore(Caller caller, String siteId, Source source, String users, String routing,
                                 String searchEngines, String fromSite, Mode mode) {
        RestoreOptions options = checkRestore(caller, siteId, source, users, routing, searchEngines, fromSite);
        try {
            RestoreReport report;
            if (source.storedName() != null) {
                report = mode.applies() ? backups.restoreStored(siteId, source.storedName(), options)
                        : backups.inspectStored(siteId, source.storedName(), options);
            } else {
                try (InputStream in = Files.newInputStream(source.upload())) {
                    report = mode.applies() ? backups.restore(siteId, in, options)
                            : backups.inspect(siteId, in, options);
                }
            }
            if (mode.applies()) {
                String from = source.storedName() != null ? source.storedName() : "(upload)";
                String choices = describe(options);
                // The console's shapes: "<site>/<backup> …" or "<site> (upload) …" on the platform, "<backup> …" or
                // "(upload) …" on the site.
                String platformDetail = source.storedName() != null ? siteId + "/" + from : siteId + " " + from;
                log(caller, siteId, "site.restored", platformDetail + " " + choices, from + " " + choices);
            }
            return report;
        } catch (IOException e) {
            throw refusal(e);
        } catch (IllegalArgumentException unsafe) {   // a zip entry whose path escapes the site folder
            throw invalidBackup();
        }
    }

    // ---- create from a backup ------------------------------------------------------------------------------

    /**
     * The checks a create-from-backup makes before acting: a platform caller with {@code CREATE_SITES}, a free and
     * valid id, valid unclaimed hosts and the accounts option ({@code replace}, {@code disable} or {@code none}).
     */
    public RestoreOptions.Users checkCreateFromBackup(Caller caller, String newId, List<String> hosts, String users) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CREATE_SITES);
        String id = newId == null ? "" : newId.trim();
        if (!PathSafety.isSafeId(id)) {
            throw new OperationException(Kind.INVALID, "site.invalid-id", "A site id is 1 to 64 lowercase letters, "
                    + "digits and '-', starting with a letter or digit.", "siteId", Map.of());
        }
        if (sites.exists(id)) {
            throw new OperationException(Kind.CONFLICT, "site.exists", "A site '" + id + "' already exists.",
                    "siteId", Map.of());
        }
        List<String> normalized;
        try {
            normalized = SiteHosts.normalize(hosts == null ? List.of() : hosts);
        } catch (IllegalArgumentException invalid) {
            throw new OperationException(Kind.INVALID, "site.invalid-host", invalid.getMessage(), "hosts", Map.of());
        }
        List<String> taken = SiteHosts.claimedElsewhere(sites, id, normalized);
        if (!taken.isEmpty()) {
            throw new OperationException(Kind.CONFLICT, "site.host-taken", "Another site already answers on "
                    + String.join(", ", taken) + ".", "hosts", Map.of("hosts", taken));
        }
        RestoreOptions.Users accounts = choice(RestoreOptions.Users.class, users, "users", "replace, disable or none");
        if (accounts == RestoreOptions.Users.KEEP) {
            throw invalidOption("users", "replace, disable or none");
        }
        if (caller instanceof Caller.Token && accounts != RestoreOptions.Users.NONE) {
            // The archive's accounts come with the password hashes it carries, which whoever made the archive chose:
            // a working sign-in to the new site that outlives the token, like a created superadmin.
            guard.requireAny(caller, Permissions.SET_CREDENTIALS);
        }
        return accounts;
    }

    /**
     * Creates a new site from an uploaded backup under {@code newId}, or in a dry run reports what it would create.
     * Written to the activity log as {@code site.created-from-backup}.
     */
    public RestoreReport createFromBackup(Caller caller, String newId, String name, List<String> hosts, Path upload,
                                          String users, String searchEngines, Mode mode) {
        RestoreOptions.Users accounts = checkCreateFromBackup(caller, newId, hosts, users);
        RestoreOptions.SearchEnginesChoice engines = newSiteSearchEnginesChoice(searchEngines);
        String id = newId.trim();
        try (InputStream in = Files.newInputStream(upload)) {
            if (!mode.applies()) {
                return backups.inspectCreate(id, hosts == null ? List.of() : hosts, in, accounts, engines,
                        guard.may(caller, Permissions.MANAGE_TENANCIES));
            }
            RestoreReport report = backups.createFromBackup(id, name, hosts == null ? List.of() : hosts, in,
                    accounts, engines, guard.may(caller, Permissions.MANAGE_TENANCIES));
            activity.record(caller.auditActor(), "site.created-from-backup",
                    caller.withAuditDetail(id + " users=" + lower(accounts) + " searchEngines="
                            + report.searchEngines().result()));
            return report;
        } catch (IllegalStateException exists) {
            throw new OperationException(Kind.CONFLICT, "site.exists", "A site '" + id + "' already exists.",
                    "siteId", Map.of());
        } catch (IllegalArgumentException refused) {
            // Either a host claimed by another site while the archive was read, or an entry escaping the site folder.
            List<String> taken = SiteHosts.claimedElsewhere(sites, id, SiteHosts.normalize(hosts == null ? List.of()
                    : hosts));
            if (!taken.isEmpty()) {
                throw new OperationException(Kind.CONFLICT, "site.host-taken", "Another site already answers on "
                        + String.join(", ", taken) + ".", "hosts", Map.of("hosts", taken));
            }
            throw invalidBackup();
        } catch (IOException e) {
            throw refusal(e);
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    /** The site a call acts on: it must exist, and a site caller may act only on its own. */
    private String requireSite(Caller caller, String siteId) {
        if (caller.realm() == Realm.TENANT) {
            guard.requireSite(caller, siteId);
        } else {
            guard.requirePlatform(caller);
        }
        if (siteId == null || !PathSafety.isSafeId(siteId) || !sites.exists(siteId)) {
            throw new OperationException(Kind.NOT_FOUND, "site.not-found", "There is no site '" + siteId + "'.");
        }
        return siteId;
    }

    private void requireAny(Caller caller, Permission[] platform, Permission site) {
        if (caller.realm() == Realm.TENANT) {
            guard.requireAny(caller, site);
        } else {
            guard.requireAny(caller, platform);
        }
    }

    private BackupService.StoredBackup stored(String siteId, String name) {
        return backups.list(siteId).stream().filter(b -> b.name().equals(name)).findFirst()
                .orElseThrow(() -> notFound(name));
    }

    private static OperationException notFound(String name) {
        return new OperationException(Kind.NOT_FOUND, "backup.not-found", "There is no stored backup '" + name
                + "' of this site. List the backups to see their names.");
    }

    /** A failed restore as a refusal with a stable code; an unexpected I/O failure stays a server fault. */
    private static RuntimeException refusal(IOException e) {
        if (e instanceof SiteMismatchException mismatch) {
            return new OperationException(Kind.CONFLICT, "backup.site-mismatch", "This backup is of site '"
                    + mismatch.archiveSiteId() + "', not '" + mismatch.targetSiteId() + "'. Nothing was changed. To "
                    + "bring another site's backup in, create a new site from it, or, with a platform token, name that "
                    + "site in 'fromSite' (left out for a backup of the site itself).", null,
                    Map.of("archiveSiteId", mismatch.archiveSiteId()));
        }
        if (e instanceof UnsupportedBackupFormatException newer) {
            return new OperationException(Kind.UNPROCESSABLE, "backup.newer-format", "This backup was made by a "
                    + "newer version of Runway than this server runs. Upgrade this server, then restore it.");
        }
        if (e instanceof NoSuchFileException) {
            return new OperationException(Kind.NOT_FOUND, "backup.not-found", "The backup is no longer there.");
        }
        String message = e.getMessage() == null ? "" : e.getMessage();
        if (e instanceof java.util.zip.ZipException || message.startsWith("not a valid Runway site backup")
                || message.contains("exceeds the per-entry limit") || message.contains("users.yml")) {
            return invalidBackup();
        }
        return new UncheckedIOException(e);
    }

    private static OperationException invalidBackup() {
        return new OperationException(Kind.UNPROCESSABLE, "backup.invalid", "The file is not a valid Runway site "
                + "backup, or one of its entries is larger than the server accepts.");
    }

    private static <E extends Enum<E>> E choice(Class<E> type, String value, String field, String allowed) {
        if (value == null || value.isBlank()) {
            throw new OperationException(Kind.INVALID, "backup.invalid-option", "'" + field + "' is required: "
                    + allowed + ".", field, Map.of());
        }
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw invalidOption(field, allowed);
        }
    }

    /**
     * The choices as the {@code site.restored} line records them, for the console and the API alike:
     * {@code users=… routing=… searchEngines=…}.
     */
    public static String describe(RestoreOptions options) {
        return "users=" + lower(options.users()) + " routing=" + lower(options.routing()) + " searchEngines="
                + options.searchEngines().key()
                + (options.fromSite() == null ? "" : " fromSite=" + options.fromSite());
    }

    /** A restore's search-engines choice: blank is {@code from-backup}, anything but it or {@code keep} is refused. */
    public static RestoreOptions.SearchEnginesChoice searchEnginesChoice(String value) {
        return searchEnginesChoice(value, RestoreOptions.SearchEnginesChoice.KEEP);
    }

    /**
     * A new site's search-engines choice (create from a backup): blank is {@code from-backup}, anything but it or
     * {@code hidden} is refused ({@code keep} has nothing to keep for a site that does not exist yet).
     */
    public static RestoreOptions.SearchEnginesChoice newSiteSearchEnginesChoice(String value) {
        return searchEnginesChoice(value, RestoreOptions.SearchEnginesChoice.HIDDEN);
    }

    private static RestoreOptions.SearchEnginesChoice searchEnginesChoice(String value,
                                                                          RestoreOptions.SearchEnginesChoice other) {
        if (value == null || value.isBlank()) {
            return RestoreOptions.SearchEnginesChoice.FROM_BACKUP;
        }
        String allowed = "from-backup or " + other.key();
        RestoreOptions.SearchEnginesChoice choice = RestoreOptions.SearchEnginesChoice.parse(value)
                .orElseThrow(() -> invalidOption("searchEngines", allowed));
        if (choice != RestoreOptions.SearchEnginesChoice.FROM_BACKUP && choice != other) {
            throw invalidOption("searchEngines", allowed);
        }
        return choice;
    }

    private static OperationException invalidOption(String field, String allowed) {
        return new OperationException(Kind.INVALID, "backup.invalid-option", "'" + field + "' is one of: " + allowed
                + ".", field, Map.of());
    }

    private static String lower(Enum<?> value) {
        return value.name().toLowerCase(java.util.Locale.ROOT);
    }

    /** Writes the line to the platform activity log for a platform caller, the site's audit log for its own. */
    private void log(Caller caller, String siteId, String action, String platformDetail, String siteDetail) {
        if (caller.realm() == Realm.TENANT) {
            siteLog.auditNow(siteId, caller.auditActor(), action, caller.withAuditDetail(siteDetail));
        } else {
            activity.record(caller.auditActor(), action, caller.withAuditDetail(platformDetail));
        }
    }
}
