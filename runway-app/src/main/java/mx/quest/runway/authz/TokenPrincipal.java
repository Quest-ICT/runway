package mx.quest.runway.authz;

import java.util.Objects;
import java.util.Set;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.spi.model.Realm;

/**
 * An API token acting as a principal: not a user record, never holding a role, the
 * wildcard or the master's id. It carries the keys it was issued with and, for this request only, its issuer as the
 * issuer is <b>now</b>, loaded fresh from the user store by the token check, so every permission it exercises is
 * bounded by what the issuer holds at the moment of the call.
 *
 * @param tokenId     the token's public id
 * @param name        the token's label
 * @param realm       the realm it acts in; a token never crosses realms
 * @param siteId      the site a site token is bound to; {@code null} for a platform token
 * @param permissions the permission keys and capabilities it was issued with
 * @param issuer      the issuing person, as currently stored (enabled, credential unchanged: checked before this
 *                    principal is built)
 */
public record TokenPrincipal(String tokenId, String name, Realm realm, String siteId, Set<String> permissions,
                             RunwayUserDetails issuer) {

    public TokenPrincipal {
        Objects.requireNonNull(tokenId, "tokenId");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(realm, "realm");
        Objects.requireNonNull(issuer, "issuer");
        permissions = Set.copyOf(permissions);
        if (realm == Realm.TENANT && siteId == null) {
            throw new IllegalArgumentException("a site token must name its site");
        }
    }

    /** The audit actor for this token: {@code api:<id>}, a server-generated id; no account can get such a name. */
    public String auditActor() {
        return "api:" + tokenId;
    }
}
