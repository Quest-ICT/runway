package mx.quest.runway.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.function.Predicate;
import mx.quest.runway.endpoint.BoundedBodyRequest;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Holds every admin API request body to {@code runway.api.max-json-bytes} (1 MiB by default), except the bodies of
 * requests the {@code exempt} predicate names: upload chunks, which have caps of their own per upload kind.
 *
 * <p>A declared {@code Content-Length} over the cap is answered {@code 413 request.too-large} at once, without
 * reading the body. A body of unknown length (chunked) is wrapped so that no reader can take more than the cap; the
 * overflow surfaces through the JSON reader, and {@link ApiExceptionAdvice} answers it {@code 413} too.
 */
public final class ApiBodyLimitFilter extends OncePerRequestFilter {

    private final long cap;
    private final Predicate<HttpServletRequest> exempt;

    /**
     * @param cap    the most body bytes an API call may send ({@code < 0} means 0)
     * @param exempt the requests whose bodies another limit governs (upload chunks)
     */
    public ApiBodyLimitFilter(long cap, Predicate<HttpServletRequest> exempt) {
        this.cap = Math.max(0, cap);
        this.exempt = exempt;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (exempt.test(request)) {
            chain.doFilter(request, response);
            return;
        }
        if (request.getContentLengthLong() > cap) {
            ApiProblems.write(response, tooLarge(RequestPaths.normalized(request), cap));
            return;
        }
        chain.doFilter(new BoundedBodyRequest(request, cap), response);
    }

    /** The problem for a body over {@code cap}. */
    static ApiProblem tooLarge(String path, long cap) {
        return ApiProblem.of(HttpStatus.CONTENT_TOO_LARGE, "request.too-large",
                "The request body is larger than the " + cap + " bytes an API call may send "
                        + "(runway.api.max-json-bytes). Files go through an upload session instead.", path);
    }
}
