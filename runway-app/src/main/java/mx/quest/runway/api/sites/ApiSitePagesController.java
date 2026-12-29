package mx.quest.runway.api.sites;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.extensions.Extension;
import io.swagger.v3.oas.annotations.extensions.ExtensionProperty;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiDescriptionConfig;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.api.StrictBody;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.pages.PageEdit;
import mx.quest.runway.ops.pages.PageOperations;
import mx.quest.runway.ops.pages.PageResults.ConflictOut;
import mx.quest.runway.ops.pages.PageResults.PageDetail;
import mx.quest.runway.ops.pages.PageResults.PageSummary;
import mx.quest.runway.ops.pages.PageResults.Preview;
import mx.quest.runway.ops.pages.PageResults.Saved;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * A site's pages in the admin API: an adapter over {@link PageOperations}, which checks the caller, applies the site's
 * editorial level and has the audit lines written. Site tokens only.
 */
@RestController
@Tag(name = "Site pages", description = "The pages of one site: their sources, their settings, and whether visitors "
        + "can reach them. A new page is a draft until it is published. On a site that reviews its pages, a token "
        + "without `APPROVE_PAGES` cannot publish, and its changes of a published page wait for approval while "
        + "visitors keep seeing the page as it was. A page's HTML and logic run on the site: whoever may edit pages "
        + "decides what its visitors' browsers do.")
public class ApiSitePagesController {

    static final String SITE_ID = "The site's id; it must be the token's own site.";
    static final String SLUG = "The page's id, as the list of pages gives it.";
    private static final String DRY_RUN = ApiSitesController.DRY_RUN;
    private static final String KEY = ApiSitesController.KEY;
    private static final String BASE = ApiPaths.SITES + "/{siteId}/pages";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;
    private static final String BLOCKED = "`page.quality-blocked`: the site publishes only pages without quality "
            + "errors; `findings` lists them.";
    static final String NO_RENDER = "`storage.unavailable`: the server could not write the temporary files it renders "
            + "the page from, for example because its disk is full. It says nothing about the page.";
    private static final String[] FIELDS = {"fingerprint", "path", "localizedPaths", "locales", "title",
            "description", "activeNav", "template", "author", "publishedOn", "canonical", "cacheControl", "noindex",
            "nosnippet", "gone", "params", "html", "thxml"};

    private final PageOperations operations;
    private final IdempotencyService idempotency;

    public ApiSitePagesController(PageOperations operations, IdempotencyService idempotency) {
        this.operations = operations;
        this.idempotency = idempotency;
    }

