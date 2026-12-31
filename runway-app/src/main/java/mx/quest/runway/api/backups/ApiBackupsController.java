package mx.quest.runway.api.backups;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.api.job.ApiJob;
import mx.quest.runway.api.job.ApiJobScheduler;
import mx.quest.runway.api.job.JobView;
import mx.quest.runway.api.upload.UploadService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.backup.BackupService;
import mx.quest.runway.backup.RestoreReport;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.backups.BackupOperations;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.web.RequestPaths;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * Backups in the admin API: an adapter over {@link BackupOperations} for both
 * realms. Storing a backup, restoring and creating a site from a backup run as jobs on the site's lane; their dry runs
 * answer at once. The permissions are on {@link BackupOperations}.
 */
@RestController
@Tag(name = "Backups", description = "Stored backups, live archives, restore and creating a site from a backup. "
        + "Restores and creates take `users` (and on the platform `routing`) explicitly, offer a dry run, and refuse "
        + "an archive of another site.")
public class ApiBackupsController {

    private static final String SITE_ID = "The site's id.";
    private static final String NAME = "The stored backup's name, as the list gives it.";
    private static final String DRY_RUN = "`true` to check everything and change nothing; the answer is the report "
            + "the operation would give, at once, instead of a job.";
    private static final String KEY = "Optional. A client-chosen key of 8 to 128 letters, digits, `.`, `_`, `:` or "
            + "`-`; a retry with the same key and request answers with the same job instead of starting another.";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final BackupOperations operations;
    private final OperationGuard guard;
    private final ApiJobScheduler jobs;
    private final UploadService uploads;
    private final IdempotencyService idempotency;
    /** SHA-256 of stored backups, by path, size and modification time: computed once per file version. */
    private final Map<String, String> digests = new ConcurrentHashMap<>();

    public ApiBackupsController(BackupOperations operations, OperationGuard guard, ApiJobScheduler jobs,
                                UploadService uploads, IdempotencyService idempotency) {
        this.operations = operations;
        this.guard = guard;
        this.jobs = jobs;
        this.uploads = uploads;
        this.idempotency = idempotency;
    }

    // ---- stored backups ------------------------------------------------------------------------------------

