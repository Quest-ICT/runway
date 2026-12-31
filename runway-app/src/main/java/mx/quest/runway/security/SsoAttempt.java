package mx.quest.runway.security;

import java.io.Serializable;
import java.time.Duration;

import mx.quest.runway.sso.OidcClient;

/**
 * A sign-in that is at the provider now. Kept in the session, under the console it was started on, and used once.
 *
 * @param issuer      the issuer it was started with: a provider edited meanwhile must not get this answer
 * @param linkFor     the principal id of the signed-in person who is linking their account; {@code null} for a sign-in
 */
record SsoAttempt(String providerId, String issuer, String clientId, String state, String nonce, String verifier,
                  String returnAddress, long startedAt, String linkFor) implements Serializable {

    private static final long serialVersionUID = 1L;

    static final Duration LIFETIME = Duration.ofMinutes(10);
    /** How far ahead the clock of the cluster node that started it may be. */
    private static final long CLOCK_TOLERANCE = 60_000;

    boolean aliveAt(long now) {
        return now - startedAt > -CLOCK_TOLERANCE && now - startedAt < LIFETIME.toMillis();
    }

    OidcClient.Attempt toProvider() {
        return new OidcClient.Attempt(state, nonce, verifier, returnAddress);
    }

    @Override
    public String toString() {
        return "SsoAttempt[providerId=" + providerId + "]";
    }
}
