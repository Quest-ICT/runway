package mx.quest.runway.api.sites;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.StrictBody;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.content.FileOperations;
import mx.quest.runway.ops.content.FileOperations.FileEntry;
import mx.quest.runway.ops.content.FileOperations.Storage;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A site's static files in the admin API: an adapter over {@link FileOperations}, which checks the caller and writes
 * the site's audit log. Site tokens only.
 */
@RestController
@Tag(name = "Site files", description = "The styles, scripts, images and other files a site's pages load from "
        + "`/static/`. Whoever may store them decides what the browsers of the site's visitors run. A change shows "
        + "at once and without review, whatever the site's editorial level. A path is given "
        + "relative to the static folder, as in `img/logo.png`. The `doc` folder holds the site's documents, which "
        + "have calls of their own. Every call needs `CONFIGURE_SITE`.")
public class ApiSiteFilesController {

    private static final String SITE_ID = ApiSitePagesController.SITE_ID;
    private static final String BASE = ApiPaths.SITES + "/{siteId}/files";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final FileOperations operations;
    private final SiteUploads uploads;

    public ApiSiteFilesController(FileOperations operations, SiteUploads uploads) {
        this.operations = operations;
        this.uploads = uploads;
    }

    @GetMapping(BASE)
    @Operation(summary = "List a folder", description = "The files and folders directly inside one folder: folders "
            + "first, each kind by name. Needs `CONFIGURE_SITE`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of the folder.")
    @ApiResponse(responseCode = "400", description = "`file.invalid-path`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`file.not-found`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<FileEntry> list(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "The folder's path; the static folder itself when absent.")
            @RequestParam(required = false) String folder,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(ApiAccess.operationCaller(authentication), siteId, folder), FileEntry::path,
                limit, cursor);
    }

    @GetMapping(ApiPaths.SITES + "/{siteId}/storage")
    @Operation(summary = "Read the site's storage", description = "What the site's files and documents use, their "
            + "limit, and what an upload may be. Needs `CONFIGURE_SITE`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The storage.")
    public Storage storage(@Parameter(description = SITE_ID) @PathVariable String siteId, Authentication authentication) {
        return operations.storage(ApiAccess.operationCaller(authentication), siteId);
    }

    @GetMapping(value = BASE + "/content", produces = "application/octet-stream")
    @Operation(summary = "Download a file", description = "The file's bytes, always as `application/octet-stream`. "
            + "Needs `CONFIGURE_SITE`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The file.", content = @Content(
            mediaType = "application/octet-stream", schema = @Schema(type = "string", format = "binary")))
    @ApiResponse(responseCode = "400", description = "`file.invalid-path`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`file.not-found`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`file.documents-folder`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Resource> content(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "The file's path.") @RequestParam String path, Authentication authentication) {
        return SiteUploads.download(operations.content(ApiAccess.operationCaller(authentication), siteId, path));
    }

    /** A file to store. */
    @StrictBody
    @Schema(name = "SiteFileBody", description = "A file to store: give its bytes as an `uploadId` or as `text`, "
            + "not both.")
    public record FileBody(
            @Schema(description = "The folder to put it in, created when it does not exist (each new part named as a "
                    + "new folder is, at most 8 deep, spaces around it dropped); the static folder itself when absent. "
                    + "The answer has the path used.") String folder,
            @Schema(description = "Its name, such as `logo.png`, at most 220 characters. Characters that do not belong in an address are "
                    + "replaced; the answer has the name it got.", requiredMode = Schema.RequiredMode.REQUIRED)
            String name,
            @Schema(description = "The completed upload of kind `static-file` that holds it, from "
                    + "`POST /__api/v1/sites/{siteId}/uploads`.") String uploadId,
            @Schema(description = "The content of a small text file, such as a style sheet; stored as UTF-8.")
            String text,
            @Schema(description = "Whether a file of that name may be overwritten; `false` when absent.")
            Boolean replace) {
    }

    @PostMapping(BASE)
    @Operation(summary = "Store a file", description = "Visitors can load it at once; a browser that has an older "
            + "copy may keep using it for a while. The upload is deleted once stored. Needs `CONFIGURE_SITE`. "
            + "Written to the site's audit log as `static.uploaded`.")
    @ApiResponse(responseCode = "201", description = "Stored; the file.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = FileEntry.class)))
    @ApiResponse(responseCode = "400", description = "`file.invalid-name`, `file.invalid-path`, "
            + "`file.too-deep`, `upload.wrong-kind`, `request.one-source`, `request.unknown-field`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`file.already-exists`, `file.is-folder`, "
            + "`file.documents-folder`, `file.not-writable`, `file.over-storage-limit`, `upload.not-complete`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`file.type-not-allowed`, `file.too-large`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> store(
            @Parameter(description = SITE_ID) @PathVariable String siteId, @RequestBody FileBody body,
            @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            @Parameter(description = ApiSitesController.KEY) @RequestHeader(name = "Idempotency-Key", required = false)
            String key, Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = ApiAccess.operationCaller(authentication);
        operations.check(caller, siteId);
        Mode mode = Mode.of(dryRun);
        byte[] text = body.text() == null ? null : body.text().getBytes(StandardCharsets.UTF_8);
        return uploads.store(caller, siteId, request, key, body, mode, body.uploadId(), "static-file", text, "text",
                file -> ResponseEntity.status(HttpStatus.CREATED).body(operations.upload(caller, siteId, body.folder(),
                        body.name(), file, Boolean.TRUE.equals(body.replace()), mode)));
    }

    /** A new folder. */
    @StrictBody
    @Schema(name = "SiteFolderBody", description = "A new folder.")
    public record FolderBody(
            @Schema(description = "The folder to make it in; the static folder itself when absent.") String folder,
            @Schema(description = "Its name: 1 to 64 letters, digits, `.`, `_` or `-`, not starting with a dot.",
                    requiredMode = Schema.RequiredMode.REQUIRED) String name) {
    }

    @PostMapping(BASE + "/folders")
    @Operation(summary = "Create a folder", description = "A folder that exists already is left as it is, and nothing is "
            + "logged. Storing a file creates its folder too. It has no dry run. Needs `CONFIGURE_SITE`. Written to "
            + "the site's audit log as `static.folder-created`.")
    @ApiResponse(responseCode = "201", description = "The folder.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = FileEntry.class)))
    @ApiResponse(responseCode = "400", description = "`file.invalid-folder-name`, `file.invalid-path`, "
            + "`file.too-deep`, `request.unknown-field`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`file.already-exists` (a file has that name), "
            + "`file.documents-folder`, `file.not-writable`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> createFolder(
            @Parameter(description = SITE_ID) @PathVariable String siteId, @RequestBody FolderBody body,
            @Parameter(description = ApiSitesController.KEY) @RequestHeader(name = "Idempotency-Key", required = false)
            String key, Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = ApiAccess.operationCaller(authentication);
        return uploads.once(caller, request, key, body, () -> ResponseEntity.status(HttpStatus.CREATED)
                .body(operations.createFolder(caller, siteId, body.folder(), body.name())));
    }

    @DeleteMapping(BASE)
    @Operation(summary = "Delete a file or an empty folder", description = "**Irreversible** except by restoring a "
            + "backup. Pages that use the file are not checked. Needs `CONFIGURE_SITE`. Written to the site's audit "
            + "log as `static.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; what it was.")
    @ApiResponse(responseCode = "400", description = "`file.invalid-path`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`file.not-found`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`file.folder-not-empty`, `file.documents-folder`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public FileEntry delete(@Parameter(description = SITE_ID) @PathVariable String siteId,
                            @Parameter(description = "The path of the file or folder.") @RequestParam String path,
                            @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                            Authentication authentication) {
        return operations.delete(ApiAccess.operationCaller(authentication), siteId, path, Mode.of(dryRun));
    }
}
