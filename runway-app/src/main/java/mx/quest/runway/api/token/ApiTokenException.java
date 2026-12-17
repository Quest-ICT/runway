package mx.quest.runway.api.token;

/**
 * A token-management request the console must refuse: a bad name, a key the issuer does not hold, an unknown token.
 * The {@link #code} is stable and doubles as the console's message key suffix ({@code op.tokens.error.<code>}); the
 * message is English, for logs and tests.
 */
public class ApiTokenException extends RuntimeException {

    private final String code;

    public ApiTokenException(String code, String message) {
        super(message);
        this.code = code;
    }

    /** The stable code, such as {@code name-taken}. */
    public String code() {
        return code;
    }
}
