package mx.quest.runway.spi.service;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import mx.quest.runway.spi.model.CodeSetup;

/**
 * Codes from an authenticator app (RFC 6238) for a plugin's <b>own</b> accounts, such as the members of a site. The host
 * makes the secret, draws the QR code and checks codes; the plugin stores what it is handed. For the person signed in to
 * the console, use {@link SecondFactor} instead.
 *
 * <h2>How a plugin uses it</h2>
 * <ol>
 *   <li>{@link #begin}: show the QR code and keep {@link CodeSetup#sealedSecret()} for this member, not active yet.</li>
 *   <li>{@link #verify} the first code with {@code lastStep} 0. Only then activate it, and store the step.</li>
 *   <li>At each sign-in, after the password: {@link #verify} with the stored step, and store the new one.</li>
 * </ol>
 *
 * <h2>What stays the plugin's job</h2>
 * <ul>
 *   <li><b>Count wrong codes and stop accepting them.</b> A code has six digits, and three are right at any moment:
 *       without a limit it can be guessed. The host does not know the plugin's accounts and cannot do it.</li>
 *   <li><b>Store the step under a lock,</b> so that a code sent twice at once is accepted once. A lock in memory covers one
 *       server; on a cluster it takes one that every node sees, such as a database row.</li>
 *   <li>Treat the member as signed out until the code is right.</li>
 * </ul>
 *
 * <p>Plugin-scoped, like {@link PluginSettings}: a sealed secret is encrypted with the platform's key and tied to the
 * plugin that asked for it; no other plugin can use it. It also means nothing on a server with another key: a site moved
 * there needs its members to set it up again.
 *
 * <p>What a plugin stores stays valid within the 1.x line: a sealed secret, a step, and a {@link #recoveryHash}. Thread-safe; never returns {@code null}.
 *
 * @since SPI 1.3.0
 */
public interface OneTimeCodes {

    /** Whether secrets can be sealed on this server; {@code false} without {@code runway.security.secret-key}. */
    boolean available();

    /**
     * A new secret for one account.
     *
     * @param issuer  whose account it is, as the app shows it: the site's name, usually
     * @param account the account's name within the issuer
     * @throws IllegalStateException    when not {@link #available()}
     * @throws IllegalArgumentException when the two are too long for a QR code, at some hundreds of characters
     * @throws NullPointerException     when either is {@code null}
     */
    CodeSetup begin(String issuer, String account);

    /**
     * The same setup again, for a page shown a second time before the first code.
     *
     * @throws IllegalStateException    when the sealed secret is not this plugin's, or cannot be read on this server
     * @throws IllegalArgumentException when the two names are too long for a QR code
     * @throws NullPointerException     when either is {@code null}
     */
    CodeSetup again(String sealedSecret, String issuer, String account);

    /**
     * Whether a sealed secret can be used: it is this plugin's, and was sealed with this server's key. While it cannot,
     * {@link #verify} accepts nothing: say so, and do not count it as a wrong code, or every account locks itself out.
     */
    boolean readable(String sealedSecret);

    /**
     * Checks a code.
     *
     * @param sealedSecret the account's, as {@link #begin} gave it
     * @param code         what was typed; spaces are ignored
     * @param lastStep     the step stored at the last accepted code, 0 before the first
     * @return the step to store now; empty when the code is wrong, was used, or the secret cannot be read here
     */
    OptionalLong verify(String sealedSecret, String code, long lastStep);

    /**
     * A set of recovery codes, each to be accepted once, for the day the phone is gone. Show them once, and store only
     * {@link #recoveryHash} of each.
     */
    List<String> newRecoveryCodes();

    /** The form in which to store and look up a recovery code; empty when {@code typed} cannot be one. */
    Optional<String> recoveryHash(String typed);
}
