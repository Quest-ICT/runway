package mx.quest.runway.api.system;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.api.job.ApiJob;
import mx.quest.runway.api.job.ApiJobScheduler;
import mx.quest.runway.api.job.JobView;
import mx.quest.runway.authz.Permissions;
import org.springframework.http.HttpHeaders;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.http.HttpStatus;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.system.SystemOperations;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The System group of the admin API: an adapter over {@link SystemOperations}, which
 * checks the caller itself. Every answer describes the node that served the call.
 */
@RestController
@Tag(name = "System", description = "What is running and how it is, the platform dashboard, the template cache, "
        + "and the restart. Every answer describes the node that served the call.")
public class ApiSystemController {

    private static final String FORBIDDEN = "`auth.forbidden`: the token, or its issuer at the moment of the call, "
            + "lacks the permission named in the detail.";

    private final SystemOperations system;
    private final IdempotencyService idempotency;
    private final ApiJobScheduler jobs;

    public ApiSystemController(SystemOperations system, IdempotencyService idempotency, ApiJobScheduler jobs) {
        this.system = system;
        this.idempotency = idempotency;
        this.jobs = jobs;
    }

    @GetMapping(ApiPaths.APP + "/about")
    @Operation(summary = "Describe the running platform", description = "Returns the version, the build time, the "
            + "node's name, start time and uptime, the Java runtime, every installed plugin with its state, and "
            + "what a restart would apply. Any platform token may read it. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The description.")
    public SystemOperations.About about(Authentication authentication) {
        return system.about(ApiAccess.operationCaller(authentication));
    }

    @GetMapping(ApiPaths.APP + "/health")
    @Operation(summary = "Report the platform's health", description = "Returns the overall status (`UP`, "
            + "`DEGRADED` or `DOWN`), the data directory's state, whether every essential plugin loaded, how many "
            + "sites have their role store quarantined (and which, for a token that may list sites) and, for a token "
            + "holding `VIEW_TENANCIES`, each site's health as its `/__health` probe reports it (`sites` is `null` "
            + "otherwise). Any platform token may read it. Changes "
            + "nothing.")
    @ApiResponse(responseCode = "200", description = "The health report.")
    public SystemOperations.Health health(Authentication authentication) {
        return system.health(ApiAccess.operationCaller(authentication));
    }

    @GetMapping(ApiPaths.APP + "/dashboard")
    @Operation(summary = "Read the platform dashboard", description = "Returns the console dashboard's counts "
            + "(sites, platform users, running plugins, sites hidden from search engines) and the plugin cards this "
            + "token may see, by plugin and template. Needs `VIEW_APP_DASHBOARD`; the ids of the hidden sites also "
            + "need `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The dashboard.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(
            mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public SystemOperations.Dashboard dashboard(Authentication authentication) {
        return system.dashboard(ApiAccess.operationCaller(authentication));
    }

    @PostMapping(ApiPaths.APP + "/template-cache/clear")
    @Operation(summary = "Clear the template cache", description = "Clears the parsed-template cache of the node "
            + "that serves the call. Harmless: each page re-reads its template on its next request. Runway already "
            + "evicts precisely on every edit and re-reads a template whose file changed, so this is a backstop. On a "
            + "cluster each node has its own cache, and this clears only one. Needs `CONFIGURE_PLATFORM`. Written to "
            + "the platform activity log as `platform.template-cache-cleared`. With `dryRun=true` it checks the "
            + "permission and clears nothing.")
    @ApiResponse(responseCode = "200", description = "Cleared, or for a dry run, would be cleared.", content = @Content(
            mediaType = "application/json", schema = @Schema(
                    implementation = SystemOperations.TemplateCacheCleared.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(
            mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> clearTemplateCache(
            @Parameter(description = "`true` to check without clearing.") @RequestParam(required = false)
            Boolean dryRun,
            @Parameter(description = "Optional. A client-chosen key of 8 to 128 letters, digits, `.`, `_`, `:` or `-`; a retry with the same "
                    + "key replays the first answer instead of acting twice.")
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = ApiAccess.operationCaller(authentication);
        Mode mode = Mode.of(dryRun);
        Map<String, Object> echo = new LinkedHashMap<>();
        echo.put("dryRun", mode == Mode.DRY_RUN);
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request),
                idempotencyKey, echo, () -> ResponseEntity.ok(system.clearTemplateCache(caller, mode)));
    }

    @PostMapping(ApiPaths.APP + "/restart")
    @Operation(summary = "Restart the node", description = "Restarts the node that serves the call, to apply what "
            + "only a start reads: plugin installs, upgrades and removals, and kernel settings saved as pending "
            + "(`GET /__api/v1/app/about` lists them under `restart`). Runs as a job on the platform lane: running "
            + "jobs and platform jobs accepted earlier finish first. From the moment this answers `202`, other new "
            + "jobs are refused (`503 job.shutting-down`) and site jobs still queued do not start: they end "
            + "`failed` with `job.interrupted` after the restart, having changed nothing. The job ends `succeeded` "
            + "as soon as the restart is asked for; the process then closes gracefully and the service manager starts it again (without a supervisor "
            + "it only stops). While it is down every call fails to connect: poll `GET /__api/v1/app/about` until "
            + "`startedAt` differs from the value in the job's report. On a cluster it restarts this node only. Needs "
            + "`RESTART`. Written to the platform activity log as `platform.restart`. With `dryRun=true` it checks "
            + "the permission, answers `200` and restarts nothing.")
    @ApiResponse(responseCode = "202", description = "Queued; poll the job. Its report is the node, its current "
            + "`startedAt`, and `restarting: true`.", content = @Content(mediaType = "application/json",
            schema = @Schema(implementation = JobView.class)))
    @ApiResponse(responseCode = "200", description = "Dry run: the restart would be asked for.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SystemOperations.RestartRequested.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(
            mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`job.shutting-down`: the node is already stopping or about to "
            + "restart.", content = @Content(mediaType = ApiProblem.MEDIA_TYPE,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> restart(
            @Parameter(description = "`true` to check without restarting.") @RequestParam(required = false)
            Boolean dryRun,
            @Parameter(description = "Optional. A client-chosen key of 8 to 128 letters, digits, `.`, `_`, `:` or `-`; a retry with the same "
                    + "key replays the first answer instead of acting twice.")
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = ApiAccess.operationCaller(authentication);
        Mode mode = Mode.of(dryRun);
        if (mode == Mode.DRY_RUN) {
            return ResponseEntity.ok(system.restart(caller, mode));
        }
        system.checkRestart(caller);
        Map<String, Object> echo = new LinkedHashMap<>();
        echo.put("dryRun", false);
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request),
                idempotencyKey, echo, () -> {
                    ApiJob job = jobs.submitRestart("platform.restart", caller.principal().tokenId(),
                            Permissions.RESTART.key(), id -> map(system.restart(caller, Mode.APPLY)));
                    return ResponseEntity.status(HttpStatus.ACCEPTED)
                            .header(HttpHeaders.LOCATION, IdempotencyService.jobLocation(job)).body(JobView.of(job));
                });
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object report) {
        return JSON.convertValue(report, Map.class);
    }
}
