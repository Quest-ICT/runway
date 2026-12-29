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
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.platform.ScriptHostOperations;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The script hosts and their assignment to sites, over {@link ScriptHostOperations}. */
@RestController
public class ApiScriptHostsController {

    private static final String PROBLEM = ApiPlatformSettingsController.PROBLEM;
    private static final String FORBIDDEN = ApiPlatformSettingsController.FORBIDDEN;
    private static final String DRY_RUN = ApiPlatformSettingsController.DRY_RUN;
    private static final String ID = "The host's id: lowercase letters, digits and dashes.";
    private static final String SITE_ID = "The site's id.";

    private final ScriptHostOperations hosts;

    public ApiScriptHostsController(ScriptHostOperations hosts) {
        this.hosts = hosts;
    }

    @GetMapping(ApiPaths.APP + "/script-hosts")
    @Tag(name = "Script hosts", description = "The third-party hosts a site's public pages may take scripts from, and "
            + "which site gets which (Settings → Embed hosts, and Sites). Only the platform decides both.")
    @Operation(summary = "List the script hosts", description = "Lists the script hosts in the order they were added, "
            + "each with how many sites have it. Needs `READ_SETTINGS` or `CONFIGURE_PLATFORM`; the ids of those sites "
            + "also need `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of hosts.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<ScriptHostOperations.ScriptHostView> list(
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false)
            Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(hosts.list(ApiAccess.operationCaller(authentication)),
                ScriptHostOperations.ScriptHostView::id, limit, cursor);
    }

    /** The documented shape of a script host. */
    @Schema(description = "A script host.")
    public record ScriptHostDoc(
            @Schema(description = "Its name on the console, up to 80 characters.") String label,
            @Schema(description = "Exactly `https://` and a host, with an optional port: no wildcard and no path.")
            String source,
            @ArraySchema(schema = @Schema(description = "Another directive the source joins on the same sites: "
                    + "`connect-src`, `img-src`, `frame-src`, `media-src`, `font-src` or `style-src`."))
            List<String> alsoDirectives) {
    }

    @PutMapping(ApiPaths.APP + "/script-hosts/{id}")
    @Tag(name = "Script hosts")
    @Operation(summary = "Add a script host", description = "Adds a host under `id`, or replaces the entry with that "
            + "id: the sites it is assigned to get the new source on their next page. By itself it changes no site: "
            + "assign it. Needs `CONFIGURE_PLATFORM` and `MANAGE_TENANCIES`. Written to the platform activity log as "
            + "`platform.script-host-saved`, unless nothing changed; a new source is written with the old one and the "
            + "sites it reaches. With `dryRun=true` it checks and saves nothing.", requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = ScriptHostDoc.class))))
    @ApiResponse(responseCode = "200", description = "The host as saved.")
    @ApiResponse(responseCode = "400", description = "`script-host.invalid` (the field is named), "
            + "`request.unknown-field`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`script-host.duplicate`: another id has this source; "
            + "`script-host.too-many`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ScriptHostOperations.ScriptHostView save(@Parameter(description = ID) @PathVariable String id,
            @RequestBody PatchBody body,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        JsonPatch fields = JsonPatch.of(body, "label", "source", "alsoDirectives");
        return hosts.save(ApiAccess.operationCaller(authentication), id, fields.text("label").or(null),
                fields.text("source").or(null), fields.texts("alsoDirectives").or(null), Mode.of(dryRun));
    }

    @DeleteMapping(ApiPaths.APP + "/script-hosts/{id}")
    @Tag(name = "Script hosts")
    @Operation(summary = "Withdraw a script host", description = "Removes the host and its assignments: those sites "
            + "stop loading its scripts on their next page. A copy a browser or a CDN already holds keeps them until it "
            + "expires (five minutes by default). Needs `CONFIGURE_PLATFORM` and `MANAGE_TENANCIES`. Written to the "
            + "platform activity log as `platform.script-host-removed`. With `dryRun=true` it checks that the host "
            + "exists and removes nothing.")
    @ApiResponse(responseCode = "200", description = "Withdrawn.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`script-host.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ScriptHostOperations.WithdrawnScriptHost remove(@Parameter(description = ID) @PathVariable String id,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        return hosts.remove(ApiAccess.operationCaller(authentication), id, Mode.of(dryRun));
    }

    @GetMapping(ApiPaths.APP + "/sites/{siteId}/script-hosts")
    @Tag(name = "Script hosts")
    @Operation(summary = "Read a site's script hosts", description = "The script hosts assigned to a site. Needs "
            + "`VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The assignment.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`site.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ScriptHostOperations.SiteScriptHostsView of(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                                       Authentication authentication) {
        return hosts.of(ApiAccess.operationCaller(authentication), siteId);
    }

    /** The documented shape of an assignment. */
    @Schema(description = "A site's script hosts.")
    public record AssignmentDoc(
            @ArraySchema(schema = @Schema(description = "The id of a script host."), arraySchema = @Schema(
                    description = "Every script host the site is to have: it replaces the current list, and an empty one "
                            + "takes them all away.", requiredMode = Schema.RequiredMode.REQUIRED)) List<String> hosts) {
    }

    @PutMapping(ApiPaths.APP + "/sites/{siteId}/script-hosts")
    @Tag(name = "Script hosts")
    @Operation(summary = "Assign script hosts to a site", description = "Replaces the script hosts assigned to a site; "
            + "an empty list takes them all away. The site's public pages then run scripts from them, under its strict "
            + "policy too, on the public hosts it lists. The site needs a `consoleUrl` first, and the platform console "
            + "stops answering on those public hosts. Needs `CONFIGURE_PLATFORM` and `MANAGE_TENANCIES`. Written to "
            + "the platform activity log as `site.script-hosts-changed`. With `dryRun=true` it checks and changes "
            + "nothing.", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = AssignmentDoc.class))))
    @ApiResponse(responseCode = "200", description = "The assignment as it is now.")
    @ApiResponse(responseCode = "400", description = "`script-host.unknown`, with the ids in `hosts`; "
            + "`request.unknown-field`; `request.invalid-field` without `hosts`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`site.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`site.console-url-required`: the site's console has no address "
            + "of its own; `site.public-host-required`: the site lists no host, and they apply only on those; `site.platform-console-unreachable`: no name in `runway.console.hosts` would be left for "
            + "the platform console.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ScriptHostOperations.SiteScriptHostsView assign(
            @Parameter(description = SITE_ID) @PathVariable String siteId, @RequestBody PatchBody body,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        List<String> ids = JsonPatch.of(body, "hosts").texts("hosts").or(null);
        if (ids == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-field", "Send 'hosts', the whole list of "
                    + "script hosts the site is to have. An empty list takes them all away.", "hosts",
                    java.util.Map.of());
        }
        return hosts.assign(ApiAccess.operationCaller(authentication), siteId, ids, Mode.of(dryRun));
    }
}
