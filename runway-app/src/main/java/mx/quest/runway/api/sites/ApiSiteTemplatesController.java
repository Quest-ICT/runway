package mx.quest.runway.api.sites;

import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.api.upload.UploadService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.sites.SiteTemplateOperations;
import mx.quest.runway.ops.sites.SiteTemplateOperations.FileView;
import mx.quest.runway.ops.sites.SiteTemplateOperations.TemplateView;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Site templates in the admin API: an adapter over {@link SiteTemplateOperations}. Every
 * call needs {@code MANAGE_STYLES}.
 */
@RestController
@Tag(name = "Site templates", description = "The starting points a new site is born from, and the files inside "
        + "each. A change affects sites created afterwards only. Every call needs `MANAGE_STYLES`.")
public class ApiSiteTemplatesController {

    private static final String BASE = ApiPaths.APP + "/site-templates";
    private static final String ID = "The template's id; `default` is the built-in one.";
    private static final String FILE = "The file's name, as the template lists it (such as `_master.html`).";
    private static final String DRY_RUN = ApiSitesController.DRY_RUN;
    private static final String KEY = ApiSitesController.KEY;
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final SiteTemplateOperations operations;
    private final UploadService uploads;
    private final IdempotencyService idempotency;

    public ApiSiteTemplatesController(SiteTemplateOperations operations, UploadService uploads,
                                      IdempotencyService idempotency) {
        this.operations = operations;
        this.uploads = uploads;
        this.idempotency = idempotency;
    }

