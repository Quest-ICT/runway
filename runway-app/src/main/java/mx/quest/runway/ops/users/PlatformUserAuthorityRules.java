package mx.quest.runway.ops.users;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import mx.quest.runway.authz.AuthorizationService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.authz.ReservedRoles;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.RunwaySecurityProperties;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import org.springframework.stereotype.Component;

/**
 * The bounded-authority rule for the platform's users and roles, the platform's counterpart of
 * {@link SiteUserAuthorityRules}: a permission says what a caller may <em>do</em>, never which more powerful account it
 * may reach.
 *
 * <p><b>A person</b> who manages platform users is the application master or a wildcard administrator (the
 * {@code MANAGE_APP_USERS} capability passes for nobody else), and reaches every platform user, as the console always
 * has; the pinned superadmin's own guards (never deleted, suspended or re-tiered) are the operations'.
 *
 * <p><b>A token</b> is bounded by what <em>it</em> holds, never by its issuer's rank: its held set is the keys on the
 * token that pass for the issuer at the moment of the call. It reaches a platform user only when that user holds no
 * key outside the held set (a wildcard administrator holds every platform key, the capabilities included), and never
 * the pinned superadmin. It hands out an access tier or role only when it holds every key the role carries, and a
 * permission only when it holds it. Without this a token holding {@code MANAGE_APP_USERS} and
 * {@code SET_CREDENTIALS} could make or take over an administrator's account, sign in to the console and issue
 * itself a wider token.
 */
@Component
public class PlatformUserAuthorityRules {

    private final OperationGuard guard;
    private final AuthorizationService authorization;
    private final PermissionCatalog catalog;
    private final RunwaySecurityProperties security;
    private final AppUserStore users;

    public PlatformUserAuthorityRules(OperationGuard guard, AuthorizationService authorization,
                                      PermissionCatalog catalog, RunwaySecurityProperties security,
                                      AppUserStore users) {
        this.users = users;
        this.guard = guard;
        this.authorization = authorization;
        this.catalog = catalog;
        this.security = security;
    }

    /** Whether {@code principalId} is the pinned application superadmin. */
    public boolean isPinned(String principalId) {
        String pin = security.getAppMasterId();
        return pin != null && !pin.isBlank() && pin.equals(principalId);
    }

    /** Whether the caller may act on {@code target} (edit, suspend, resume, reset its password, delete it, grant). */
    public boolean mayActOn(Caller caller, User target) {
        if (target == null || target.realm() != Realm.APPLICATION) {
            return false;
        }
        return switch (caller) {
            case Caller.Person ignored -> true; // the capability check already limited people to master/wildcard
            case Caller.Token ignored -> {
                if (target.master() || isPinned(target.principalId())) {
                    yield false;
                }
                RunwayUserDetails subject = new RunwayUserDetails(target);
                if (authorization.isMaster(subject, null)) {
                    yield false;
                }
                Set<String> theirs = authorization.isWildcard(subject, null) ? everyPlatformKey()
                        : authorization.effectivePermissionKeys(subject, null);
                yield held(caller).containsAll(theirs);
            }
        };
    }

    /** Refuses unless the caller may act on {@code target}: {@code 403 user.beyond-authority}. */
    public void requireMayActOn(Caller caller, User target) {
        if (!mayActOn(caller, target)) {
            throw new OperationException(Kind.FORBIDDEN, "user.beyond-authority", "'" + target.username() + "' holds "
                    + "more than this token does, or is the application superadmin; only the application's "
                    + "superadmin or a wildcard administrator can change this account.")
                    .withConsoleMessage("op.users.error.beyondAuthority");
        }
    }

    /**
     * Whether a token covers every key {@code role} carries in the platform, so handing the role out (as an access
     * tier or through the permissions) gives nobody more than the token holds. Always true for a person: a person's
     * bound is the console's bounded-grant rule, checked by the store-side service.
     */
    public boolean coversRole(Caller caller, String role) {
        if (caller instanceof Caller.Person) {
            return true;
        }
        Set<String> carried = ReservedRoles.isWildcard(role) || ReservedRoles.isMaster(role) ? everyPlatformKey()
                : authorization.effectiveRolePermissionKeys(Realm.APPLICATION, null, role);
        return held(caller).containsAll(carried);
    }

    /** Refuses unless the caller covers {@code role}: {@code 403 role.beyond-authority}. */
    public void requireCovers(Caller caller, String role, String field) {
        if (!coversRole(caller, role)) {
            throw new OperationException(Kind.FORBIDDEN, "role.beyond-authority", "The role '" + role + "' carries a "
                    + "permission this token does not hold.", field, Map.of());
        }
    }

    /**
     * Refuses a token's change of {@code role} while a user beyond its reach holds the role, as an access tier,
     * assigned or through a role that inherits it: {@code 403 role.beyond-authority}. A change of a role changes what
     * every holder may do, so without this a token could do to such a user through the role what it is refused on the
     * user directly. A person is not bounded here.
     */
    public void requireHoldersInReach(Caller caller, String role) {
        if (caller instanceof Caller.Person) {
            return;
        }
        for (User user : users.list()) {
            if (authorization.holdsRole(new RunwayUserDetails(user), null, role) && !mayActOn(caller, user)) {
                throw new OperationException(Kind.FORBIDDEN, "role.beyond-authority", "'" + user.username() + "' holds "
                        + "the role '" + role + "' and more than this token does, so the token cannot change that role; "
                        + "only the application's superadmin or a wildcard administrator can.", "role", Map.of());
            }
        }
    }

    /** Whether a token holds {@code permission}; always true for a person. */
    public boolean coversPermission(Caller caller, Permission permission) {
        return caller instanceof Caller.Person || guard.may(caller, permission, null);
    }

    /** Every declared platform key, capabilities included: what a wildcard administrator passes. */
    private Set<String> everyPlatformKey() {
        Set<String> keys = new HashSet<>();
        for (Permission permission : catalog.all()) {
            if (permission.realm() == Realm.APPLICATION) {
                keys.add(permission.key());
            }
        }
        return keys;
    }

    /** The keys a token holds right now: those on it that pass for its issuer at this moment. */
    Set<String> held(Caller caller) {
        Set<String> keys = new HashSet<>();
        if (caller instanceof Caller.Token token) {
            for (String key : token.principal().permissions()) {
                catalog.find(key).filter(permission -> guard.may(caller, permission, null))
                        .ifPresent(permission -> keys.add(permission.key()));
            }
        }
        return keys;
    }
}
