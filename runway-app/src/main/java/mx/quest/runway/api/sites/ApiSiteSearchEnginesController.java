package mx.quest.runway.api.sites;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.sites.SiteSearchEngineOperations;
import mx.quest.runway.ops.sites.SiteSearchEngineOperations.SearchEnginesView;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Whether search engines may index a site, as its own managers set it: an adapter over
 * {@link SiteSearchEngineOperations}, which checks the caller and writes the site's audit log. Site tokens only; a
 * platform token sets the same value with {@code PATCH /app/sites/{siteId}}.
 */
@RestController
@Tag(name = "Site search engines", description = "Whether search engines may index a site. A hidden site answers "
        + "every request with `X-Robots-Tag: noindex, nofollow`, serves a robots.txt that disallows everything, and "
        + "answers 404 for its sitemap, llms.txt and IndexNow key. Its pages stay reachable to anyone who has the "
        + "address: this asks search engines not to index the site; it does not restrict access.")
public class ApiSiteSearchEnginesController {

    private static final String SITE_ID = "The site's id; it must be the token's own site.";
    private static final String BASE = ApiPaths.SITES + "/{siteId}/search-engines";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final SiteSearchEngineOperations operations;

    public ApiSiteSearchEnginesController(SiteSearchEngineOperations operations) {
        this.operations = operations;
    }

    @GetMapping(BASE)
    @Operation(summary = "Read whether search engines may index the site", description = "Any token of the site. "
            + "Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The setting.",
            content = @Content(schema = @Schema(implementation = SearchEnginesView.class)))
    public SearchEnginesView get(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                 Authentication authentication) {
        return operations.get(ApiAccess.operationCaller(authentication), siteId);
    }

    /** The documented shape of the change. */
    @Schema(description = "Whether search engines may index the site.")
    public record SearchEnginesDoc(
            @Schema(description = "`visible` (search engines may index the site) or `hidden` (they are asked not "
                    + "to).", allowableValues = {"visible", "hidden"},
                    requiredMode = Schema.RequiredMode.REQUIRED) String searchEngines) {
    }

    @PutMapping(BASE)
    @Operation(summary = "Set whether search engines may index the site", description = "Sets the site `visible` or "
            + "`hidden`; it applies on the next request. Setting the value it already has changes nothing. Needs "
            + "`CONFIGURE_SITE`. Written to the site's audit log as `site.search-engines-changed`.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(schema = @Schema(implementation = SearchEnginesDoc.class))))
    @ApiResponse(responseCode = "200", description = "The setting as stored, or in a dry run as it would be.",
            content = @Content(schema = @Schema(implementation = SearchEnginesView.class)))
    @ApiResponse(responseCode = "400", description = "`site.invalid-search-engines`, `request.unknown-field`, "
            + "`request.invalid-field`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public SearchEnginesView set(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                 @RequestBody JsonNode body,
                                 @Parameter(description = ApiSitesController.DRY_RUN)
                                 @RequestParam(required = false) Boolean dryRun,
                                 Authentication authentication) {
        var caller = ApiAccess.operationCaller(authentication);
        operations.checkSet(caller, siteId);
        String value = JsonPatch.of(body, "searchEngines").text("searchEngines").or(null);
        return operations.set(caller, siteId, value, Mode.of(dryRun));
    }
}
