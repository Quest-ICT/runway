package mx.quest.runway.ops;

import java.util.Map;
import java.util.Objects;

/**
 * An operation's refusal, with a stable code. The operation layer knows nothing of HTTP or
 * of screens: the API maps the {@link Kind} to a status and the exception to a problem document, and the console
 * shows the {@linkplain #getMessage() message} as its error flash.
 *
 * <p>The message reaches the client and the screen, so it must never contain a secret, a hash or text a plugin
 * wrote. It names the problem and, where there is one, the fix.
 */
public class OperationException extends RuntimeException {

    /** The class of refusal, which decides the API status. */
    public enum Kind {
        /** The input is malformed or out of range (400). */
        INVALID(400),
        /** The caller lacks the permission, or acts outside its realm or site (403). */
        FORBIDDEN(403),
        /** The target does not exist, or the caller may not know it does (404). */
        NOT_FOUND(404),
        /** The target's state refuses the change: a duplicate, a protected target, a conflicting change (409). */
        CONFLICT(409),
        /** The input is well formed but the operation cannot use it (422). */
        UNPROCESSABLE(422),
        /** The site or platform cannot serve the operation right now (503). */
        UNAVAILABLE(503);

        private final int status;

        Kind(int status) {
            this.status = status;
        }

        /** The HTTP status the API answers with. */
        public int status() {
            return status;
        }
    }

    private final Kind kind;
    private final String code;
    private final String field;
    private final Map<String, Object> extra;
    private String consoleKey;
    private Object[] consoleArgs = new Object[0];

    /**
     * @param kind   the class of refusal
     * @param code   the stable code, such as {@code site.not-found}
     * @param detail the sentence for the reader
     */
    public OperationException(Kind kind, String code, String detail) {
        this(kind, code, detail, null, Map.of());
    }

    /**
     * @param kind   the class of refusal
     * @param code   the stable code
     * @param detail the sentence for the reader
     * @param field  the input field at fault, or {@code null}
     * @param extra  further members specific to the code; may be empty, never {@code null}
     */
    public OperationException(Kind kind, String code, String detail, String field, Map<String, Object> extra) {
        super(Objects.requireNonNull(detail, "detail"));
        this.kind = Objects.requireNonNull(kind, "kind");
        this.code = Objects.requireNonNull(code, "code");
        this.field = field;
        this.extra = Map.copyOf(extra);
    }

    public Kind kind() {
        return kind;
    }

    public String code() {
        return code;
    }

    /** The input field at fault, or {@code null}. */
    public String field() {
        return field;
    }

    public Map<String, Object> extra() {
        return extra;
    }

    /**
     * Names the console message that says the same thing in the operator's language. The console shows it in place
     * of the English {@linkplain #getMessage() message}; the API never sends it.
     *
     * @return this exception
     */
    public OperationException withConsoleMessage(String key, Object... args) {
        this.consoleKey = key;
        this.consoleArgs = args == null ? new Object[0] : args.clone();
        return this;
    }

    /** The console message key, or {@code null} when the console shows {@link #getMessage()}. */
    public String consoleKey() {
        return consoleKey;
    }

    public Object[] consoleArgs() {
        return consoleArgs.clone();
    }
}
