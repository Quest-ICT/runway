package mx.quest.runway.api.sites;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.function.Supplier;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.api.StrictBody;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.content.FragmentOperations;
import mx.quest.runway.ops.content.FragmentOperations.FragmentDetail;
import mx.quest.runway.ops.content.FragmentOperations.FragmentSummary;
import mx.quest.runway.web.RequestPaths;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * A site's fragments and error pages in the admin API: an adapter over {@link FragmentOperations}, which checks the
 * caller and writes the site's audit log. Site tokens only.
 */
@RestController
@Tag(name = "Site fragments", description = "The shared templates of one site: the master templates and parts its "
        + "pages are built from, and its own pages for errors such as 404. A change shows on every page that uses the "
        + "fragment, at once and without review, whatever the site's editorial level. Every call needs "
        + "`CONFIGURE_SITE`.")
public class ApiSiteFragmentsController {

    private static final String SITE_ID = ApiSitePagesController.SITE_ID;
    private static final String NAME = "The fragment's name, such as `_master`, or an error page's, such as `_404`.";
    private static final String DRY_RUN = ApiSitesController.DRY_RUN;
    private static final String KEY = ApiSitesController.KEY;
    private static final String BASE = ApiPaths.SITES + "/{siteId}/fragments";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final FragmentOperations operations;
    private final IdempotencyService idempotency;

    public ApiSiteFragmentsController(FragmentOperations operations, IdempotencyService idempotency) {
        this.operations = operations;
        this.idempotency = idempotency;
    }

