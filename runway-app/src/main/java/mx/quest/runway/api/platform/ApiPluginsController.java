package mx.quest.runway.api.platform;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.api.job.ApiJob;
import mx.quest.runway.api.job.ApiJobScheduler;
import mx.quest.runway.api.job.JobView;
import mx.quest.runway.api.upload.UploadService;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.plugins.PluginOperations;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * The platform's plugins in the admin API: an adapter over {@link PluginOperations}. Every change applies after the
 * next restart ({@code POST /__api/v1/app/restart}).
 */
@RestController
@Tag(name = "Plugins", description = "The installed plugins and their app-level settings. Installing, enabling, "
        + "disabling, retrying and uninstalling need `MANAGE_PLUGINS`, which amounts to full control of the server: "
        + "a plugin is code that runs in it. Every change applies after the next restart.")
public class ApiPluginsController {

    private static final String PROBLEM = ApiPlatformSettingsController.PROBLEM;
    private static final String FORBIDDEN = ApiPlatformSettingsController.FORBIDDEN
            + " `auth.wrong-realm`: a site token.";
    private static final String DRY_RUN = ApiPlatformSettingsController.DRY_RUN;
    private static final String KEY = ApiPlatformSettingsController.KEY;
    private static final String ID = "The plugin's id.";
    private static final String NOT_RUNNING = "`plugin.not-found`: not installed, or uninstalled and running only "
            + "until the next restart.";
    private static final String PENDING = "`plugin.install-pending`: an install of it is queued or running; `jobs` "
            + "names the job to wait for.";
    private static final String REFUSED = "`plugin.refused`: the detail says why.";
    private static final String WRITE_FAILED = "`plugin.write-failed`: the server could not write its files; the "
            + "server log says why.";
    private static final String BASE = ApiPaths.APP + "/plugins";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PluginOperations operations;
    private final UploadService uploads;
    private final ApiJobScheduler jobs;
    private final IdempotencyService idempotency;

    public ApiPluginsController(PluginOperations operations, UploadService uploads, ApiJobScheduler jobs,
                                IdempotencyService idempotency) {
        this.operations = operations;
        this.uploads = uploads;
        this.jobs = jobs;
        this.idempotency = idempotency;
    }

    @GetMapping(BASE)
    @Operation(summary = "List the plugins", description = "Every install folder with its state this boot, whether a "
            + "restart would change it, and whether a restart is needed at all. Any platform token. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The plugins.")
    public PluginOperations.PluginList list(Authentication authentication) {
        return operations.list(caller(authentication));
    }

    @GetMapping(BASE + "/{id}")
    @Operation(summary = "Read a plugin", description = "Any platform token. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The plugin.")
    @ApiResponse(responseCode = "404", description = "`plugin.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PluginOperations.PluginView read(@Parameter(description = ID) @PathVariable String id,
                                            Authentication authentication) {
        return operations.get(caller(authentication), id);
    }

    /** The documented shape of an install. */
    @Schema(description = "A plugin archive to install.")
    public record InstallBody(
            @Schema(description = "A completed upload of kind `plugin` (`POST /__api/v1/app/uploads`); it is used up "
                    + "by the install.", requiredMode = Schema.RequiredMode.REQUIRED) String uploadId) {
    }

