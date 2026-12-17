package mx.quest.runway.api.upload;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.authz.TokenPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Upload sessions, for both realms: open, send chunks, read progress, complete,
 * delete. Opening needs the permission of the operation that will consume the file; afterwards only the token that
 * opened it can see or use it.
 */
@RestController
@Tag(name = "Uploads", description = "Send a file in chunks, checked by size and SHA-256, for an operation to use by "
        + "its id. Open, PUT each chunk with Content-Range, complete, then pass the id to the operation.")
public class UploadController {

    /** The request to open a session. */
    @Schema(name = "OpenUpload", description = "What will be sent.")
    public record OpenUpload(
            @Schema(description = "What the file is. Platform: `backup`, `plugin`, `site-template`. Site: `backup`, "
                    + "`static-file`, `document`, `icon-svg`.", example = "backup", requiredMode =
                    Schema.RequiredMode.REQUIRED) String kind,
            @Schema(description = "The file's length in bytes. At most the kind's cap "
                    + "(`runway.api.max-upload-bytes.<kind>`).", example = "734003200",
                    requiredMode = Schema.RequiredMode.REQUIRED) long size,
            @Schema(description = "The file's SHA-256, 64 lower-case hex characters. Checked when the upload is "
                    + "completed.", requiredMode = Schema.RequiredMode.REQUIRED) String sha256) {
    }

    private final UploadService uploads;
    private final ApiAccess access;

    public UploadController(UploadService uploads, ApiAccess access) {
        this.uploads = uploads;
        this.access = access;
    }

    // --- platform ---

