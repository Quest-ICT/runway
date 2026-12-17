package mx.quest.runway.api.token;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import mx.quest.runway.spi.model.Realm;

/**
 * One API token's stored record in {@code external/api-tokens.yml}. The secret is
 * never stored: only its SHA-256. The record lives outside every site folder, so no backup ever carries it.
 *
 * <p>A token is a principal of its own, not a user: it holds the permission keys and capabilities it was issued
 * with ({@link #permissions}), bounded at every call by what its issuer holds then. The id is public (it is in the
 * token string and in audit lines); the name is a label chosen at issue, unique in its realm.
 *
 * @param id               12 characters {@code [A-Za-z0-9]}, random; the token's public identity
 * @param name             the label, {@code [A-Za-z0-9._-]{1,64}}, unique in the realm (per site for site tokens)
 * @param realm            {@code APPLICATION} for a platform token, {@code TENANT} for a site token
 * @param site             the site id of a site token; {@code null} for a platform token
 * @param siteIncarnation  the site's incarnation at issue; a re-created site never honours an older site's tokens
 * @param permissions      the permission keys and capabilities the token holds, sorted
 * @param issuer           the issuing person's principal id
 * @param issuerCredential a fingerprint of the issuer's password hash at issue; any password change suspends
 * @param hash             lower-case hex SHA-256 of the secret's ASCII bytes
 * @param created          when it was issued (ISO 8601 with offset)
 * @param expires          when it stops working (ISO 8601 with offset)
 * @param cidrs            source address ranges allowed on the public listener; empty = loopback listener only
 * @param state            active, suspended or revoked
 * @param stateReason      why it is suspended or revoked, else {@code null}
 */
public record ApiToken(String id, String name, Realm realm, String site, String siteIncarnation,
                       List<String> permissions, String issuer, String issuerCredential, String hash,
                       String created, String expires, List<String> cidrs, ApiTokenState state,
                       String stateReason) {

    public ApiToken {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(realm, "realm");
        permissions = permissions == null ? List.of() : permissions.stream().sorted().distinct().toList();
        cidrs = cidrs == null ? List.of() : List.copyOf(cidrs);
        state = state == null ? ApiTokenState.ACTIVE : state;
    }

    /** When the token expires. */
    public OffsetDateTime expiresAt() {
        return OffsetDateTime.parse(expires);
    }

    /** Whether the token has expired at {@code now}. */
    public boolean expiredAt(OffsetDateTime now) {
        return !now.isBefore(expiresAt());
    }

    /** The token's principal id, {@code api-<id>}: reserved, so no person can ever hold it. */
    public String principalId() {
        return ApiTokenFormat.PRINCIPAL_PREFIX + id;
    }

    /** This record in a new state, with the reason. */
    public ApiToken withState(ApiTokenState newState, String reason) {
        return new ApiToken(id, name, realm, site, siteIncarnation, permissions, issuer, issuerCredential, hash,
                created, expires, cidrs, newState, reason);
    }

    /** This record with a new secret hash (rotate); the state is unchanged. */
    public ApiToken withHash(String newHash) {
        return new ApiToken(id, name, realm, site, siteIncarnation, permissions, issuer, issuerCredential,
                newHash, created, expires, cidrs, state, stateReason);
    }

    /** This record re-stamped against its issuer's current credential and active again (reactivate). */
    public ApiToken restamped(String newIssuerCredential) {
        return new ApiToken(id, name, realm, site, siteIncarnation, permissions, issuer, newIssuerCredential,
                hash, created, expires, cidrs, ApiTokenState.ACTIVE, null);
    }
}
