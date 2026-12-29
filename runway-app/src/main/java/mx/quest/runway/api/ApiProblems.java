package mx.quest.runway.api;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes {@linkplain ApiProblem problem documents} straight onto a servlet response, for the places that answer an
 * API request before or outside Spring MVC: the security chain's entry point and access-denied handler, the wizard
 * chain, the edge reject filter, the listener gate and the error controller. Controllers throw {@link ApiException}
 * instead, and the advice renders it through the same media type.
 *
 * <p>Every problem response carries {@code Cache-Control: no-store}.
 */
public final class ApiProblems {

    /** Jackson 3 mappers are immutable and thread-safe; one serves every write. */
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private ApiProblems() {
    }

    /**
     * Writes {@code problem} as the whole response: status, {@code application/problem+json} with UTF-8,
     * {@code no-store}, and the body with its length. Does nothing if the response is already committed.
     *
     * @throws IOException if the client has gone away
     */
    public static void write(HttpServletResponse response, ApiProblem problem) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        byte[] body = toBytes(problem);
        response.resetBuffer();
        response.setStatus(problem.status());
        response.setHeader("Cache-Control", "no-store");
        response.setContentType(ApiProblem.MEDIA_TYPE + ";charset=UTF-8");
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
        response.flushBuffer();
    }

    /**
     * The problem for an API request that failed outside every operation, by status alone; the code names the kind of
     * failure. One mapping for the application's error page and the web server's own.
     *
     * @param path the request path, or {@code null} to leave it out
     */
    public static ApiProblem ofStatus(HttpStatus status, String path) {
        String code;
        String detail;
        switch (status) {
            case NOT_FOUND -> {
                code = "not-found";
                detail = "Nothing is served at this path. The API's description lists every operation: "
                        + "GET /__api/v1/app/openapi.json.";
            }
            case BAD_REQUEST -> {
                code = "request.rejected";
                detail = "The request was refused before it reached an operation: its path or headers are not "
                        + "acceptable (an encoded or dot segment, for example). Send the plain path.";
            }
            case PAYLOAD_TOO_LARGE, CONTENT_TOO_LARGE -> {
                code = "request.too-large";
                detail = "The request body is larger than this operation accepts.";
            }
            case REQUEST_TIMEOUT -> {
                code = "request.timeout";
                detail = "The request body arrived too slowly. Send it again at a steady rate.";
            }
            default -> {
                code = status.is5xxServerError() ? "internal.error" : "request.failed";
                detail = status.is5xxServerError()
                        ? "The server failed to complete the request. The server log has the details."
                        : "The request could not be completed (" + status.value() + ").";
            }
        }
        return ApiProblem.of(status, code, detail, path);
    }

    /** The document's JSON bytes (UTF-8). */
    public static byte[] toBytes(ApiProblem problem) {
        return JSON.writeValueAsBytes(problem);
    }
}