    @PostMapping(ApiPaths.APP + "/uploads")
    @Operation(summary = "Open a platform upload",
            description = "Opens an upload session for a file a platform operation will use: a `backup` (for a "
                    + "restore or a create-from-backup; needs RESTORE_SITES or CREATE_SITES), a `plugin` (needs "
                    + "MANAGE_PLUGINS) or a `site-template` (needs MANAGE_STYLES). Then send the file with PUT in "
                    + "chunks of at most 64 MiB and complete it. A session not used within 24 hours is deleted. At "
                    + "most 4 sessions may be open per token. An uploaded backup never appears among a site's "
                    + "stored backups.")
    @ApiResponse(responseCode = "201", description = "The session is open.")
    @ApiResponse(responseCode = "400", description = "`upload.invalid-kind`, `upload.invalid-size` or "
            + "`upload.invalid-sha256`.", content = @Content(mediaType = ApiProblem.MEDIA_TYPE,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`auth.forbidden`: the token lacks the kind's permission.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "413", description = "`upload.too-large`: over the kind's cap.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "429", description = "`upload.too-many-open`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "507", description = "`upload.no-space`: not enough free disk right now.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Upload> openPlatform(@org.springframework.web.bind.annotation.RequestBody OpenUpload body,
                                               Authentication authentication) {
        TokenPrincipal caller = ApiAccess.caller(authentication);
        access.requireAny(caller, platformPermission(body.kind()));
        Upload upload = uploads.open(caller.tokenId(), "platform", null, body.kind(), body.size(), body.sha256());
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Location", ApiPaths.APP + "/uploads/" + upload.id()).body(upload);
    }

    @PutMapping(value = ApiPaths.APP + "/uploads/{uploadId}", consumes = "application/octet-stream")
    @Operation(summary = "Send a chunk of a platform upload", description = CHUNK)
    @RequestBody(description = "The chunk's bytes.", content = @Content(mediaType = "application/octet-stream",
            schema = @Schema(type = "string", format = "binary")))
    @ApiResponse(responseCode = "200", description = "The chunk is stored; `received` shows every range so far.")
    @ApiResponse(responseCode = "400", description = "`upload.invalid-range` or `upload.short-chunk`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`upload.complete`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "413", description = "`upload.chunk-too-large`: over 64 MiB.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public Upload chunkPlatform(@Parameter(description = UPLOAD_ID) @PathVariable String uploadId,
                                @Parameter(description = RANGE) @RequestHeader("Content-Range") String range,
                                HttpServletRequest request, Authentication authentication) throws IOException {
        return uploads.write(ApiAccess.caller(authentication).tokenId(), "platform", null, uploadId, range,
                request.getInputStream());
    }

    @GetMapping(ApiPaths.APP + "/uploads/{uploadId}")
    @Operation(summary = "Read a platform upload's progress", description = READ)
    @ApiResponse(responseCode = "200", description = "The session.")
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public Upload readPlatform(@Parameter(description = UPLOAD_ID) @PathVariable String uploadId,
                               Authentication authentication) {
        return uploads.find(ApiAccess.caller(authentication).tokenId(), "platform", null, uploadId);
    }

    @PostMapping(ApiPaths.APP + "/uploads/{uploadId}/complete")
    @Operation(summary = "Complete a platform upload", description = COMPLETE)
    @ApiResponse(responseCode = "200", description = "Complete; pass the id to the operation.")
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`upload.incomplete`, with the `missing` ranges.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`upload.checksum-mismatch`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public Upload completePlatform(@Parameter(description = UPLOAD_ID) @PathVariable String uploadId,
                                   Authentication authentication) {
        return uploads.complete(ApiAccess.caller(authentication).tokenId(), "platform", null, uploadId);
    }

    @DeleteMapping(ApiPaths.APP + "/uploads/{uploadId}")
    @Operation(summary = "Delete a platform upload", description = DELETE)
    @ApiResponse(responseCode = "204", description = "Deleted.")
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Void> deletePlatform(@Parameter(description = UPLOAD_ID) @PathVariable String uploadId,
                                               Authentication authentication) {
        uploads.find(ApiAccess.caller(authentication).tokenId(), "platform", null, uploadId);
        uploads.delete(uploadId);
        return ResponseEntity.noContent().build();
    }

    // --- site ---

    @PostMapping(ApiPaths.SITES + "/{siteId}/uploads")
    @Operation(summary = "Open a site upload",
            description = "Opens an upload session for a file one of this site's operations will use: a `backup` "
                    + "(for the site's restore; needs RESTORE_SITE), a `static-file` (needs CONFIGURE_SITE), a "
                    + "`document` (needs MANAGE_DOCUMENTS) or an `icon-svg` (needs CONFIGURE_SITE). Then send the "
                    + "file with PUT in chunks of at most 64 MiB and complete it. A session not used within 24 "
                    + "hours is deleted. At most 4 sessions may be open per token.")
    @ApiResponse(responseCode = "201", description = "The session is open.")
    @ApiResponse(responseCode = "400", description = "`upload.invalid-kind`, `upload.invalid-size` or "
            + "`upload.invalid-sha256`.", content = @Content(mediaType = ApiProblem.MEDIA_TYPE,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`auth.forbidden`: the token lacks the kind's permission.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "413", description = "`upload.too-large`: over the kind's cap.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "429", description = "`upload.too-many-open`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "507", description = "`upload.no-space`: not enough free disk right now.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Upload> openSite(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                           @org.springframework.web.bind.annotation.RequestBody OpenUpload body,
                                           Authentication authentication) {
        TokenPrincipal caller = ApiAccess.caller(authentication);
        access.requireAny(caller, sitePermission(body.kind()));
        Upload upload = uploads.open(caller.tokenId(), "site", siteId, body.kind(), body.size(), body.sha256());
        return ResponseEntity.status(HttpStatus.CREATED)
                .header("Location", ApiPaths.SITES + "/" + siteId + "/uploads/" + upload.id()).body(upload);
    }

    @PutMapping(value = ApiPaths.SITES + "/{siteId}/uploads/{uploadId}", consumes = "application/octet-stream")
    @Operation(summary = "Send a chunk of a site upload", description = CHUNK)
    @RequestBody(description = "The chunk's bytes.", content = @Content(mediaType = "application/octet-stream",
            schema = @Schema(type = "string", format = "binary")))
    @ApiResponse(responseCode = "200", description = "The chunk is stored; `received` shows every range so far.")
    @ApiResponse(responseCode = "400", description = "`upload.invalid-range` or `upload.short-chunk`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`upload.complete`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "413", description = "`upload.chunk-too-large`: over 64 MiB.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public Upload chunkSite(@Parameter(description = SITE_ID) @PathVariable String siteId,
                            @Parameter(description = UPLOAD_ID) @PathVariable String uploadId,
                            @Parameter(description = RANGE) @RequestHeader("Content-Range") String range,
                            HttpServletRequest request, Authentication authentication) throws IOException {
        return uploads.write(ApiAccess.caller(authentication).tokenId(), "site", siteId, uploadId, range,
                request.getInputStream());
    }

    @GetMapping(ApiPaths.SITES + "/{siteId}/uploads/{uploadId}")
    @Operation(summary = "Read a site upload's progress", description = READ)
    @ApiResponse(responseCode = "200", description = "The session.")
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public Upload readSite(@Parameter(description = SITE_ID) @PathVariable String siteId,
                           @Parameter(description = UPLOAD_ID) @PathVariable String uploadId,
                           Authentication authentication) {
        return uploads.find(ApiAccess.caller(authentication).tokenId(), "site", siteId, uploadId);
    }

    @PostMapping(ApiPaths.SITES + "/{siteId}/uploads/{uploadId}/complete")
    @Operation(summary = "Complete a site upload", description = COMPLETE)
    @ApiResponse(responseCode = "200", description = "Complete; pass the id to the operation.")
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`upload.incomplete`, with the `missing` ranges.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`upload.checksum-mismatch`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public Upload completeSite(@Parameter(description = SITE_ID) @PathVariable String siteId,
                               @Parameter(description = UPLOAD_ID) @PathVariable String uploadId,
                               Authentication authentication) {
        return uploads.complete(ApiAccess.caller(authentication).tokenId(), "site", siteId, uploadId);
    }

    @DeleteMapping(ApiPaths.SITES + "/{siteId}/uploads/{uploadId}")
    @Operation(summary = "Delete a site upload", description = DELETE)
    @ApiResponse(responseCode = "204", description = "Deleted.")
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<Void> deleteSite(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                           @Parameter(description = UPLOAD_ID) @PathVariable String uploadId,
                                           Authentication authentication) {
        uploads.find(ApiAccess.caller(authentication).tokenId(), "site", siteId, uploadId);
        uploads.delete(uploadId);
        return ResponseEntity.noContent().build();
    }

    // --- shared ---

    private static final String SITE_ID = "The site's id, as listed by `GET /__api/v1/app/sites`.";
    private static final String UPLOAD_ID = "The upload's id, from the answer that opened it.";
    private static final String RANGE = "The bytes this chunk carries: `bytes <first>-<last>/<size>`, zero-based "
            + "and inclusive, with `<size>` the whole file's length.";
    private static final String CHUNK = "Stores one chunk of the file at the position its Content-Range names. "
            + "Chunks may come in any order and be sent again (a retried chunk overwrites the same bytes). At most "
            + "64 MiB each: with 64 MiB chunks even a 4 GiB file stays inside the request rate limit. If a 429 comes "
            + "back, wait for Retry-After and send the same chunk again.";
    private static final String READ = "Returns the session, including the byte ranges received so far, so an "
            + "interrupted transfer can resume with the missing ones. Changes nothing.";
    private static final String COMPLETE = "Checks that every byte has arrived and that the file's SHA-256 is the "
            + "one announced, then marks the upload complete. Pass its id to the operation that uses it; the "
            + "operation deletes it when its job ends. Completing twice is harmless.";
    private static final String DELETE = "Deletes the session and the bytes received. Irreversible.";

    private static Permission[] platformPermission(String kind) {
        return switch (kind == null ? "" : kind) {
            case "backup" -> new Permission[] {Permissions.RESTORE_SITES, Permissions.CREATE_SITES};
            case "plugin" -> new Permission[] {Permissions.MANAGE_PLUGINS};
            case "site-template" -> new Permission[] {Permissions.MANAGE_STYLES};
            default -> throw invalidKind();
        };
    }

    private static Permission[] sitePermission(String kind) {
        return switch (kind == null ? "" : kind) {
            case "backup" -> new Permission[] {Permissions.RESTORE_SITE};
            case "static-file", "icon-svg" -> new Permission[] {Permissions.CONFIGURE_SITE};
            case "document" -> new Permission[] {Permissions.MANAGE_DOCUMENTS};
            default -> throw invalidKind();
        };
    }

    private static ApiException invalidKind() {
        return new ApiException(HttpStatus.BAD_REQUEST, "upload.invalid-kind",
                "The kind is not one this realm uploads. The operation's description lists the kinds.", "kind",
                java.util.Map.of());
    }
}
