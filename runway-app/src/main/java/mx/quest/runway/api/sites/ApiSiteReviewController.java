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
import mx.quest.runway.api.StrictBody;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.pages.PageResults.PageSummary;
import mx.quest.runway.ops.pages.PageReviewOperations;
import mx.quest.runway.ops.pages.PageReviewOperations.Item;
import mx.quest.runway.ops.pages.PageReviewOperations.QueueEntry;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The review queue of a site in the admin API: an adapter over {@link PageReviewOperations}, which checks the caller.
 * Site tokens only.
 */
@RestController
@Tag(name = "Site review", description = "Pages that wait for someone to approve them, on a site that reviews its "
        + "pages. Every call needs `APPROVE_PAGES`. A token that also holds `EDIT_PAGES` can approve its own work: "
        + "issue two tokens where the reviewer must be someone else.")
public class ApiSiteReviewController {

    private static final String SITE_ID = ApiSitePagesController.SITE_ID;
    private static final String SLUG = ApiSitePagesController.SLUG;
    private static final String BASE = ApiPaths.SITES + "/{siteId}/review";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final PageReviewOperations operations;
    private final IdempotencyService idempotency;

    public ApiSiteReviewController(PageReviewOperations operations, IdempotencyService idempotency) {
        this.operations = operations;
        this.idempotency = idempotency;
    }

    @GetMapping(BASE)
    @Operation(summary = "List what waits for review", description = "Oldest submission first. Needs `APPROVE_PAGES`. "
            + "Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of the queue.")
    public ApiPage<QueueEntry> queue(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.queue(ApiAccess.operationCaller(authentication), siteId), QueueEntry::slug,
                limit, cursor);
    }

    @GetMapping(BASE + "/{slug}")
    @Operation(summary = "Read what waits for review", description = "What approving would publish, what visitors see "
            + "now, which settings and sources differ, and what the quality checks find. Needs `APPROVE_PAGES`. "
            + "Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The page under review.")
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`page.not-in-review`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public Item read(@Parameter(description = SITE_ID) @PathVariable String siteId,
                     @Parameter(description = SLUG) @PathVariable String slug, Authentication authentication) {
        return operations.get(ApiAccess.operationCaller(authentication), siteId, slug);
    }

    /** What is approved. */
    @StrictBody
    @Schema(name = "ReviewApproveBody", description = "Which content is approved.")
    public record ApproveBody(@Schema(description = "The `fingerprint` read with the item.",
            requiredMode = Schema.RequiredMode.REQUIRED) String fingerprint) {
    }

    @PostMapping(BASE + "/{slug}/approve")
    @Operation(summary = "Approve and publish", description = "Publishes the draft, or puts the pending change in "
            + "place of the page, and visitors see it at once; when the page was unpublished meanwhile, the change "
            + "becomes the draft and the page stays off the site. Refused when the content is not the "
            + "one `fingerprint` names. Needs `APPROVE_PAGES`. Written to the site's audit log as "
            + "`page.review.approved`.")
    @ApiResponse(responseCode = "200", description = "The page.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PageSummary.class)))
    @ApiResponse(responseCode = "400", description = "`request.unknown-field`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`page.changed`: read the item again. `page.not-in-review`, "
            + "`page.path-collision`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`page.quality-blocked`: the page has quality errors; "
            + "`findings` lists them. `page.missing-master`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = ApiSitePagesController.NO_RENDER,
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> approve(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = SLUG) @PathVariable String slug, @RequestBody ApproveBody body,
            @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            @Parameter(description = ApiSitesController.KEY) @RequestHeader(name = "Idempotency-Key", required = false)
            String key, Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = ApiAccess.operationCaller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode),
                () -> operations.approve(caller, siteId, slug, body.fingerprint(), mode));
    }

    /** What to change. */
    @StrictBody
    @Schema(name = "ReviewReturnBody", description = "What the editor needs to change.")
    public record ReturnBody(@Schema(description = "The note the editor sees; up to 2,000 characters are kept.",
            requiredMode = Schema.RequiredMode.REQUIRED) String note) {
    }

    @PostMapping(BASE + "/{slug}/return")
    @Operation(summary = "Send back to the editor", description = "Takes the page out of the queue with a note. "
            + "Nothing about the page or the pending change is altered. It has no dry run. Needs `APPROVE_PAGES`. "
            + "Written to the site's audit log as `page.review.returned`.")
    @ApiResponse(responseCode = "200", description = "The page.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PageSummary.class)))
    @ApiResponse(responseCode = "400", description = "`page.note-required`, `request.unknown-field`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`page.not-in-review`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> sendBack(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = SLUG) @PathVariable String slug, @RequestBody ReturnBody body,
            @Parameter(description = ApiSitesController.KEY) @RequestHeader(name = "Idempotency-Key", required = false)
            String key, Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = ApiAccess.operationCaller(authentication);
        return once(caller, request, key, new ApiSitesController.Echo(body, Mode.APPLY),
                () -> operations.sendBack(caller, siteId, slug, body.note()));
    }

    private ResponseEntity<?> once(Caller.Token caller, HttpServletRequest request, String key,
                                   ApiSitesController.Echo echo, Supplier<PageSummary> call) {
        return idempotency.run(caller.principal().tokenId(), request.getMethod(), RequestPaths.normalized(request),
                key, echo, () -> ResponseEntity.ok(call.get()));
    }
}
