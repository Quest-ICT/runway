package mx.quest.runway.ops.users;

import java.util.HashSet;
import java.util.Set;
import mx.quest.runway.authz.AuthorizationService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.console.SiteUserAuthority;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import org.springframework.stereotype.Component;

/**
 * The bounded-authority rule for a site's users and roles, for both kinds of caller: a permission says what a caller may <em>do</em>, never which more powerful account it may reach.
 *
 * <p><b>A person</b> is answered exactly as the console always has ({@link SiteUserAuthority}): the site's superadmin
 * and its administrators reach every user of the site; anyone else only users who are not administrators and hold
 * no permission the person does not hold.
 *
 * <p><b>A token</b> is bounded by what <em>it</em> holds, never by its issuer's rank: its held set is the keys on the
 * token that pass for the issuer at the moment of the call. A token reaches a user only when that user holds no key
 * outside the token's held set (an administrator holds every grantable key of the site, so only a token that holds
 * all of them reaches one), and never a superadmin. The same rule bounds what a token may hand out: an access tier
 * or role only when the token holds every key the role carries, a permission only when the token holds it. Without
 * it a narrow token holding {@code SET_SITE_CREDENTIALS} could make or take over an administrator's account, sign in
 * to the console and issue itself a wider token.
 */
@Component
public class SiteUserAuthorityRules {

    private final OperationGuard guard;
    private final AuthorizationService authorization;
    private final PermissionCatalog catalog;
    private final SiteUserAuthority people;
    private final SiteUserStore users;

    public SiteUserAuthorityRules(OperationGuard guard, AuthorizationService authorization, PermissionCatalog catalog,
                                  SiteUserAuthority people, SiteUserStore users) {
        this.users = users;
        this.guard = guard;
        this.authorization = authorization;
        this.catalog = catalog;
        this.people = people;
    }

    /**
     * Whether the caller manages the site with an administrator's power: a person who is its superadmin or an
     * administrator; a token that holds {@code MANAGE_ROLES} (which only such an issuer can put on a token).
     */
    public boolean isSiteAdmin(Caller caller, String siteId) {
        return switch (caller) {
            case Caller.Person person -> people.isSiteAdmin(person.user(), siteId);
            case Caller.Token ignored -> guard.may(caller, Permissions.MANAGE_ROLES, siteId);
        };
    }

    /** Whether the caller may act on {@code target} (edit, suspend, resume, reset its password, delete it). */
    public boolean mayActOn(Caller caller, String siteId, User target) {
        return switch (caller) {
            case Caller.Person person -> people.mayActOn(person.user(), siteId, target);
            case Caller.Token ignored -> {
                if (target == null || target.realm() != Realm.TENANT || target.master()) {
                    yield false;
                }
                RunwayUserDetails subject = new RunwayUserDetails(target);
                if (authorization.isMaster(subject, siteId)) {
                    yield false;
                }
                Set<String> theirs = authorization.isWildcard(subject, siteId)
                        ? everySiteKey()
                        : authorization.effectivePermissionKeys(subject, siteId);
                yield held(caller, siteId).containsAll(theirs);
            }
        };
    }

    /**
     * Refuses unless the caller may act on {@code target}: {@code 403 user.beyond-authority}.
     */
    public void requireMayActOn(Caller caller, String siteId, User target) {
        if (!mayActOn(caller, siteId, target)) {
            throw new OperationException(Kind.FORBIDDEN, "user.beyond-authority", "'" + target.username() + "' holds "
                    + "more than " + (caller instanceof Caller.Token ? "this token does" : "you do")
                    + "; only the site's administrators can change this account.")
                    .withConsoleMessage("op.users.error.beyondAuthority");
        }
    }

    /**
     * Whether a token covers every key {@code role} carries in the site, so that handing the role out (as an access
     * tier, at creation or through the permissions) gives nobody more than the token holds. Always true for a
     * person: a person's bound is the console's bounded-grant rule, checked by the store-side service.
     */
    public boolean coversRole(Caller caller, String siteId, String role) {
        if (caller instanceof Caller.Person) {
            return true;
        }
        Set<String> carried = mx.quest.runway.authz.ReservedRoles.isWildcard(role)
                || mx.quest.runway.authz.ReservedRoles.isMaster(role)
                ? everySiteKey() : authorization.effectiveRolePermissionKeys(Realm.TENANT, siteId, role);
        return held(caller, siteId).containsAll(carried);
    }

    /**
     * Every key a site administrator passes: each declared site permission, the capabilities included (a wildcard
     * person passes them all, not only the grantable ones). A token reaches or makes an administrator only when it
     * holds every one of them, or the administrator's account would give it the capabilities it was denied.
     */
    private Set<String> everySiteKey() {
        Set<String> keys = new HashSet<>();
        for (Permission permission : catalog.all()) {
            if (permission.realm() == Realm.TENANT) {
                keys.add(permission.key());
            }
        }
        return keys;
    }

    /**
     * Refuses a token's change of {@code role} while a user beyond its reach holds the role, as an access tier,
     * assigned or through a role that inherits it: {@code 403 role.beyond-authority}. A change of a role changes what
     * every holder may do, so without this a token could do to such a user through the role what it is refused on the
     * user directly. A person is not bounded here.
     */
    public void requireHoldersInReach(Caller caller, String siteId, String role) {
        if (caller instanceof Caller.Person) {
            return;
        }
        for (User user : users.list(siteId)) {
            if (authorization.holdsRole(new RunwayUserDetails(user), siteId, role)
                    && !mayActOn(caller, siteId, user)) {
                throw new OperationException(Kind.FORBIDDEN, "role.beyond-authority", "'" + user.username() + "' holds "
                        + "the role '" + role + "' and more than this token does, so the token cannot change that role; "
                        + "only the site's administrators can.", "role", java.util.Map.of());
            }
        }
    }

    /** Whether a token holds {@code permission}; always true for a person (see {@link #coversRole}). */
    public boolean coversPermission(Caller caller, String siteId, Permission permission) {
        return caller instanceof Caller.Person || guard.may(caller, permission, siteId);
    }

    /**
     * The keys a token holds right now: those on the token that pass for its issuer at this moment. Empty for a
     * person, whose bound this class never computes as a set.
     */
    Set<String> held(Caller caller, String siteId) {
        Set<String> keys = new HashSet<>();
        if (caller instanceof Caller.Token token) {
            for (String key : token.principal().permissions()) {
                catalog.find(key).filter(permission -> guard.may(caller, permission, siteId))
                        .ifPresent(permission -> keys.add(permission.key()));
            }
        }
        return keys;
    }
}
