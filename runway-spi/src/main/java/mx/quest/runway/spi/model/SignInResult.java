package mx.quest.runway.spi.model;

import java.util.Objects;
import java.util.Optional;

/**
 * What became of a sign-in through a provider ({@link mx.quest.runway.spi.service.ExternalSignIn#finish}).
 *
 * @param outcome  what happened; the host's log has the details of a failure
 * @param identity the person, present exactly when the outcome is {@link Outcome#OK}
 * @since SPI 1.3.0
 */
public record SignInResult(Outcome outcome, Optional<ExternalIdentity> identity) {

    /** A later SPI may add a constant: treat an unknown one as a failure. */
    public enum Outcome {
        /** The provider proved who it is, which says nothing about whether they may be a member. */
        OK,
        /** It took too long, or the answer does not belong to this browser, provider, site or plugin: offer to start again. */
        EXPIRED,
        /** The person, or the provider, said no. */
        DENIED,
        /** The provider cannot be reached now. */
        UNAVAILABLE,
        /**
         * The provider refused the host, or its answer proves nothing. The operator must look at it if it goes on; once may be
         * a visitor who sent a used or invented code.
         */
        FAILED
    }

    public SignInResult {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(identity, "identity");
        if (identity.isPresent() != (outcome == Outcome.OK)) {
            throw new IllegalArgumentException("a person is known exactly when the outcome is OK");
        }
    }

    /** A sign-in that did not happen. */
    public static SignInResult failed(Outcome outcome) {
        return new SignInResult(outcome, Optional.empty());
    }

    /** A person the provider proved. */
    public static SignInResult of(ExternalIdentity identity) {
        return new SignInResult(Outcome.OK, Optional.of(identity));
    }
}
