package mx.quest.runway.security;

import java.io.Serializable;
import java.time.Duration;

/**
 * A sign-in between the password and the code, kept in the session under a key of its own. It is <b>not</b> a security
 * context: to everything that asks who is signed in, nobody is.
 *
 * @param principalId  who gave the right password
 * @param passwordHash the stored hash it was checked against: a password changed since ends the pending sign-in
 * @param startedAt    when (epoch milliseconds)
 * @param wrong        wrong codes so far
 * @param setupSecret  the encrypted secret of a second factor being set up now, because this console requires one and
 *                     the account has none; {@code null} when a code is asked
 */
record PendingSignIn(String principalId, String passwordHash, long startedAt, int wrong, String setupSecret,
                     SsoSession sso)
        implements Serializable {

    private static final long serialVersionUID = 1L;

    static final Duration LIFETIME = Duration.ofMinutes(5);
    /** Setting it up means finding the phone and maybe installing an app. */
    static final Duration SETUP_LIFETIME = Duration.ofMinutes(20);
    static final int MAX_WRONG = 5;
    /** How far ahead the clock of the cluster node that took the password may be. */
    private static final long CLOCK_TOLERANCE = 60_000;

    boolean settingUp() {
        return setupSecret != null;
    }

    boolean aliveAt(long now) {
        return now - startedAt > -CLOCK_TOLERANCE && now - startedAt < (settingUp() ? SETUP_LIFETIME : LIFETIME).toMillis();
    }

    PendingSignIn oneMoreWrong() {
        return new PendingSignIn(principalId, passwordHash, startedAt, wrong + 1, setupSecret, sso);
    }

    @Override
    public String toString() {
        return "PendingSignIn[principalId=" + principalId + "]";
    }
}
