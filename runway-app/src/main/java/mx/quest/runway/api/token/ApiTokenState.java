package mx.quest.runway.api.token;

/** The lifecycle state of an {@link ApiToken}. Expiry is not a state: it is read from the expiry time. */
public enum ApiTokenState {

    /** Accepted, subject to expiry and the per-call checks. */
    ACTIVE,

    /**
     * Refused until reactivated in the console: its issuer was disabled or deleted, lost a permission the token
     * holds, or changed password by any route. Reactivating re-stamps it against the issuer.
     */
    SUSPENDED,

    /** Refused for good; kept for the record. */
    REVOKED
}
