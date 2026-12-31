package mx.quest.runway.spi.service;

/**
 * Asks the signed-in person for a code of their two-factor sign-in, before something serious on a plugin's console
 * screen: emptying a database, sending to every subscriber. A kernel singleton, injected by type.
 *
 * <h2>How a screen uses it</h2>
 * Show a text field when {@link #active()}, post it with the screen's own form, and decide on the answer of
 * {@link #confirm} alone:
 * <pre>{@code
 * SecondFactor.Result result = secondFactor.confirm(code);
 * if (result != SecondFactor.Result.OK && result != SecondFactor.Result.NOT_ACTIVE) {
 *     return refused();
 * }
 * }</pre>
 * Two-factor sign-in is each person's choice unless the operator requires it, so {@link Result#NOT_ACTIVE} is common:
 * going on then, as above, asks no more of that person than their password did; accepting only {@link Result#OK} makes the
 * action one that needs a second factor. That is the plugin's decision. <b>Never decide on {@link #active()}</b>: it is
 * {@code false} with nobody signed in too, where {@code confirm} refuses.
 *
 * <h2>Rules</h2>
 * <ul>
 *   <li>The host knows who is signed in; no method takes an account, and no secret reaches the plugin.</li>
 *   <li>A recovery code is accepted too, and is then used up. A code works once: ask for one per action.</li>
 *   <li>The host counts wrong codes, as at the sign-in, writes them to the audit log and refuses after too many.</li>
 *   <li>{@link #confirm} is <b>fail-closed</b>: off a request thread, with nobody signed in, or on an anonymous endpoint
 *       route it answers {@link Result#REFUSED}.</li>
 * </ul>
 *
 * <p>Thread-safe; never returns {@code null}.
 *
 * @since SPI 1.3.0
 */
public interface SecondFactor {

    /** What became of a code. A later SPI may add a constant: treat an unknown one as not confirmed. */
    enum Result {
        /** The person proved it is them. */
        OK,
        /** Not a right code, or one already used. */
        WRONG,
        /** Not checked: too many wrong codes, nobody signed in, or the stored state cannot be read. */
        REFUSED,
        /** The person has no two-factor sign-in, so there is nothing to confirm with. */
        NOT_ACTIVE
    }

    /**
     * Whether to show a field for a code: the signed-in person has a second factor that gives codes to type. {@code false}
     * with nobody signed in. (A later kind of second factor without codes would get a method of its own.)
     */
    boolean active();

    /**
     * Checks a code the signed-in person typed.
     *
     * @param code what was typed, as it came; {@code null} or blank is {@link Result#WRONG}
     */
    Result confirm(String code);
}
