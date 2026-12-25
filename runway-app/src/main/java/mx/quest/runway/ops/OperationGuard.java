package mx.quest.runway.ops;

import java.util.Arrays;
import java.util.stream.Collectors;
import mx.quest.runway.authz.AuthorizationService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.spi.model.Realm;
import org.springframework.stereotype.Component;

/**
 * The checks every operation makes about its caller before it acts, in one place: the
 * realm and site binding, then the permission. A person is answered by
 * {@link AuthorizationService#mayAccess(mx.quest.runway.security.RunwayUserDetails, Permission, String)}, exactly as
 * the console always has; a token by {@link AuthorizationService#tokenMayAccess}, which also requires the key on the
 * token and the issuer's hold of it now.
 *
 * <p>Refusals are {@link OperationException}s of kind {@code FORBIDDEN}: {@code auth.wrong-realm} for a caller of the
 * other realm or another site, {@code auth.forbidden} for a missing permission, naming the keys so an agent knows
 * which token to ask for.
 */
@Component
public class OperationGuard {

    private final AuthorizationService authorization;

    public OperationGuard(AuthorizationService authorization) {
        this.authorization = authorization;
    }

    /** Whether {@code caller} holds {@code permission} in its own tenancy (its site, or the platform). */
    public boolean may(Caller caller, Permission permission) {
        return may(caller, permission, caller.tenancy());
    }

    /** Whether {@code caller} holds {@code permission} in {@code tenancy} ({@code null} for the platform realm). */
    public boolean may(Caller caller, Permission permission, String tenancy) {
        return switch (caller) {
            case Caller.Person person -> authorization.mayAccess(person.user(), permission, tenancy);
            case Caller.Token token -> authorization.tokenMayAccess(token.principal(), permission, tenancy);
        };
    }

    /**
     * Whether a platform caller may list the sites ({@code VIEW_TENANCIES} or {@code MANAGE_SITE_HOSTS}). A read that
     * names sites as a detail of something else (the dashboard, the embed hosts) shows their ids only then, and a
     * count to everyone: an id often names a customer or an unannounced site.
     */
    public boolean mayListSites(Caller caller) {
        return may(caller, Permissions.VIEW_TENANCIES) || may(caller, Permissions.MANAGE_SITE_HOSTS);
    }

    /** Refuses unless {@code caller} holds at least one of {@code anyOf} in its own tenancy. */
    public void requireAny(Caller caller, Permission... anyOf) {
        for (Permission permission : anyOf) {
            if (may(caller, permission)) {
                return;
            }
        }
        String keys = Arrays.stream(anyOf).map(Permission::key).collect(Collectors.joining(" or "));
        throw new OperationException(OperationException.Kind.FORBIDDEN, "auth.forbidden", switch (caller) {
            case Caller.Person ignored -> "This action needs the permission " + keys + ".";
            case Caller.Token ignored -> "This call needs the permission " + keys + ", held by the token and, at "
                    + "the moment of the call, by the person who issued it.";
        });
    }

    /** Refuses a caller that is not of the platform realm. */
    public void requirePlatform(Caller caller) {
        if (caller.realm() != Realm.APPLICATION) {
            throw new OperationException(OperationException.Kind.FORBIDDEN, "auth.wrong-realm",
                    "This operation belongs to the platform realm; a site caller cannot perform it.");
        }
    }

    /** Refuses a caller that does not act in the site realm for {@code siteId}. */
    public void requireSite(Caller caller, String siteId) {
        if (caller.realm() != Realm.TENANT || siteId == null || !siteId.equals(caller.siteId())) {
            throw new OperationException(OperationException.Kind.FORBIDDEN, "auth.wrong-realm",
                    "This operation acts on the site '" + siteId + "' and needs a caller of that site.");
        }
    }
}