    @GetMapping(BASE)
    @Operation(summary = "List the fragments and error pages", description = "Fragments first, then error pages, "
            + "each by name. Needs `CONFIGURE_SITE`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of fragments.")
    public ApiPage<FragmentSummary> list(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(caller(authentication), siteId), FragmentSummary::name, limit, cursor);
    }

    @GetMapping(BASE + "/{name}")
    @Operation(summary = "Read a fragment or error page", description = "Its sources, and the `fingerprint` an edit "
            + "needs. Needs `CONFIGURE_SITE`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The fragment.")
    @ApiResponse(responseCode = "404", description = "`fragment.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public FragmentDetail read(@Parameter(description = SITE_ID) @PathVariable String siteId,
                               @Parameter(description = NAME) @PathVariable String name,
                               Authentication authentication) {
        return operations.get(caller(authentication), siteId, name);
    }

    /** A new fragment. */
    @StrictBody
    @Schema(name = "FragmentCreateBody", description = "A new fragment.")
    public record CreateBody(
            @Schema(description = "Its name: `_`, a letter or digit, then letters, digits, `.`, `_` or `-`; not `_` "
                    + "and digits alone; at most 220 characters.", requiredMode = Schema.RequiredMode.REQUIRED) String name,
            @Schema(description = "Its HTML source; empty when absent.") String html,
            @Schema(description = "The template logic that goes with it; optional.") String thxml) {
    }

    @PostMapping(BASE)
    @Operation(summary = "Create a fragment", description = "Needs `CONFIGURE_SITE`. Written to the site's audit log "
            + "as `fragment.created`.")
    @ApiResponse(responseCode = "201", description = "Created; the fragment.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = FragmentDetail.class)))
    @ApiResponse(responseCode = "400", description = "`fragment.unsafe-name`, `request.unknown-field`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`fragment.already-exists`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> create(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                    @RequestBody CreateBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode), () -> operations.create(caller,
                siteId, body.name(), body.html(), body.thxml(), mode));
    }

    /** A new error page. */
    @StrictBody
    @Schema(name = "ErrorPageCreateBody", description = "Which error the new page is for.")
    public record ErrorPageBody(@Schema(description = "An HTTP error status, 400 to 599, such as 404.",
            requiredMode = Schema.RequiredMode.REQUIRED) Integer status) {
    }

    @PostMapping(BASE + "/error-pages")
    @Operation(summary = "Create an error page", description = "Creates the site's own page for an error status from "
            + "its `_master` template, with a heading and a sentence in English to rewrite. Visitors who meet that "
            + "error see it at once. Needs `CONFIGURE_SITE`. Written to the site's audit log as `fragment.created`.")
    @ApiResponse(responseCode = "201", description = "Created; the error page.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = FragmentDetail.class)))
    @ApiResponse(responseCode = "400", description = "`fragment.invalid-status`, `request.unknown-field`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`fragment.already-exists`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> createErrorPage(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                             @RequestBody ErrorPageBody body,
                                             @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                             Boolean dryRun,
                                             @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                                     required = false) String key,
                                             Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode), () -> operations.createErrorPage(
                caller, siteId, body.status() == null ? null : body.status().toString(), mode));
    }

    /** The documented shape of an edit. */
    @Schema(name = "FragmentEditDoc", description = "A change to a fragment or error page. An absent source stays.")
    public record EditDoc(
            @Schema(description = "The `fingerprint` read with it.", requiredMode = Schema.RequiredMode.REQUIRED)
            String fingerprint,
            @Schema(description = "The HTML source; an empty text empties it.") String html,
            @Schema(description = "The template logic; `null` for none.", nullable = true) String thxml) {
    }

    @PatchMapping(BASE + "/{name}")
    @Operation(summary = "Edit a fragment or error page", description = "Visitors see the change at once, on every "
            + "page that uses it; an error in a master template breaks all of its pages. A dry run checks the "
            + "`fingerprint` but not whether the templates render: preview a page for that. Needs `CONFIGURE_SITE`. "
            + "Written to the site's audit log as `fragment.saved`.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(schema = @Schema(implementation = EditDoc.class))))
    @ApiResponse(responseCode = "200", description = "The fragment as it now is.")
    @ApiResponse(responseCode = "400", description = "`fragment.fingerprint-required`, "
            + "`request.unknown-field`, `request.invalid-field` (a null `html` too).",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`fragment.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`fragment.changed`: someone changed it since; read it again.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public FragmentDetail edit(@Parameter(description = SITE_ID) @PathVariable String siteId,
                               @Parameter(description = NAME) @PathVariable String name, @RequestBody PatchBody body,
                               @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                               Authentication authentication) {
        Caller caller = caller(authentication);
        operations.check(caller, siteId);
        JsonPatch patch = JsonPatch.of(body, "fingerprint", "html", "thxml").notNull("html");
        return operations.edit(caller, siteId, name, patch.text("html"), patch.text("thxml"),
                patch.text("fingerprint").or(null), Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{name}")
    @Operation(summary = "Delete a fragment or error page", description = "**Irreversible** except by restoring a "
            + "backup. Pages that use a deleted fragment stop working: `masterOfCount` in the answer says how many name "
            + "it as their master template, and `masterOf` which, so try a dry run first. Without its own error page, a status gets the "
            + "platform's plain one. Needs `CONFIGURE_SITE`. Written to the site's audit log as `fragment.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; the fragment as it was.")
    @ApiResponse(responseCode = "404", description = "`fragment.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public FragmentDetail delete(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                 @Parameter(description = NAME) @PathVariable String name,
                                 @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                 Authentication authentication) {
        return operations.delete(caller(authentication), siteId, name, Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{name}/reload")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Read the templates from disk again", description = "For a change made in the site's folder "
            + "outside Runway; edits through this API or the console need no reload. It covers all of the site's "
            + "templates, and the site's pages are indexed for search again. It can be sent again at any time, so it takes "
            + "no `Idempotency-Key`. It has no dry run. Needs `CONFIGURE_SITE`.")
    @ApiResponse(responseCode = "204", description = "Done; no body.")
    @ApiResponse(responseCode = "404", description = "`fragment.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public void reload(@Parameter(description = SITE_ID) @PathVariable String siteId,
                       @Parameter(description = NAME) @PathVariable String name, Authentication authentication) {
        operations.reload(caller(authentication), siteId, name);
    }

    private ResponseEntity<?> once(Caller.Token caller, HttpServletRequest request, String key,
                                   ApiSitesController.Echo echo, Supplier<FragmentDetail> call) {
        return idempotency.run(caller.principal().tokenId(), request.getMethod(), RequestPaths.normalized(request),
                key, echo, () -> ResponseEntity.status(HttpStatus.CREATED).body(call.get()));
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