    @PostMapping(BASE)
    @Operation(summary = "Install or upgrade a plugin", description = "Installs the plugin in an uploaded archive, or "
            + "upgrades it when its id is installed: the folder is replaced whole, its app-level settings and every "
            + "site's data are kept, and it stays enabled or disabled as it was. The build that is quarantined stays "
            + "quarantined when it is installed again (see retry); another one is tried at the next start. Runs as a "
            + "job on the platform lane; the job's report names the plugin, its version and whether it is enabled. "
            + "Until the job ends, enabling, disabling, retrying and uninstalling that plugin answer "
            + "`409 plugin.install-pending`. Applies after the next restart. An essential plugin's id is refused (it "
            + "comes with Runway). "
            + "Needs `MANAGE_PLUGINS`. Written to the platform activity log as `plugin.installed`. With "
            + "`dryRun=true` the archive is checked as an install checks it, answers `200`, and nothing is "
            + "installed (the upload is kept).")
    @ApiResponse(responseCode = "202", description = "Queued; poll the job.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = JobView.class)))
    @ApiResponse(responseCode = "200", description = "Dry run: what the archive would install.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PluginOperations.Installed.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "400", description = "`upload.wrong-kind`: the upload is of another kind; "
            + "`request.malformed-body`; `idempotency.invalid-key`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`upload.not-found`: no upload with that id for this token.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`upload.not-complete`: complete the upload first; "
            + "`idempotency.mismatch` or `idempotency.in-flight`: the key belongs to another request, or to one still "
            + "running.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "410", description = "`idempotency.expired`: the job this key started is no longer "
            + "kept.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "Dry run, and the job's error otherwise: `plugin.invalid`: the "
            + "archive cannot be installed; the detail says why.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "Dry run, and the job's error otherwise: "
            + WRITE_FAILED + " Starting a job: `job.shutting-down`: the server is stopping.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> install(@RequestBody InstallBody body,
                                     @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                     @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                             required = false) String key,
                                     Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        operations.checkManage(caller);
        String uploadId = body == null ? null : body.uploadId();
        if (Mode.of(dryRun) == Mode.DRY_RUN) {
            Path archive = uploads.consume(caller.principal().tokenId(), "platform", null, uploadId, "plugin");
            return ResponseEntity.ok(operations.install(caller, archive, Mode.DRY_RUN));
        }
        // The upload is looked up inside the idempotent step: the job deletes it when it ends, so a retry with the
        // same key replays the first answer instead of finding the upload gone.
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request), key, body,
                () -> {
                    Path archive = IdempotencyService.notStored(() -> uploads.consume(
                            caller.principal().tokenId(), "platform", null, uploadId, "plugin"));
                    Optional<String> plugin = operations.archivedId(caller, archive); // before the job uses it up
                    ApiJob job = jobs.submit("plugin.install", "platform", null, caller.principal().tokenId(),
                            Permissions.MANAGE_PLUGINS.key(), ApiJobScheduler.Lane.PLATFORM, id -> {
                                try {
                                    return map(operations.install(caller, archive, Mode.APPLY));
                                } finally {
                                    uploads.delete(uploadId);
                                }
                            });
                    plugin.ifPresent(id -> operations.installQueued(id, job.id(), () -> jobs.pending(job.id())));
                    return ResponseEntity.status(HttpStatus.ACCEPTED)
                            .header(HttpHeaders.LOCATION, IdempotencyService.jobLocation(job)).body(JobView.of(job));
                });
    }

    @PostMapping(BASE + "/{id}/enable")
    @Operation(summary = "Enable a plugin", description = "Marks the plugin enabled; it runs after the next restart. "
            + "Needs `MANAGE_PLUGINS`. Written to the platform activity log as `plugin.enabled`. With `dryRun=true` "
            + "it checks and changes nothing.")
    @ApiResponse(responseCode = "200", description = "The plugin; `enabled` is what the next start uses. A dry run "
            + "answers it as it is, with `applied` false.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = NOT_RUNNING, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = PENDING + " " + REFUSED, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = WRITE_FAILED, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PluginOperations.PluginView enable(@Parameter(description = ID) @PathVariable String id,
                                              @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                              Boolean dryRun, Authentication authentication) {
        return operations.setEnabled(caller(authentication), id, true, Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{id}/disable")
    @Operation(summary = "Disable a plugin", description = "Marks the plugin disabled; it stops after the next "
            + "restart. Plugins that require it are then blocked too, and this is not refused: read `requiredBy` "
            + "first, for example with `dryRun=true`. An essential plugin is refused. Needs "
            + "`MANAGE_PLUGINS`. Written to the platform activity log as `plugin.disabled`. With `dryRun=true` it "
            + "checks and changes nothing.")
    @ApiResponse(responseCode = "200", description = "The plugin; `enabled` is what the next start uses. A dry run "
            + "answers it as it is, with `applied` false.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = NOT_RUNNING, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = PENDING + " " + REFUSED + " An essential plugin cannot be "
            + "disabled.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = WRITE_FAILED, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PluginOperations.PluginView disable(@Parameter(description = ID) @PathVariable String id,
                                               @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                               Boolean dryRun, Authentication authentication) {
        return operations.setEnabled(caller(authentication), id, false, Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{id}/retry")
    @Operation(summary = "Retry a quarantined plugin", description = "A plugin that broke a start is quarantined "
            + "and skipped. This clears its marker, so the next restart tries it again (and quarantines it again if "
            + "it still breaks the start). It clears the marker of a disabled plugin too. Needs "
            + "`MANAGE_PLUGINS`. Written to the platform activity log as `plugin.retried`. With `dryRun=true` it "
            + "reports whether it is quarantined and changes nothing.")
    @ApiResponse(responseCode = "200", description = "Whether there was a quarantine to clear.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`plugin.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = PENDING, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = WRITE_FAILED, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PluginOperations.Retried retry(@Parameter(description = ID) @PathVariable String id,
                                          @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                          Boolean dryRun, Authentication authentication) {
        return operations.retry(caller(authentication), id, Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}")
    @Operation(summary = "Uninstall a plugin", description = "Removes the plugin's install folder; it stops after the "
            + "next restart. Its app-level settings and every site's data are kept, so a reinstall resumes with them. "
            + "Plugins that require it are blocked from the next restart, and this is not refused: read `requiredBy` "
            + "first, for example with `dryRun=true`. An essential plugin is refused. Needs `MANAGE_PLUGINS`. Written "
            + "to the platform activity log as `plugin.uninstalled`. With `dryRun=true` it checks and removes nothing. "
            + "Sent again while the removed plugin still runs, it answers `200` with `present` false and does "
            + "nothing; after that, or for a plugin that was not running, `404`.")
    @ApiResponse(responseCode = "200", description = "The plugin as it was before the call; `applied` says whether "
            + "the call was applied. Read it again for its state now.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`plugin.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = PENDING + " " + REFUSED + " An essential plugin cannot be "
            + "uninstalled.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = WRITE_FAILED, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PluginOperations.PluginView uninstall(@Parameter(description = ID) @PathVariable String id,
                                                 @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                                 Boolean dryRun, Authentication authentication) {
        return operations.uninstall(caller(authentication), id, Mode.of(dryRun));
    }

    @GetMapping(BASE + "/{id}/settings")
    @Operation(summary = "Read a plugin's app-level settings", description = "The settings the plugin declares for "
            + "the whole platform, with their type, default, range and current value, and the keys saved since this "
            + "node started. Secrets are never returned. Needs the plugin's `<id>|settings` permission when it "
            + "declares one, `READ_SETTINGS` or `CONFIGURE_PLATFORM`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The settings.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`plugin.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PluginOperations.PluginSettings settings(@Parameter(description = ID) @PathVariable String id,
                                                    Authentication authentication) {
        return operations.settings(caller(authentication), id);
    }

    @PatchMapping(BASE + "/{id}/settings")
    @Operation(summary = "Change a plugin's app-level settings", description = "Sets the settings the body names, as "
            + "`{\"key\": value}`; the others keep their value, whatever it is, and are not checked. `null` "
            + "returns a setting to its default; for a secret a string sets it and `null` keeps it, while every "
            + "setting it is bound to keeps its value (else it is dropped and listed in `dropped`). Saved at once; "
            + "applies after the next restart. Needs the plugin's `<id>|settings` permission when it declares one, "
            + "else `CONFIGURE_PLATFORM`. Written to the platform activity log as `plugin.settings-changed`, never "
            + "with a value. With `dryRun=true` every check runs, `dropped` lists what the change would drop, and "
            + "nothing is saved.", requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(type = "object", description = "Setting key to new value."))))
    @ApiResponse(responseCode = "200", description = "The settings after the change.")
    @ApiResponse(responseCode = "400", description = "`settings.invalid` naming the key, `request.invalid-field`, "
            + "`request.malformed-body`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`plugin.not-found`, `settings.unknown-key`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`settings.secret-on-server`: the server itself sets the secret "
            + "(`secret`) that the setting named in `field` is bound to, so it cannot be dropped. Change the setting "
            + "there, or, when the detail says so, send a new value for the secret in the same change.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public PluginOperations.PluginSettings updateSettings(@Parameter(description = ID) @PathVariable String id,
                                                          @RequestBody PatchBody body,
                                                          @Parameter(description = DRY_RUN) @RequestParam(
                                                                  required = false) Boolean dryRun,
                                                          Authentication authentication) {
        return operations.updateSettings(caller(authentication), id, JsonPatch.settingValues(body), Mode.of(dryRun));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object report) {
        return JSON.convertValue(report, Map.class);
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
