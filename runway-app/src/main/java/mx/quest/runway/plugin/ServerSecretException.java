package mx.quest.runway.plugin;

/**
 * A change would have a secret the <b>server itself</b> sets ({@code application.yml}, an environment variable, a
 * command-line argument) used with another value of a setting it is
 * {@linkplain PluginSettingDef#secretBoundTo() bound to}. A saved secret is dropped then; this one cannot be, so the
 * change is refused: whoever may edit the settings but never knew the secret must not have it sent to a server of
 * theirs. {@link #key()} is the bound setting.
 */
public final class ServerSecretException extends SettingValidationException {

    private final String secret;

    /**
     * @param key         the setting that may not change
     * @param secret      the secret it goes with
     * @param origin      where the server sets the secret, as told to the operator
     * @param replaceable whether a secret saved with the change would win over the server's
     */
    ServerSecretException(String key, String secret, String origin, boolean replaceable) {
        super(key, "it goes with the secret '" + secret + "', which the server sets in " + origin
                        + (replaceable ? ". Change it there, or enter a new value for the secret in the same change"
                                : " and which wins over a saved one. Change it there"),
                replaceable ? "op.settings.serverSecret" : "op.settings.serverSecret.wins", secret, origin);
        this.secret = secret;
    }

    /** The key of the secret the server sets. */
    public String secret() {
        return secret;
    }
}
