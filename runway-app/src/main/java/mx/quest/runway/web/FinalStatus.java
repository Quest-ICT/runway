package mx.quest.runway.web;

import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.http.HttpException;

/**
 * The status a client gets, for a filter that records it on the way out. While an exception is still on its way to the
 * container the response says {@code 200}: only the container, further out than any filter, turns it into an error.
 */
public final class FinalStatus {

    private FinalStatus() {
    }

    /**
     * @param failure what the rest of the chain threw, or {@code null} when it returned
     * @return the response's status, or the one the container will answer {@code failure} with: the code the server
     *         itself gave it (a body that came too slowly, {@code 408}), else {@code 500}. A response already on its way
     *         keeps the status it was sent with.
     */
    public static int of(HttpServletResponse response, Throwable failure) {
        if (failure == null || response.isCommitted()) {
            return response.getStatus();
        }
        int status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 20; depth++, cause = cause.getCause()) {
            if (cause instanceof HttpException http) {
                if (http.getCode() == HttpServletResponse.SC_REQUEST_TIMEOUT) {
                    return http.getCode(); // a refused slow body, whatever wraps it: see RequestBodyRateHandler
                }
                status = status == HttpServletResponse.SC_INTERNAL_SERVER_ERROR ? http.getCode() : status;
            }
        }
        return status;
    }
}
