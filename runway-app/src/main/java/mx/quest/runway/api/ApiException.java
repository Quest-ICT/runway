package mx.quest.runway.api;

import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;

/**
 * A refusal or failure the admin API reports as a {@linkplain ApiProblem problem document}: an HTTP status, a
 * stable code and a sentence for the reader. Thrown by API adapters and by operations; the API's exception advice
 * turns it into the response, so a handler never builds an error body itself.
 *
 * <p>The message is the problem's {@code detail} and is sent to the client, so it must never contain a secret, a
 * hash, or text a plugin wrote.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String field;
    private final Map<String, Object> extra;
    private long retryAfterSeconds;

    /**
     * @param status the HTTP status to answer with
     * @param code   the stable code, such as {@code site.not-found}
     * @param detail the sentence for the reader: the problem and, where there is one, the fix
     */
    public ApiException(HttpStatus status, String code, String detail) {
        this(status, code, detail, null, Map.of());
    }

    /**
     * @param status the HTTP status to answer with
     * @param code   the stable code
     * @param detail the sentence for the reader
     * @param field  the request field at fault, or {@code null}
     * @param extra  further problem members specific to the code; may be empty, never {@code null}
     */
    public ApiException(HttpStatus status, String code, String detail, String field, Map<String, Object> extra) {
        super(Objects.requireNonNull(detail, "detail"));
        this.status = Objects.requireNonNull(status, "status");
        this.code = Objects.requireNonNull(code, "code");
        this.field = field;
        this.extra = Map.copyOf(extra);
    }

    /** An operation's refusal as the API reports it: the kind decides the status; code, detail and members carry. */
    public static ApiException from(mx.quest.runway.ops.OperationException refused) {
        return new ApiException(HttpStatus.valueOf(refused.kind().status()), refused.code(), refused.getMessage(),
                refused.field(), refused.extra());
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    /** The request field at fault, or {@code null}. */
    public String field() {
        return field;
    }

    public Map<String, Object> extra() {
        return extra;
    }

    /**
     * Says when the call may succeed: the response then carries {@code Retry-After}.
     *
     * @return this exception
     */
    public ApiException withRetryAfter(java.time.Duration wait) {
        this.retryAfterSeconds = Math.max(1, wait.toSeconds());
        return this;
    }

    /** The seconds to send as {@code Retry-After}, or 0 for none. */
    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    /** This exception as the problem document for a request on {@code instance}. */
    public ApiProblem toProblem(String instance) {
        return new ApiProblem(ApiProblem.TYPE_PREFIX + code, status.getReasonPhrase(), status.value(), code,
                getMessage(), field, instance, extra);
    }
}