    @GetMapping(BASE)
    @Operation(summary = "List site templates", description = "Lists every template. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of templates (without their files).")
    public ApiPage<TemplateView> list(
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(caller(authentication)), TemplateView::id, limit, cursor);
    }

    @GetMapping(BASE + "/{id}")
    @Operation(summary = "Read a site template", description = "Returns the template with its files and whether each "
            + "differs from the platform default. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The template.")
    @ApiResponse(responseCode = "404", description = "`site-template.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public TemplateView read(@Parameter(description = ID) @PathVariable String id, Authentication authentication) {
        return operations.get(caller(authentication), id);
    }

    @GetMapping(BASE + "/{id}/files")
    @Operation(summary = "List a template's files", description = "Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The files.")
    public List<FileView> files(@Parameter(description = ID) @PathVariable String id, Authentication authentication) {
        return operations.get(caller(authentication), id).files();
    }

    /** A new template. */
    @Schema(name = "SiteTemplateCreateBody", description = "A new site template.")
    public record CreateBody(
            @Schema(description = "The id: lowercase letters, digits and '-'; cannot be changed.") String id,
            @Schema(description = "The display name; the id when absent.") String name,
            @Schema(description = "What the template is for.") String description,
            @Schema(description = "The template whose files to copy; the platform default when absent.")
            String copyFrom) {
    }

    @PostMapping(BASE)
    @Operation(summary = "Create a site template", description = "Creates a template with a copy of another's files. "
            + "Written to the activity log as `site-template.created`.")
    @ApiResponse(responseCode = "201", description = "Created.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = TemplateView.class)))
    @ApiResponse(responseCode = "409", description = "`site-template.exists`, `site-template.reserved-id`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`site-template.no-source`: `copyFrom` names no template.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> create(@RequestBody CreateBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request), key,
                new ApiSitesController.Echo(body, mode), () -> ResponseEntity.status(HttpStatus.CREATED).body(
                        operations.create(caller, body.id(), body.name(), body.description(), body.copyFrom(),
                                mode)));
    }

    /** An archive to import. */
    @Schema(description = "A template archive to import, sent beforehand as an upload of kind `site-template`.")
    public record ImportBody(
            @Schema(description = "The new template's id.") String id,
            @Schema(description = "The display name; the id when absent.") String name,
            @Schema(description = "What the template is for.") String description,
            @Schema(description = "The completed upload holding the archive (from `POST /__api/v1/app/uploads`).")
            String uploadId) {
    }

    @PostMapping(BASE + "/import")
    @Operation(summary = "Import a site template", description = "Creates a template from an archive exported by "
            + "`GET …/site-templates/{id}/export` and sent as an upload of kind `site-template`. The upload is "
            + "deleted once imported. Written to the activity log as `site-template.imported`.")
    @ApiResponse(responseCode = "201", description = "Imported.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = TemplateView.class)))
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`upload.not-complete`: complete the upload, then retry (the same "
            + "`Idempotency-Key` works); `site-template.exists`, `site-template.reserved-id`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`site-template.bad-archive`, `site-template.missing-files`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> importZip(@RequestBody ImportBody body,
                                       @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                       Boolean dryRun,
                                       @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                               required = false) String key,
                                       Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request), key,
                new ApiSitesController.Echo(body, mode), () -> {
                    Path file = IdempotencyService.notStored(() -> uploads.consume(caller.principal().tokenId(),
                            "platform", null, body.uploadId(), "site-template"));
                    byte[] zip;
                    try {
                        zip = Files.readAllBytes(file);
                    } catch (IOException e) {
                        throw new UncheckedIOException("cannot read an upload", e);
                    }
                    TemplateView imported = operations.importZip(caller, body.id(), body.name(), body.description(),
                            zip, mode);
                    if (mode.applies()) {
                        uploads.delete(body.uploadId());
                    }
                    return ResponseEntity.status(HttpStatus.CREATED).body(imported);
                });
    }

    /** The documented shape of a details change. */
    @Schema(description = "A change to a template's name and description. An absent field keeps its value.")
    public record DetailsDoc(@Schema(description = "The display name.") String name,
                             @Schema(description = "What the template is for.") String description) {
    }

    @PatchMapping(BASE + "/{id}")
    @Operation(summary = "Rename a site template", description = "Changes the name and description; the id never "
            + "changes, and the built-in template keeps its name. Written to the activity log as "
            + "`site-template.renamed`.", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            content = @Content(schema = @Schema(implementation = DetailsDoc.class))))
    @ApiResponse(responseCode = "200", description = "The template as changed.")
    public TemplateView details(@Parameter(description = ID) @PathVariable String id, @RequestBody PatchBody body,
                                @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                Authentication authentication) {
        JsonPatch patch = JsonPatch.of(body, "name", "description");
        return operations.updateDetails(caller(authentication), id, patch.text("name"), patch.text("description"),
                Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}")
    @Operation(summary = "Delete a site template", description = "Deletes a template; sites born from it keep their "
            + "files. The built-in template cannot be deleted. **Irreversible** unless exported first. Written to the "
            + "activity log as `site-template.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; the template as it was.")
    @ApiResponse(responseCode = "409", description = "`site-template.default-undeletable`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public TemplateView delete(@Parameter(description = ID) @PathVariable String id,
                               @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                               Authentication authentication) {
        return operations.delete(caller(authentication), id, Mode.of(dryRun));
    }

    @GetMapping(value = BASE + "/{id}/export", produces = "application/zip")
    @Operation(summary = "Export a site template", description = "Returns the template as a zip archive that "
            + "`…/import` accepts on any Runway server. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The archive.", content = @Content(
            mediaType = "application/zip"))
    public ResponseEntity<byte[]> export(@Parameter(description = ID) @PathVariable String id,
                                         Authentication authentication) {
        byte[] zip = operations.exportZip(caller(authentication), id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentDisposition(ContentDisposition.attachment().filename("site-template-" + id + ".zip")
                .build());
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip")).headers(headers).body(zip);
    }

    /** A file's text. */
    @Schema(description = "A template file's text.")
    public record FileContent(@Schema(description = "The file's name.") String name,
                              @Schema(description = "Its text.") String content,
                              @Schema(description = "It differs from the platform default.") Boolean overridden) {
    }

    @GetMapping(BASE + "/{id}/files/{name}")
    @Operation(summary = "Read a template file", description = "Returns the file's text: the template's own, or the "
            + "platform default when it has none. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The file.")
    @ApiResponse(responseCode = "404", description = "`site-template.not-found`, `site-template.no-such-file`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public FileContent readFile(@Parameter(description = ID) @PathVariable String id,
                                @Parameter(description = FILE) @PathVariable String name,
                                Authentication authentication) {
        Caller.Token caller = caller(authentication);
        String content = operations.readFile(caller, id, name);
        boolean overridden = operations.get(caller, id).files().stream()
                .anyMatch(f -> f.name().equals(name) && f.overridden());
        return new FileContent(name, content, overridden);
    }

    @PutMapping(BASE + "/{id}/files/{name}")
    @Operation(summary = "Replace a template file", description = "Replaces the file's text (send `content`). Sites "
            + "created afterwards get it. Written to the activity log as `site-template.file-saved`.")
    @ApiResponse(responseCode = "200", description = "Saved.")
    public FileView saveFile(@Parameter(description = ID) @PathVariable String id,
                             @Parameter(description = FILE) @PathVariable String name,
                             @RequestBody FileContent body,
                             @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                             Authentication authentication) {
        return operations.saveFile(caller(authentication), id, name, body.content(), Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}/files/{name}")
    @Operation(summary = "Reset a template file", description = "Resets the file to the platform default. Written to "
            + "the activity log as `site-template.file-reset` when it changed anything.")
    @ApiResponse(responseCode = "200", description = "Reset.")
    public FileView resetFile(@Parameter(description = ID) @PathVariable String id,
                              @Parameter(description = FILE) @PathVariable String name,
                              @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                              Authentication authentication) {
        return operations.resetFile(caller(authentication), id, name, Mode.of(dryRun));
    }

    /** How many files a reset changed. */
    @Schema(description = "The outcome of a reset.")
    public record ResetResult(@Schema(description = "How many files were reset (in a dry run: would be).")
                              int reset) {
    }

    @PostMapping(BASE + "/{id}/reset")
    @Operation(summary = "Reset every file of a template", description = "Resets every file to the platform default. "
            + "Written to the activity log as `site-template.reset` when it changed anything.")
    @ApiResponse(responseCode = "200", description = "Reset.")
    public ResetResult resetAll(@Parameter(description = ID) @PathVariable String id,
                                @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                Authentication authentication) {
        return new ResetResult(operations.resetAll(caller(authentication), id, Mode.of(dryRun)));
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