    @GetMapping(BASE)
    @Operation(summary = "List the site's pages", description = "Every page, drafts included, by id. Needs "
            + "`EDIT_PAGES` or `DISABLE_PAGES`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of pages.")
    public ApiPage<PageSummary> list(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(caller(authentication), siteId), PageSummary::slug, limit, cursor);
    }

    /** The addresses in dispute. */
    @Schema(name = "PageConflicts", description = "The public addresses that two things claim.")
    public record Conflicts(@Schema(description = "One entry per address and language; usually empty.")
                            List<ConflictOut> conflicts) {
    }

    @GetMapping(ApiPaths.SITES + "/{siteId}/page-conflicts")
    @Operation(summary = "List the addresses that two things claim", description = "A page and a plugin's content, "
            + "such as a blog entry, or two plugins' contents, at one public address. Needs `EDIT_PAGES` or "
            + "`DISABLE_PAGES`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The addresses in dispute.")
    public Conflicts conflicts(@Parameter(description = SITE_ID) @PathVariable String siteId,
                               Authentication authentication) {
        return new Conflicts(operations.conflicts(caller(authentication), siteId));
    }

    /** The master templates. */
    @Schema(name = "PageTemplates", description = "The master templates a page of the site can be based on.")
    public record Templates(@Schema(description = "Their names; each starts with `_`.") List<String> templates) {
    }

    @GetMapping(ApiPaths.SITES + "/{siteId}/page-templates")
    @Operation(summary = "List the master templates", description = "The templates that give pages their header, "
            + "footer and scripts. Needs `EDIT_PAGES`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The templates.")
    public Templates templates(@Parameter(description = SITE_ID) @PathVariable String siteId,
                               Authentication authentication) {
        return new Templates(operations.masters(caller(authentication), siteId));
    }

    /** A new page. */
    @StrictBody
    @Schema(name = "PageCreateBody", description = "A new page.")
    public record CreateBody(
            @Schema(description = "The new page's id: letters, digits, `.`, `_` and `-`, starting with a letter or "
                    + "digit; at most 220 characters.", requiredMode = Schema.RequiredMode.REQUIRED) String slug,
            @Schema(description = "Its public path; `/` and the id when absent.") String path,
            @Schema(description = "Its title in the site's default language. Optional.") String title,
            @Schema(description = "The master template to base it on, from the list of templates; absent for a page "
                    + "that uses none.") String template) {
    }

    @PostMapping(BASE)
    @Operation(summary = "Create a page", description = "Creates a draft with starter content; visitors do not see it "
            + "until it is published. Set its content with `PATCH`. Needs `EDIT_PAGES`. Written to the site's audit "
            + "log as `page.saved`.")
    @ApiResponse(responseCode = "201", description = "Created; the page.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PageDetail.class)))
    @ApiResponse(responseCode = "400", description = "`page.unsafe-slug`, `page.reserved-slug`, "
            + "`page.unsafe-path`, `page.unsafe-master`, `request.unknown-field`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`page.already-exists`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`page.missing-master`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = NO_RENDER, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> create(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                    @RequestBody CreateBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode),
                () -> ResponseEntity.status(HttpStatus.CREATED).body(operations.create(caller, siteId, body.slug(),
                        body.path(), body.title(), body.template(), mode)));
    }

    @GetMapping(BASE + "/{slug}")
    @Operation(summary = "Read a page", description = "The page's sources and settings, what the quality checks find "
            + "in it, and the `fingerprint` an edit needs. While a change of the page waits for approval, this is "
            + "that change. Needs `EDIT_PAGES`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The page.")
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PageDetail read(@Parameter(description = SITE_ID) @PathVariable String siteId,
                           @Parameter(description = SLUG) @PathVariable String slug, Authentication authentication) {
        return operations.get(caller(authentication), siteId, slug);
    }

    /** The documented shape of an edit. */
    @Schema(name = "PageEditDoc", description = "A change to a page. An absent field keeps its value. In an object of "
            + "languages or parameters, a name not listed stays, `null` removes a name, and `null` for the whole "
            + "object empties it.")
    public record EditDoc(
            @Schema(description = "The `fingerprint` read with the page.",
                    requiredMode = Schema.RequiredMode.REQUIRED) String fingerprint,
            @Schema(description = "Its public path; `null` for `/` and the id. Changing it on a published page moves "
                    + "the page: the old address stops answering.", nullable = true) String path,
            @Schema(description = "Paths for single languages, by language code.", nullable = true,
                    extensions = @Extension(properties =
                    @ExtensionProperty(name = ApiDescriptionConfig.NULL_VALUES, value = "true")))
            Map<String, String> localizedPaths,
            @Schema(description = "The languages it is offered in, each one of the site's, as the site has it "
                    + "(`es-MX`) or by its code alone (`es`); `null` or empty for the site's default language only.",
                    nullable = true) List<String> locales,
            @Schema(description = "Title, by language code.", nullable = true,
                    extensions = @Extension(properties =
                    @ExtensionProperty(name = ApiDescriptionConfig.NULL_VALUES, value = "true")))
            Map<String, String> title,
            @Schema(description = "Description for search engines, by language code.", nullable = true,
                    extensions = @Extension(properties =
                    @ExtensionProperty(name = ApiDescriptionConfig.NULL_VALUES, value = "true")))
            Map<String, String> description,
            @Schema(description = "The key of the menu entry to mark as current; `null` for none.", nullable = true)
            String activeNav,
            @Schema(description = "The master template; `null` for `_master`.", nullable = true) String template,
            @Schema(description = "The author shown to readers and search engines; `null` for none.",
                    nullable = true) String author,
            @Schema(description = "Its publication date, `yyyy-MM-dd`; `null` for none.", nullable = true)
            String publishedOn,
            @Schema(description = "A canonical address that replaces the computed one; `null` for the computed one.",
                    nullable = true) String canonical,
            @Schema(description = "A `Cache-Control` value that replaces the server's default; `null` for the "
                    + "default.", nullable = true) String cacheControl,
            @Schema(description = "Ask search engines not to index it.") Boolean noindex,
            @Schema(description = "Ask search engines not to show an extract of it.") Boolean nosnippet,
            @Schema(description = "While the page is not published, answer `410 Gone` at its address instead of "
                    + "`404`: it will not come back. It has no effect on a published page, so unpublish the page too.")
            Boolean gone,
            @Schema(description = "Its template parameters.", nullable = true, extensions = @Extension(properties =
                    @ExtensionProperty(name = ApiDescriptionConfig.NULL_VALUES, value = "true")))
            Map<String, String> params,
            @Schema(description = "The page's HTML source; an empty text empties it.") String html,
            @Schema(description = "The template logic that goes with it; `null` for none.", nullable = true)
            String thxml) {
    }

    @PatchMapping(BASE + "/{slug}")
    @Operation(summary = "Edit a page", description = "Changes the page's sources or settings. The page stays a draft "
            + "or published, as it was; an edit of a published page is seen by visitors at once, unless `outcome` is "
            + "`saved-as-revision`, when it waits for approval. When the page was read with `editing` = `revision` "
            + "and `savesAsRevision` = false, the edit writes that pending change together with yours to the page "
            + "itself and ends its review, also when an approver had sent it back. Needs `EDIT_PAGES`, which covers "
            + "everything about a page: on a site without review it may change the `path` or the `locales` of a "
            + "published page, and so move or take away an address visitors use. Written to the site's audit log as "
            + "`page.saved` or `page.revision.submitted`, and as `page.revision.published` too when a pending change "
            + "was published with it. A request body is at most 1 MiB unless the server is set otherwise.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            content = @Content(schema = @Schema(implementation = EditDoc.class))))
    @ApiResponse(responseCode = "200", description = "What was done, and the page. In a dry run, the page as it would "
            + "be, without a `fingerprint`.")
    @ApiResponse(responseCode = "400", description = "`page.fingerprint-required`, `page.invalid-locale`, `page.invalid-date`, `page.invalid-param`, "
            + "`page.unsafe-path`, `page.unsafe-master`, `request.unknown-field`, "
            + "`request.invalid-field` (a null `html` or switch too).",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`page.changed`: someone changed the page since; read it again. "
            + "`page.path-collision`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`page.missing-master`, or " + BLOCKED, content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = NO_RENDER, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public Saved edit(@Parameter(description = SITE_ID) @PathVariable String siteId,
                      @Parameter(description = SLUG) @PathVariable String slug, @RequestBody PatchBody body,
                      @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                      Authentication authentication) {
        Caller caller = caller(authentication);
        operations.requireEditor(caller, siteId);
        JsonPatch patch = JsonPatch.of(body, FIELDS).notNull("html", "noindex", "nosnippet",
                "gone");
        PageEdit change = new PageEdit(patch.text("path"), patch.textMap("localizedPaths"), patch.texts("locales"),
                patch.textMap("title"), patch.textMap("description"), patch.text("activeNav"),
                patch.text("template"), patch.text("author"), patch.text("publishedOn"), patch.text("canonical"),
                patch.text("cacheControl"), patch.bool("noindex"), patch.bool("nosnippet"), patch.bool("gone"),
                patch.textMap("params"), patch.text("html"), patch.text("thxml"));
        return operations.edit(caller, siteId, slug, change, patch.text("fingerprint").or(null), Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{slug}")
    @Operation(summary = "Delete a page", description = "Deletes the page and its sources. **Irreversible** except by "
            + "restoring a backup. Refused while review work is pending. Needs `EDIT_PAGES`; for a published page "
            + "also `DISABLE_PAGES`, and `APPROVE_PAGES` on a site that reviews its pages. Unpublishing it first needs "
            + "`DISABLE_PAGES` only, on any site, and a draft is deleted with `EDIT_PAGES`. Written to the site's "
            + "audit log as `page.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; the page as it was.")
    @ApiResponse(responseCode = "403", description = "`page.published`, or a missing permission.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`page.review-pending`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public PageSummary delete(@Parameter(description = SITE_ID) @PathVariable String siteId,
                              @Parameter(description = SLUG) @PathVariable String slug,
                              @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                              Authentication authentication) {
        return operations.delete(caller(authentication), siteId, slug, Mode.of(dryRun));
    }

    /** A new id. */
    @StrictBody
    @Schema(name = "PageRenameBody", description = "A page's new id.")
    public record RenameBody(@Schema(description = "The new id, under the rules of a new page's.",
            requiredMode = Schema.RequiredMode.REQUIRED) String to) {
    }

    @PostMapping(BASE + "/{slug}/rename")
    @Operation(summary = "Change a page's id", description = "The path follows when it was `/` and the id; the old "
            + "address then stops answering. Links written as `${urls['old-id']}` in other pages have to be changed. "
            + "Refused while review work is pending. Needs `EDIT_PAGES`; when it moves a published address also "
            + "`DISABLE_PAGES`, and `APPROVE_PAGES` on a site that reviews its pages. Written to the site's audit "
            + "log as `page.deleted` and `page.saved`.")
    @ApiResponse(responseCode = "200", description = "The page under its new id.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PageSummary.class)))
    @ApiResponse(responseCode = "400", description = "`page.unsafe-slug`, `page.reserved-slug`, "
            + "`request.unknown-field`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`page.published`, or a missing permission.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`page.already-exists`, `page.review-pending`, "
            + "`page.path-collision`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`page.missing-master`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> rename(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                    @Parameter(description = SLUG) @PathVariable String slug,
                                    @RequestBody RenameBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode),
                () -> ResponseEntity.ok(operations.rename(caller, siteId, slug, body.to(), mode)));
    }

    @PostMapping(BASE + "/{slug}/publish")
    @Operation(summary = "Publish a page", description = "Makes a draft reachable to visitors at once. A published "
            + "page stays as it is; a pending change of it is published by approving it. Needs `DISABLE_PAGES`, and "
            + "`APPROVE_PAGES` on a site that reviews its pages. Written to the site's audit log as "
            + "`page.published`.")
    @ApiResponse(responseCode = "200", description = "The page.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PageSummary.class)))
    @ApiResponse(responseCode = "403", description = "`page.needs-approval`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`page.path-collision`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = BLOCKED, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = NO_RENDER, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> publish(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = SLUG) @PathVariable String slug,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key", required = false) String key,
            Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(null, mode),
                () -> ResponseEntity.ok(operations.publish(caller, siteId, slug, mode)));
    }

    @PostMapping(BASE + "/{slug}/unpublish")
    @Operation(summary = "Take a page off the site", description = "Its address stops answering at once; the page is "
            + "kept as a draft. Needs `DISABLE_PAGES`. Written to the site's audit log as `page.unpublished`.")
    @ApiResponse(responseCode = "200", description = "The page.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PageSummary.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> unpublish(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = SLUG) @PathVariable String slug,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key", required = false) String key,
            Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(null, mode),
                () -> ResponseEntity.ok(operations.unpublish(caller, siteId, slug, mode)));
    }

    @PostMapping(BASE + "/{slug}/submit")
    @Operation(summary = "Send a page to review", description = "Asks for a draft's first publication, or sends a "
            + "change that was sent back to review again. Only on a site that reviews its pages. It has no dry run. "
            + "Needs `EDIT_PAGES`. Written to the site's audit log as `page.review.submitted` or "
            + "`page.revision.submitted`.")
    @ApiResponse(responseCode = "200", description = "The page.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PageSummary.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`page.not-reviewed`, `page.nothing-to-review`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> submit(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = SLUG) @PathVariable String slug,
            @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key", required = false) String key,
            Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        return once(caller, request, key, new ApiSitesController.Echo(null, Mode.APPLY),
                () -> ResponseEntity.ok(operations.submit(caller, siteId, slug)));
    }

    @PostMapping(BASE + "/{slug}/withdraw")
    @Operation(summary = "Take a page out of review", description = "**A pending change of a published page is "
            + "discarded for good**, whoever made it; the published page stays as it is. A draft stays a draft with "
            + "its content. It has no dry run. Needs `EDIT_PAGES`. Written to the site's audit log as "
            + "`page.revision.discarded` or `page.review.withdrawn`.")
    @ApiResponse(responseCode = "200", description = "The page.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PageSummary.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> withdraw(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = SLUG) @PathVariable String slug,
            @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key", required = false) String key,
            Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        return once(caller, request, key, new ApiSitesController.Echo(null, Mode.APPLY),
                () -> ResponseEntity.ok(operations.withdraw(caller, siteId, slug)));
    }

    @PostMapping(BASE + "/{slug}/reseed")
    @Operation(summary = "Refresh a page from its master template", description = "Copies the master template's head, "
            + "header, footer and scripts into the page's HTML again and leaves its content alone; saved as an edit "
            + "is. For a page with template logic, visitors see no difference: they always get the master's. It has "
            + "no dry run. Needs `EDIT_PAGES`. Written to the site's audit log as `page.saved` or "
            + "`page.revision.submitted`.")
    @ApiResponse(responseCode = "200", description = "What was done, and the page.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = Saved.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`page.missing-master`, or " + BLOCKED, content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = NO_RENDER, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> reseed(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = SLUG) @PathVariable String slug,
            @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key", required = false) String key,
            Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        return once(caller, request, key, new ApiSitesController.Echo(null, Mode.APPLY),
                () -> ResponseEntity.ok(operations.reseedAndRead(caller, siteId, slug)));
    }

    /** What to preview. */
    @StrictBody
    @Schema(name = "PagePreviewBody", description = "What to render in place of the page's own sources; every field "
            + "is optional.")
    public record PreviewBody(
            @Schema(description = "HTML source to render instead of the page's.") String html,
            @Schema(description = "Template logic to render with it; empty for none, absent for the page's.")
            String thxml,
            @Schema(description = "The language to render in, one of the page's `locales` or its code alone; the "
                    + "page's main language when absent.")
            String locale) {
    }

    @PostMapping(BASE + "/{slug}/preview")
    @Operation(summary = "Render a page without publishing it", description = "Renders the page as its editor sees "
            + "it, or the sources sent, with the site's templates and the page's settings. Send `{}` for the page as "
            + "it is. Needs `EDIT_PAGES`; `APPROVE_PAGES` is enough when no source is sent. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The rendered document, as text.")
    @ApiResponse(responseCode = "400", description = "`page.invalid-locale`, `request.unknown-field`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`page.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`page.render-failed`; `reason` is what the template engine "
            + "says of the page's source, with the line and column where it knows them.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = NO_RENDER, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public Preview preview(@Parameter(description = SITE_ID) @PathVariable String siteId,
                           @Parameter(description = SLUG) @PathVariable String slug, @RequestBody PreviewBody body,
                           Authentication authentication) {
        return operations.preview(caller(authentication), siteId, slug, body.html(), body.thxml(), body.locale());
    }

    private ResponseEntity<?> once(Caller.Token caller, HttpServletRequest request, String key,
                                   ApiSitesController.Echo echo, Supplier<ResponseEntity<?>> call) {
        return idempotency.run(caller.principal().tokenId(), request.getMethod(), RequestPaths.normalized(request),
                key, echo, call);
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
