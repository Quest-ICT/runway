package mx.quest.runway.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Pattern;
import mx.quest.runway.web.RequestPaths;

/**
 * Path rules for upload sessions. An upload's chunks are sent as
 * {@code PUT …/uploads/{uploadId}} with {@code Content-Range}; their size is governed by the upload kind's own cap,
 * not by {@code runway.api.max-json-bytes}.
 */
public final class ApiUploads {

    /** {@code PUT /__api/v1/app/uploads/{id}} or {@code PUT /__api/v1/sites/{siteId}/uploads/{id}}. */
    private static final Pattern CHUNK_PATH =
            Pattern.compile("/__api/v1/(app|sites/[A-Za-z0-9][A-Za-z0-9._-]*)/uploads/[A-Za-z0-9_-]+");

    private ApiUploads() {
    }

    /** Whether {@code request} sends one chunk of an upload session. */
    public static boolean isChunk(HttpServletRequest request) {
        return "PUT".equals(request.getMethod()) && CHUNK_PATH.matcher(RequestPaths.normalized(request)).matches();
    }
}
