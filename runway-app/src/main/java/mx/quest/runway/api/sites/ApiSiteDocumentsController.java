package mx.quest.runway.api.sites;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.api.StrictBody;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.content.DocumentOperations;
import mx.quest.runway.ops.content.DocumentOperations.DocumentView;
import org.springframework.core.io.Resource;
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
 * A site's documents in the admin API: an adapter over {@link DocumentOperations}, which checks the caller and writes
 * the site's audit log. Site tokens only.
 */
@RestController
@Tag(name = "Site documents", description = "The files a site offers for download under `/static/doc/`. A document "
        + "can be withheld without deleting it, and is named by the `name` the list gives. Every call needs `MANAGE_DOCUMENTS`.")
public class ApiSiteDocumentsController {

    private static final String SITE_ID = ApiSitePagesController.SITE_ID;
    private static final String NAME = "The document's `name`, as the list gives it.";
    private static final String BASE = ApiPaths.SITES + "/{siteId}/documents";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final DocumentOperations operations;
    private final SiteUploads uploads;

    public ApiSiteDocumentsController(DocumentOperations operations, SiteUploads uploads) {
        this.operations = operations;
        this.uploads = uploads;
    }

    @GetMapping(BASE)
    @Operation(summary = "List the site's documents", description = "By name, withheld ones included. Needs "
            + "`MANAGE_DOCUMENTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of documents.")
    public ApiPage<DocumentView> list(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(ApiAccess.operationCaller(authentication), siteId), DocumentView::name,
                limit, cursor);
    }

    @GetMapping(value = BASE + "/content", produces = "application/octet-stream")
    @Operation(summary = "Download a document", description = "The document's bytes, a withheld one's too. Needs "
            + "`MANAGE_DOCUMENTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The document.", content = @Content(
            mediaType = "application/octet-stream", schema = @Schema(type = "string", format = "binary")))
    @ApiResponse(responseCode = "404", description = "`document.not-found`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Resource> content(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = NAME) @RequestParam String name, Authentication authentication) {
        return SiteUploads.download(operations.content(ApiAccess.operationCaller(authentication), siteId, name));
    }

    /** A document to store. */
    @StrictBody
    @Schema(name = "SiteDocumentBody", description = "A document to store.")
    public record DocumentBody(
            @Schema(description = "Its file name, at most 220 characters. Characters that do not belong in an "
                    + "address are replaced; the answer has the name it got.", requiredMode = Schema.RequiredMode.REQUIRED) String name,
            @Schema(description = "The completed upload of kind `document` that holds it, from "
                    + "`POST /__api/v1/sites/{siteId}/uploads`.", requiredMode = Schema.RequiredMode.REQUIRED)
            String uploadId,
            @Schema(description = "Whether a document of that name may be overwritten; `false` when absent.")
            Boolean replace) {
    }

    @PostMapping(BASE)
    @Operation(summary = "Store a document", description = "Visitors can download it at once, unless one of that "
            + "name was withheld, which stays so. The upload is deleted once stored. Needs `MANAGE_DOCUMENTS`. "
            + "Written to the site's audit log as `document.uploaded`.")
    @ApiResponse(responseCode = "201", description = "Stored; the document.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = DocumentView.class)))
    @ApiResponse(responseCode = "400", description = "`document.invalid-name`, `upload.wrong-kind`, "
            + "`request.one-source`, `request.unknown-field`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`document.already-exists`, `document.is-folder`, "
            + "`document.not-writable`, `document.over-storage-limit`, `upload.not-complete`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`document.too-large`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> store(
            @Parameter(description = SITE_ID) @PathVariable String siteId, @RequestBody DocumentBody body,
            @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            @Parameter(description = ApiSitesController.KEY) @RequestHeader(name = "Idempotency-Key", required = false)
            String key, Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = ApiAccess.operationCaller(authentication);
        operations.check(caller, siteId);
        Mode mode = Mode.of(dryRun);
        return uploads.store(caller, siteId, request, key, body, mode, body.uploadId(), "document", null, null,
                file -> ResponseEntity.status(HttpStatus.CREATED).body(operations.upload(caller, siteId, body.name(),
                        file, Boolean.TRUE.equals(body.replace()), mode)));
    }

    /** The documented shape of a change. */
    @Schema(name = "SiteDocumentEditDoc", description = "Whether a document is withheld.")
    public record EditDoc(@Schema(description = "`true` to withhold it from visitors, `false` to offer it.",
            requiredMode = Schema.RequiredMode.REQUIRED) Boolean disabled) {
    }

    @PatchMapping(BASE)
    @Operation(summary = "Withhold a document or offer it again", description = "A withheld document answers 404 to "
            + "visitors at once; its file is kept. A copy a browser or proxy already has is not recalled. Needs "
            + "`MANAGE_DOCUMENTS`. Written to the site's audit log as `document.disabled` or `document.enabled`.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(schema = @Schema(implementation = EditDoc.class))))
    @ApiResponse(responseCode = "200", description = "The document.")
    @ApiResponse(responseCode = "400", description = "`request.unknown-field`, `request.invalid-field`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`document.not-found`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public DocumentView edit(@Parameter(description = SITE_ID) @PathVariable String siteId,
                             @Parameter(description = NAME) @RequestParam String name, @RequestBody PatchBody body,
                             @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                             Authentication authentication) {
        Caller caller = ApiAccess.operationCaller(authentication);
        operations.check(caller, siteId);
        Patch<Boolean> disabled = JsonPatch.of(body, "disabled").notNull("disabled").bool("disabled");
        if (!disabled.set()) {
            throw new OperationException(OperationException.Kind.INVALID, "request.invalid-field",
                    "Send `disabled`: true or false.", "disabled", java.util.Map.of());
        }
        return operations.setDisabled(caller, siteId, name, disabled.value(), Mode.of(dryRun));
    }

    @DeleteMapping(BASE)
    @Operation(summary = "Delete a document", description = "**Irreversible** except by restoring a backup. Needs "
            + "`MANAGE_DOCUMENTS`. Written to the site's audit log as `document.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; what it was.")
    @ApiResponse(responseCode = "404", description = "`document.not-found`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public DocumentView delete(@Parameter(description = SITE_ID) @PathVariable String siteId,
                               @Parameter(description = NAME) @RequestParam String name,
                               @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                               Authentication authentication) {
        return operations.delete(ApiAccess.operationCaller(authentication), siteId, name, Mode.of(dryRun));
    }
}
