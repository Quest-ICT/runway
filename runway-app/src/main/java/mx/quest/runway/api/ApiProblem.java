package mx.quest.runway.api;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import java.util.Objects;
import org.springframework.http.HttpStatus;

/**
 * An admin API error as an RFC 9457 problem document ({@code application/problem+json}).
 *
 * <p>Every refusal and failure of the API is one of these, never an HTML page or a bare status. A client decides by
 * {@link #code}, which is stable across releases (removing or renaming one is a {@code /v2} change); {@link #detail}
 * is a sentence for a reader that names the problem and, where there is one, the fix. A problem never carries a
 * secret, a hash or plugin-written text.
 *
 * @param type     {@code urn:runway:problem:<code>}, the RFC's identifier for the problem type
 * @param title    the HTTP reason phrase of {@code status}
 * @param status   the HTTP status code
 * @param code     the stable machine-readable code, such as {@code site.not-found}
 * @param detail   what went wrong and what to do about it
 * @param field    the request field at fault, when there is one; otherwise absent
 * @param instance the request path the problem occurred on
 * @param extra    further members specific to the code (for {@code job.busy}, the busy jobs); may be empty. They
 *                 are written as top-level members of the document, as RFC 9457 extension members are
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@Schema(name = "Problem", description = "An error, as an RFC 9457 problem document. Decide by `code`, which is "
        + "stable; `detail` is a sentence naming the problem and the fix. Never contains a secret or a hash.")
public record ApiProblem(
        @Schema(description = "The problem type: `urn:runway:problem:` followed by `code`.",
                example = "urn:runway:problem:site.not-found")
        String type,
        @Schema(description = "The HTTP reason phrase of `status`.", example = "Not Found")
        String title,
        @Schema(description = "The HTTP status code, repeated from the response.", example = "404")
        int status,
        @Schema(description = "The stable machine-readable error code. Branch on this, not on `detail`.",
                example = "site.not-found")
        String code,
        @Schema(description = "A sentence that names the problem and, where there is one, the fix.",
                example = "No site has the id 'shop'. List the sites with GET /__api/v1/app/sites.")
        String detail,
        @Schema(description = "The request field at fault, when the problem is about one field.",
                example = "users")
        String field,
        @Schema(description = "The request path the problem occurred on.", example = "/__api/v1/sites/shop/backups")
        String instance,
        @JsonAnyGetter
        @Schema(hidden = true)
        Map<String, Object> extra) {

    /** The media type every problem is sent as. */
    public static final String MEDIA_TYPE = "application/problem+json";

    /** The prefix of {@link #type}. */
    public static final String TYPE_PREFIX = "urn:runway:problem:";

    public ApiProblem {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(detail, "detail");
        extra = extra == null ? Map.of() : Map.copyOf(extra);
    }

    /** A problem for {@code status} with {@code code} and {@code detail}, on {@code instance}, with no field. */
    public static ApiProblem of(HttpStatus status, String code, String detail, String instance) {
        return new ApiProblem(TYPE_PREFIX + code, status.getReasonPhrase(), status.value(), code, detail, null,
                instance, Map.of());
    }
}
