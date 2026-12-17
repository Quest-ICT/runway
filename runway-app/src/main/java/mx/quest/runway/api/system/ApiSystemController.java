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
@Tag(name = "System", description = "What is running and how it is, the platform dashboard, and the template "
        + "cache. Every answer describes the node that served the call.")
public class ApiSystemController {

    private static final String FORBIDDEN = "`auth.forbidden`: the token, or its issuer at the moment of the call, "
            + "lacks the permission named in the detail.";

    private final SystemOperations system;
    private final IdempotencyService idempotency;

    public ApiSystemController(SystemOperations system, IdempotencyService idempotency) {
        this.system = system;
        this.idempotency = idempotency;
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
            + "`DEGRADED` or `DOWN`), the data directory's state, whether every essential plugin loaded, the sites "
            + "whose role store is quarantined and, for a token holding `VIEW_TENANCIES`, each site's health as its "
            + "`/__health` probe reports it (`sites` is `null` otherwise). Any platform token may read it. Changes "
            + "nothing.")
    @ApiResponse(responseCode = "200", description = "The health report.")
    public SystemOperations.Health health(Authentication authentication) {
        return system.health(ApiAccess.operationCaller(authentication));
    }

    @GetMapping(ApiPaths.APP + "/dashboard")
    @Operation(summary = "Read the platform dashboard", description = "Returns the console dashboard's counts "
            + "(sites, platform users, running plugins) and the plugin cards this token may see, by plugin and "
            + "template. Needs `VIEW_APP_DASHBOARD`. Changes nothing.")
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
    @ApiResponse(responseCode = "200", description = "Cleared, or for a dry run, would be cleared.")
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
}
