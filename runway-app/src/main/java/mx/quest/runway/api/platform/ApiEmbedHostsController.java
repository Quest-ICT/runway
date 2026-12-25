package mx.quest.runway.api.platform;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.platform.EmbedHostOperations;
import mx.quest.runway.ops.platform.LogLevelOperations;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Embed hosts and log levels in the admin API: adapters over {@link EmbedHostOperations} and
 * {@link LogLevelOperations}. Both are idempotent by nature ({@code PUT} sets, {@code DELETE} removes), so they take
 * no idempotency key.
 */
@RestController
public class ApiEmbedHostsController {

    private static final String PROBLEM = ApiPlatformSettingsController.PROBLEM;
    private static final String FORBIDDEN = ApiPlatformSettingsController.FORBIDDEN;
    private static final String DRY_RUN = ApiPlatformSettingsController.DRY_RUN;

    private final EmbedHostOperations hosts;
    private final LogLevelOperations levels;

    public ApiEmbedHostsController(EmbedHostOperations hosts, LogLevelOperations levels) {
        this.hosts = hosts;
        this.levels = levels;
    }

    // ---- embed hosts ---------------------------------------------------------------------------------------

    @GetMapping(ApiPaths.APP + "/embed-hosts")
    @Tag(name = "Embed hosts", description = "The sources a site may add to its own public pages' Content Security "
            + "Policy, each limited to the directives approved here (Settings → Embed hosts).")
    @Operation(summary = "List the approved embed hosts", description = "Lists the approved hosts in the order they "
            + "were added, each with how many sites switched it on. Needs `READ_SETTINGS` or `CONFIGURE_PLATFORM`; "
            + "the ids of those sites also need `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of hosts.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<EmbedHostOperations.EmbedHostView> list(
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false)
            Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(hosts.list(ApiAccess.operationCaller(authentication)),
                EmbedHostOperations.EmbedHostView::id, limit, cursor);
    }

    /** The documented shape of an approval. */
    @Schema(description = "An embed host's approval.")
    public record EmbedHostDoc(
            @Schema(description = "Its name on the console, up to 60 characters.") String label,
            @Schema(description = "`https://` and a host, such as `https://www.youtube-nocookie.com`.") String source,
            @ArraySchema(schema = @Schema(description = "A directive it may join: `frame-src`, `img-src`, "
                    + "`media-src`, `font-src`, `style-src` or `connect-src`.")) List<String> directives) {
    }

    @PutMapping(ApiPaths.APP + "/embed-hosts/{id}")
    @Tag(name = "Embed hosts")
    @Operation(summary = "Approve an embed host", description = "Approves a host under `id`, or replaces the "
            + "approval with that id. A site still has to switch it on for its own pages. Needs "
            + "`CONFIGURE_PLATFORM`. Written to the platform activity log as `platform.embed-host-saved`. With "
            + "`dryRun=true` it checks and saves nothing.", requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = EmbedHostDoc.class))))
    @ApiResponse(responseCode = "200", description = "The approval as saved.")
    @ApiResponse(responseCode = "400", description = "`embed-host.invalid` (the field is named), "
            + "`request.unknown-field`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`embed-host.duplicate`: another id has this source; "
            + "`embed-host.too-many`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public EmbedHostOperations.EmbedHostView save(
            @Parameter(description = "The host's id: lowercase letters, digits and dashes.") @PathVariable String id,
            @RequestBody PatchBody body,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        JsonPatch fields = JsonPatch.of(body, "label", "source", "directives");
        return hosts.save(ApiAccess.operationCaller(authentication), id, fields.text("label").or(null),
                fields.text("source").or(null), fields.texts("directives").or(null), Mode.of(dryRun));
    }

    @DeleteMapping(ApiPaths.APP + "/embed-hosts/{id}")
    @Tag(name = "Embed hosts")
    @Operation(summary = "Withdraw an embed host", description = "Withdraws the approval: every site that had "
            + "switched the host on stops getting it from its next page. Needs `CONFIGURE_PLATFORM`. Written to the "
            + "platform activity log as `platform.embed-host-removed`. With `dryRun=true` it checks that the host "
            + "exists and removes nothing.")
    @ApiResponse(responseCode = "200", description = "Withdrawn.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`embed-host.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public EmbedHostOperations.Removed remove(
            @Parameter(description = "The host's id.") @PathVariable String id,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        return hosts.remove(ApiAccess.operationCaller(authentication), id, Mode.of(dryRun));
    }

    // ---- log levels ----------------------------------------------------------------------------------------

    @GetMapping(ApiPaths.APP + "/log-levels")
    @Tag(name = "Log levels", description = "How much each logger writes to the server log (Activity → Logs → Log "
            + "levels). A change applies at once on the node that serves the call and is kept across restarts.")
    @Operation(summary = "List the log levels", description = "Lists the common loggers and every logger with a "
            + "chosen level, each with the level it logs at now. Needs `READ_SETTINGS` or `CONFIGURE_PLATFORM`. "
            + "Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of loggers.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<LogLevelOperations.LevelView> levels(
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false)
            Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(levels.list(ApiAccess.operationCaller(authentication)),
                LogLevelOperations.LevelView::logger, limit, cursor);
    }

    /** The documented shape of a level change. */
    @Schema(description = "A logger's level.")
    public record LevelDoc(
            @Schema(description = "`OFF`, `ERROR`, `WARN`, `INFO`, `DEBUG` or `TRACE`; `null` for Default (the "
                    + "level it inherits).", nullable = true) String level) {
    }

    @PutMapping(ApiPaths.APP + "/log-levels/{logger}")
    @Tag(name = "Log levels")
    @Operation(summary = "Set a logger's level", description = "Sets the level now and keeps it; `null` returns the "
            + "logger to Default. `ROOT` in any case is the root logger. A logger the server itself sets is "
            + "refused. On a cluster it applies to the node that serves the call; the others take it at their next "
            + "start. Needs `CONFIGURE_PLATFORM`. Written to the platform activity log as "
            + "`platform.log-level-changed`. With `dryRun=true` it checks and changes nothing.", requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = LevelDoc.class))))
    @ApiResponse(responseCode = "200", description = "The logger as it is now.")
    @ApiResponse(responseCode = "400", description = "`log-level.invalid`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`log-level.locked-by-host`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`log-level.failed`: the logging system or the settings file "
            + "refused; the server log says why.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public LogLevelOperations.LevelView setLevel(
            @Parameter(description = "The logger's name, such as `mx.quest.runway`.") @PathVariable String logger,
            @RequestBody PatchBody body,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        String level = JsonPatch.of(body, "level").text("level").or(null);
        return levels.set(ApiAccess.operationCaller(authentication), logger, level, Mode.of(dryRun));
    }
}
