package mx.quest.runway.sso;

/**
 * A sign-in through a provider that did not happen. The message is for the server's log and for whoever configures the
 * provider; it holds no secret, code or token.
 */
public final class OidcException extends Exception {

    /** Who can do something about it. */
    public enum Kind {
        /** The provider could not be reached or answered late: try again. */
        UNAVAILABLE,
        /** Too many sign-ins are waiting for a provider: try again. */
        BUSY,
        /** The provider refused the request: usually its client id, secret or return address. */
        REFUSED,
        /** The provider's answer does not prove who is signing in. */
        INVALID
    }

    private final Kind kind;

    public OidcException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public OidcException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    /** What a provider sent, fit for a line of the log. */
    public static String oneLine(String text) {
        String line = text == null ? "" : text.replaceAll("[\\p{Cc}\\p{Cf}\\u2028\\u2029]", " ");
        return line.substring(0, Math.min(300, line.length()));
    }

    /** Whether trying again later may help; otherwise somebody has to change something. */
    public boolean temporary() {
        return kind == Kind.UNAVAILABLE || kind == Kind.BUSY;
    }

    public Kind kind() {
        return kind;
    }
}
