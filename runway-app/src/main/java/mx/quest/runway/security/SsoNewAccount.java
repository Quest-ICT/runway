package mx.quest.runway.security;

import java.io.Serializable;
import java.time.Duration;

/**
 * Somebody a provider proved, whom the console's rule admits and who has no account linked. The sign-in page asks before one
 * is made: whoever has an account here under another name wants to link that one, and could not once a second one is theirs.
 *
 * @param id   what the answer names, so that it is to this question
 * @param rule the rule as it was; another one by the time of the answer means starting again
 */
record SsoNewAccount(String id, String providerId, String issuer, String clientId, String subject, String username, String name,
                     String shownAs, String rule, long startedAt) implements Serializable {

    private static final long serialVersionUID = 1L;

    private static final Duration LIFETIME = Duration.ofMinutes(10);

    boolean aliveAt(long now) {
        return Math.abs(now - startedAt) < LIFETIME.toMillis();
    }

    @Override
    public String toString() {
        return "SsoNewAccount[providerId=" + providerId + "]";
    }
}
