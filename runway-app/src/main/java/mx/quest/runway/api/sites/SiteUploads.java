package mx.quest.runway.api.sites;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.api.upload.UploadService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.storage.IncomingFile;
import mx.quest.runway.web.RequestPaths;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

/** How the site calls take a file in and send one out. */
@Component
class SiteUploads {

    private final UploadService uploads;
    private final IdempotencyService idempotency;

    SiteUploads(UploadService uploads, IdempotencyService idempotency) {
        this.uploads = uploads;
        this.idempotency = idempotency;
    }

    /**
     * Runs {@code call} once per idempotency key with the file: the one sent in the body, or a completed upload, which
     * is deleted when the call succeeds and acts. The upload is handed over unread, so the call can decide by its size
     * and copy it into place; how many such calls run at once then does not decide how much memory they take.
     *
     * @param uploadId    the upload named in the body, or {@code null}
     * @param kind        the kind of upload the call takes
     * @param inline      the bytes sent in the body, or {@code null}
     * @param inlineField the body's field for them; {@code null} when the call takes an upload only
     * @throws ApiException {@code 400 request.one-source} unless exactly one of the two was sent
     */
    ResponseEntity<?> store(Caller.Token caller, String siteId, HttpServletRequest request, String key, Object body,
                            Mode mode, String uploadId, String kind, byte[] inline, String inlineField,
                            Function<IncomingFile, ResponseEntity<?>> call) {
        if ((uploadId == null) == (inline == null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "request.one-source", inlineField == null
                    ? "Send the `uploadId` of the file." : "Send the file either as `uploadId` or as `" + inlineField
                    + "`: exactly one of the two.", "uploadId", Map.of());
        }
        String owner = caller.principal().tokenId();
        return idempotency.run(owner, request.getMethod(), RequestPaths.normalized(request), key,
                new ApiSitesController.Echo(body, mode), () -> {
                    if (inline != null) {
                        return call.apply(IncomingFile.of(inline));
                    }
                    Path file = IdempotencyService.notStored(
                            () -> uploads.consume(owner, "site", siteId, uploadId, kind));
                    ResponseEntity<?> answer = call.apply(staged(file));
                    if (mode.applies()) {
                        uploads.delete(uploadId);
                    }
                    return answer;
                });
    }

    /** Runs {@code call} once per idempotency key, for a call of these groups that takes no file. */
    ResponseEntity<?> once(Caller.Token caller, HttpServletRequest request, String key, Object body,
                           Supplier<ResponseEntity<?>> call) {
        return idempotency.run(caller.principal().tokenId(), request.getMethod(), RequestPaths.normalized(request),
                key, body, call);
    }

    /** The staged file, with a call that finds it gone (another one used it) answered as one for an unknown upload. */
    private static IncomingFile staged(Path file) {
        try {
            return IncomingFile.of(Files.size(file), () -> {
                try {
                    return Files.newInputStream(file);
                } catch (NoSuchFileException used) {
                    throw gone();
                }
            });
        } catch (NoSuchFileException used) {
            throw gone();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read an upload", e);
        }
    }

    private static RuntimeException gone() {
        return IdempotencyService.notStored(new ApiException(HttpStatus.NOT_FOUND, "upload.not-found",
                "The upload was used by another call."));
    }

    /** {@code file} as a download that no browser would render, whatever is in it. */
    static ResponseEntity<Resource> download(Path file) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Content-Disposition", ContentDisposition.attachment()
                        .filename(file.getFileName().toString(), java.nio.charset.StandardCharsets.UTF_8).build()
                        .toString())
                .header("X-Content-Type-Options", "nosniff").body(new FileSystemResource(file));
    }
}
