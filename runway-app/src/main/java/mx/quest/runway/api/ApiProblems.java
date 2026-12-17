package mx.quest.runway.api;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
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

    /** The document's JSON bytes (UTF-8). */
    public static byte[] toBytes(ApiProblem problem) {
        return JSON.writeValueAsBytes(problem);
    }
}