    @GetMapping({ApiPaths.APP + "/sites/{siteId}/backups", ApiPaths.SITES + "/{siteId}/backups"})
    @Operation(summary = "List stored backups", description = "Lists the site's backups stored on the server, newest "
            + "first. Platform: `VIEW_TENANCIES`, `MANAGE_TENANCIES`, `RESTORE_SITES` or `DOWNLOAD_FULL_BACKUPS`. "
            + "Site: `MANAGE_BACKUPS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of stored backups.")
    public ApiPage<BackupService.StoredBackup> list(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(caller(authentication), siteId), BackupService.StoredBackup::name, limit,
                cursor);
    }

    @PostMapping({ApiPaths.APP + "/sites/{siteId}/backups", ApiPaths.SITES + "/{siteId}/backups"})
    @Operation(summary = "Store a new backup", description = "Takes a full backup of the site and stores it on the "
            + "server, as a job; the job's report names the backup. Older stored backups are pruned by the retention "
            + "setting. Platform: `MANAGE_TENANCIES`, `RESTORE_SITES` or `DOWNLOAD_FULL_BACKUPS`. Site: "
            + "`MANAGE_BACKUPS`. Written to the log as `backup.saved`.")
    @ApiResponse(responseCode = "202", description = "Queued; poll the job.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = JobView.class)))
    public ResponseEntity<?> create(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        operations.checkCreate(caller, siteId);
        String permission = held(caller, caller.realm() == Realm.TENANT ? new Permission[] {Permissions.MANAGE_BACKUPS}
                : new Permission[] {Permissions.MANAGE_TENANCIES, Permissions.RESTORE_SITES,
                Permissions.DOWNLOAD_FULL_BACKUPS});
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request), key,
                Map.of("siteId", siteId), () -> accepted(jobs.submit("backup.create", realm(caller), siteId,
                        caller.principal().tokenId(), permission, ApiJobScheduler.Lane.site(siteId),
                        id -> map(operations.create(caller, siteId)))));
    }

    @GetMapping({ApiPaths.APP + "/sites/{siteId}/backups/{name}", ApiPaths.SITES + "/{siteId}/backups/{name}"})
    @Operation(summary = "Download a stored backup", description = "Streams a stored backup, which is always a full "
            + "archive (password hashes and encrypted secrets included). Supports `Range` to resume; `ETag` is stable "
            + "for the file and `Repr-Digest` carries its SHA-256. Platform: `DOWNLOAD_FULL_BACKUPS`. Site: "
            + "`DOWNLOAD_FULL_BACKUP`. Written to the log as `backup.downloaded`.")
    @ApiResponse(responseCode = "200", description = "The archive.", content = @Content(
            mediaType = "application/zip"))
    @ApiResponse(responseCode = "206", description = "The requested range of the archive.")
    @ApiResponse(responseCode = "404", description = "`backup.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Resource> download(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                             @Parameter(description = NAME) @PathVariable String name,
                                             Authentication authentication) throws IOException {
        Path file = operations.download(caller(authentication), siteId, name);
        long size = Files.size(file);
        long modified = Files.getLastModifiedTime(file).toMillis();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentDisposition(ContentDisposition.attachment().filename(file.getFileName().toString()).build());
        headers.setETag("\"" + Long.toHexString(size) + "-" + Long.toHexString(modified) + "\"");
        headers.set("Repr-Digest", "sha-256=:" + digest(file, size, modified) + ":");
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        return ResponseEntity.ok().headers(headers).contentType(MediaType.parseMediaType("application/zip"))
                .body(new FileSystemResource(file));
    }

    @DeleteMapping({ApiPaths.APP + "/sites/{siteId}/backups/{name}", ApiPaths.SITES + "/{siteId}/backups/{name}"})
    @Operation(summary = "Delete a stored backup", description = "**Irreversible.** Platform: `MANAGE_TENANCIES`. "
            + "Site: `MANAGE_BACKUPS`. Written to the log as `backup.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; the backup as it was.")
    public BackupService.StoredBackup delete(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                             @Parameter(description = NAME) @PathVariable String name,
                                             @Parameter(description = "`true` to check without deleting.")
                                             @RequestParam(required = false) Boolean dryRun,
                                             Authentication authentication) {
        return operations.delete(caller(authentication), siteId, name, Mode.of(dryRun));
    }

    // ---- live archives -------------------------------------------------------------------------------------

    @GetMapping({ApiPaths.APP + "/sites/{siteId}/archive", ApiPaths.SITES + "/{siteId}/archive"})
    @Operation(summary = "Download a live archive", description = "Streams a new archive of the site as it is now. "
            + "`purpose=transfer` leaves out accounts, secrets and hostnames (for handing the site to someone else); "
            + "`purpose=full` is everything. No `Range`: each call builds a new archive. To fetch a full archive "
            + "resumably, store a backup and download that. Transfer: platform `MANAGE_TENANCIES` or "
            + "`DOWNLOAD_FULL_BACKUPS`, site `MANAGE_BACKUPS`. Full: platform `DOWNLOAD_FULL_BACKUPS`, site "
            + "`DOWNLOAD_FULL_BACKUP`. Written to the log as `backup.downloaded`.")
    @ApiResponse(responseCode = "200", description = "The archive.", content = @Content(
            mediaType = "application/zip"))
    public void archive(@Parameter(description = SITE_ID) @PathVariable String siteId,
                        @Parameter(description = "`full` or `transfer`.", required = true) @RequestParam String purpose,
                        Authentication authentication, jakarta.servlet.http.HttpServletResponse response)
            throws IOException {
        Caller.Token caller = caller(authentication);
        BackupOperations.Purpose chosen;
        try {
            chosen = BackupOperations.Purpose.valueOf(purpose.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-parameter", "purpose is `full` or "
                    + "`transfer`.", "purpose", Map.of());
        }
        operations.checkArchive(caller, siteId, chosen);   // refuse before the response is committed
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(siteId + "-"
                + chosen.name().toLowerCase(java.util.Locale.ROOT) + ".zip").build().toString());
        // Written on the request thread: the archive streams as it is built, under the API chain's authentication.
        operations.archive(caller, siteId, chosen, response.getOutputStream());
        response.flushBuffer();
    }

    // ---- restore -------------------------------------------------------------------------------------------

    /** A restore request. */
    @Schema(description = "A restore. Name exactly one source: `backup` or `uploadId`.")
    public record RestoreBody(
            @Schema(description = "A stored backup's name, from the list.") String backup,
            @Schema(description = "A completed upload of kind `backup`; deleted once the job ends.") String uploadId,
            @Schema(description = "Required. What becomes of the site's people, roles and permissions, and with them "
                    + "of how they sign in (their two-factor sign-in, their links to sign-in providers, and whether "
                    + "the site requires two-factor sign-in): `replace` (the archive's, as they were), `keep` (the "
                    + "site's own stay) or `disable` (the archive's, each account disabled until enabled). Of the "
                    + "archive's links to sign-in providers, a site token's restore takes only those the site has "
                    + "now too; a platform token's takes all.",
                    requiredMode = Schema.RequiredMode.REQUIRED) String users,
            @Schema(description = "Required of a platform token; ignored for a site token, whose restore always "
                    + "keeps the site's hosts, base URL, suspension and maintenance. `keep` (the site's hosts and base "
                    + "URL stay) or `archive` (the archive's, less hosts another site answers on now).")
            String routing,
            @Schema(description = "Whether the restored site is hidden from search engines: `from-backup` (the "
                    + "default: as the archive records it, visible for an archive taken before the setting existed) "
                    + "or `keep` (the site's setting before the restore stays, whatever the archive says; for a "
                    + "production archive restored onto a staging copy that must stay hidden).",
                    allowableValues = {"from-backup", "keep"}) String searchEngines,
            @Schema(description = "Platform tokens only. The id of the site the backup is of, when it is another "
                    + "site's and you mean to bring its content into this one (a development site into production). An "
                    + "archive of any site but that one is refused. This site keeps its id, name, hosts, base URL, "
                    + "console address, suspension, maintenance and search-engines setting, so leave `routing` and "
                    + "`searchEngines` out or send `keep`; all else comes from the archive. Absent: only this site's "
                    + "own backups are accepted.", example = "shop-dev") String fromSite) {
    }

    @PostMapping({ApiPaths.APP + "/sites/{siteId}/restore", ApiPaths.SITES + "/{siteId}/restore"})
    @Operation(summary = "Restore a site", description = "Replaces the site with an archive of it, as a job whose "
            + "report says what became of the accounts, the routing, the search-engines setting and each plugin's "
            + "data. **Replaces the whole "
            + "site; only a backup taken before brings the current state back.** An archive of another site is "
            + "refused with `409 backup.site-mismatch` and nothing changes, unless `fromSite` names that site. "
            + "With `dryRun=true` the archive is read "
            + "once, nothing is changed, and the report answers at once. The site always keeps its logs and its log "
            + "settings, and one with script hosts its console address; the report's `warnings` say where the archive's "
            + "differ, when the site is left with no accounts, and when its strict policy goes on or off. When the archive's "
            + "accounts are taken they also say what that changes in signing in: a second factor lost, back to an "
            + "earlier setup, stored with another server's key or unreadable; two-factor sign-in no longer required; "
            + "links to sign-in providers lost, left out, brought back or unreadable; an enabled account that nobody can "
            + "enter any more; a user left out for having a site superadmin's id, or that could not be checked for it. "
            + "Read them in a dry run before a `replace`. Platform: `RESTORE_SITES`, and "
            + "`MANAGE_TENANCIES` too when `routing` is `archive` and the archive's base URL or, without one, first "
            + "host moves where the site's links point (for the default site, when it changes any host). Site: "
            + "`RESTORE_SITE`. Written to the log as `site.restored` with the choices.")
    @ApiResponse(responseCode = "202", description = "Queued; poll the job. Its report is a restore report.",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = JobView.class)))
    @ApiResponse(responseCode = "200", description = "Dry run: the restore report, nothing changed.",
            content = @Content(schema = @Schema(implementation = RestoreReport.class)))
    @ApiResponse(responseCode = "400", description = "`backup.invalid-option`: `users` or `routing` missing or "
            + "unknown, `searchEngines` unknown, not exactly one source, or a `fromSite` that is this site, that a site "
            + "token sent, or that came with the archive's routing or search-engines setting.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`auth.forbidden`; `site.link-origin` (dry run; a job fails "
            + "with it).", content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`site.not-found`, `backup.not-found`, `upload.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`backup.site-mismatch`, `site.console-url-required` and "
            + "`site.platform-console-unreachable` (dry run; a job fails with them; the last two when a site with script "
            + "hosts has no address of its own to keep instead of the archive's); "
            + "`upload.not-complete`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`backup.invalid`, `backup.newer-format` (dry run).",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> restore(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                     @RequestBody RestoreBody body,
                                     @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                     @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                             required = false) String key,
                                     Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        if (!mode.applies()) {
            BackupOperations.Source source = restoreSource(caller, body);
            operations.checkRestore(caller, siteId, source, body.users(), body.routing(), body.searchEngines(),
                    body.fromSite());
            return ResponseEntity.ok(operations.restore(caller, siteId, source, body.users(), body.routing(),
                    body.searchEngines(), body.fromSite(), mode));
        }
        String permission = caller.realm() == Realm.TENANT ? Permissions.RESTORE_SITE.key()
                : Permissions.RESTORE_SITES.key();
        // The upload is looked up inside the idempotent step: the job deletes it when it ends, so a retry with the
        // same key must replay the first answer instead of finding the upload gone.
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request), key,
                body, () -> {
                    BackupOperations.Source source = IdempotencyService.notStored(() -> restoreSource(caller, body));
                    operations.checkRestore(caller, siteId, source, body.users(), body.routing(),
                            body.searchEngines(), body.fromSite());
                    return accepted(jobs.submit("site.restore", realm(caller), siteId, caller.principal().tokenId(),
                        permission, ApiJobScheduler.Lane.site(siteId), id -> {
                            try {
                                return map(operations.restore(caller, siteId, source, body.users(), body.routing(),
                                        body.searchEngines(), body.fromSite(), Mode.APPLY));
                            } finally {
                                if (body.uploadId() != null && !body.uploadId().isBlank()) {
                                    uploads.delete(body.uploadId());
                                }
                            }
                        }));
                });
    }

    /** The restore's source: a stored backup by name, or this token's completed upload of kind {@code backup}. */
    private BackupOperations.Source restoreSource(Caller.Token caller, RestoreBody body) {
        Path upload = body.uploadId() == null || body.uploadId().isBlank() ? null
                : uploads.consume(caller.principal().tokenId(), realm(caller), caller.siteId(), body.uploadId(),
                "backup");
        return new BackupOperations.Source(body.backup() == null || body.backup().isBlank() ? null : body.backup(),
                upload);
    }

    // ---- create from a backup ------------------------------------------------------------------------------

    /** A create-from-backup request. */
    @Schema(name = "SiteFromBackupBody", description = "A new site from an uploaded backup.")
    public record CreateBody(
            @Schema(description = "The new site's id: lowercase letters, digits and '-'.") String siteId,
            @Schema(description = "Its display name; the archive's when absent.") String name,
            @ArraySchema(schema = @Schema(description = "A host it answers on; a host belongs to one site only."))
            List<String> hosts,
            @Schema(description = "A completed upload of kind `backup`; deleted once the job ends.") String uploadId,
            @Schema(description = "Required. `replace` (the archive's accounts, as they were, with their two-factor "
                    + "sign-in and their links to sign-in providers), `disable` (the same, each account disabled "
                    + "until enabled) or `none` (no accounts; its superadmins still reach it).",
                    requiredMode = Schema.RequiredMode.REQUIRED) String users,
            @Schema(description = "`from-backup` (the default: the new site is visible or hidden as the archive "
                    + "records it) or `hidden` (the new site starts hidden from search engines whatever the archive "
                    + "says, for a staging copy of a public site).", allowableValues = {"from-backup", "hidden"})
            String searchEngines) {
    }

    @PostMapping(ApiPaths.APP + "/sites/from-backup")
    @Operation(summary = "Create a site from a backup", description = "Creates a new, independent site from an "
            + "uploaded archive of any site (a copy or a migration), as a job on the new site's lane. The archive's "
            + "routing is not used: the site answers on `hosts`, and takes the archive's base URL only when the token also "
            + "holds `MANAGE_TENANCIES` (the report's `warnings` say so when it was left out). They also say when an enabled account has no way "
            + "in: a new site uses no sign-in provider until the platform sets one up for it, and an account that a "
            + "provider's rule made has no password. With `dryRun=true` nothing is created and the report "
            + "answers at once. Needs `CREATE_SITES`, and `SET_CREDENTIALS` unless `users` is `none` (the archive's "
            + "accounts arrive with its password hashes). Written to the activity log as `site.created-from-backup`.")
    @ApiResponse(responseCode = "202", description = "Queued; poll the job. Its report is a restore report.",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = JobView.class)))
    @ApiResponse(responseCode = "200", description = "Dry run: the report, nothing created.",
            content = @Content(schema = @Schema(implementation = RestoreReport.class)))
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`site.exists`, `site.host-taken`, `upload.not-complete`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> createFromBackup(@RequestBody CreateBody body,
                                              @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                              Boolean dryRun,
                                              @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                                      required = false) String key,
                                              Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        String siteId = body.siteId() == null ? "" : body.siteId().trim();
        if (!mode.applies()) {
            operations.checkCreateFromBackup(caller, body.siteId(), body.hosts(), body.users());
            BackupOperations.newSiteSearchEnginesChoice(body.searchEngines());
            Path upload = uploads.consume(caller.principal().tokenId(), "platform", null, body.uploadId(), "backup");
            return ResponseEntity.ok(operations.createFromBackup(caller, siteId, body.name(), body.hosts(), upload,
                    body.users(), body.searchEngines(), mode));
        }
        // Checked and looked up inside the idempotent step, as a restore's upload (see restore).
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request), key,
                body, () -> {
                    operations.checkCreateFromBackup(caller, body.siteId(), body.hosts(), body.users());
                    BackupOperations.newSiteSearchEnginesChoice(body.searchEngines());
                    Path upload = IdempotencyService.notStored(() -> uploads.consume(caller.principal().tokenId(),
                            "platform", null, body.uploadId(), "backup"));
                    return accepted(jobs.submit("site.create-from-backup", "platform", siteId,
                        caller.principal().tokenId(), Permissions.CREATE_SITES.key(),
                        ApiJobScheduler.Lane.site(siteId), id -> {
                            try {
                                return map(operations.createFromBackup(caller, siteId, body.name(), body.hosts(),
                                        upload, body.users(), body.searchEngines(), Mode.APPLY));
                            } finally {
                                uploads.delete(body.uploadId());
                            }
                        }));
                });
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private static ResponseEntity<?> accepted(ApiJob job) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).header(HttpHeaders.LOCATION,
                IdempotencyService.jobLocation(job)).body(JobView.of(job));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object report) {
        return JSON.convertValue(report, Map.class);
    }

    private static String realm(Caller caller) {
        return caller.realm() == Realm.TENANT ? "site" : "platform";
    }

    /** The first of {@code candidates} the caller holds: the key a job's readers need. */
    private String held(Caller caller, Permission... candidates) {
        for (Permission permission : candidates) {
            if (guard.may(caller, permission)) {
                return permission.key();
            }
        }
        return candidates[0].key();
    }

    private String digest(Path file, long size, long modified) {
        return digests.computeIfAbsent(file.toAbsolutePath() + "|" + size + "|" + modified, k -> {
            try (InputStream in = Files.newInputStream(file)) {
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[1 << 16];
                for (int n; (n = in.read(buffer)) > 0; ) {
                    sha.update(buffer, 0, n);
                }
                return Base64.getEncoder().encodeToString(sha.digest());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
