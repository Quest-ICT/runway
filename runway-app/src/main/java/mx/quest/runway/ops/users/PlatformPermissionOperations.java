package mx.quest.runway.ops.users;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import mx.quest.runway.authz.AuthorizationAdminService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.console.PermissionsMatrixService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/**
 * The platform's roles and permissions, the counterpart of {@link SitePermissionOperations}: which roles each
 * platform user holds, the permissions granted to a user directly, the platform's custom roles with their
 * inheritance, and the permissions added to or taken from a role. Every change goes through
 * {@link AuthorizationAdminService}, the bounded-grant service the console's permissions screen uses, with the
 * caller's acting person (a token's issuer) as the actor.
 *
 * <p><b>Who may.</b> Everything here, reading included, needs {@code MANAGE_APP_USERS}: for a person the application
 * master or a wildcard administrator, as on the console; for a token the capability. The matrix maps who can do what,
 * so reading it is gated like changing it.
 *
 * <p><b>Bounded</b> ({@link PlatformUserAuthorityRules}): a token hands out a role only when it holds every key the
 * role carries, a permission only when it holds it, an inheritance edge only when it holds every key of the inherited
 * role; it takes them away on the same terms; and it changes a user's roles or grants only for a user within its
 * reach. A change of a role changes what every holder of it may do, so a token changes a role (its permissions, its
 * inheritance, deleting it) only while everyone who holds it is within its reach. Every change is written to the platform activity log with the console's action names
 * ({@code permissions.*}). A change is an edge set or removed, so repeating it changes nothing. A dry run checks the
 * caller and the input and stores nothing; the store's own graph checks run only when applied.
 */
@Service
public class PlatformPermissionOperations {

    private final OperationGuard guard;
    private final PlatformUserAuthorityRules rules;
    private final PermissionsMatrixService matrix;
    private final AuthorizationAdminService admin;
    private final PermissionCatalog catalog;
    private final AppUserStore users;
    private final AppActivityLog activity;

    public PlatformPermissionOperations(OperationGuard guard, PlatformUserAuthorityRules rules,
                                        PermissionsMatrixService matrix, AuthorizationAdminService admin,
                                        PermissionCatalog catalog, AppUserStore users, AppActivityLog activity) {
        this.guard = guard;
        this.rules = rules;
        this.matrix = matrix;
        this.admin = admin;
        this.catalog = catalog;
        this.users = users;
        this.activity = activity;
    }

    /** The platform's permissions as the API shows them. */
    public record PlatformPermissionsView(
            @Schema(description = "The platform's users with the roles (access tier included) and direct grants "
                    + "they hold.") List<PlatformUserGrants> users,
            @Schema(description = "Every role that can be assigned: `SYSTEMADMIN`, `SYSTEMOPERATOR` and the custom "
                    + "roles.") List<String> assignableRoles,
            @Schema(description = "Every permission key that can be granted in the platform realm. Capabilities "
                    + "(such as `MANAGE_PLUGINS`) are never among them.") List<String> grantablePermissions,
            @Schema(description = "Each assignable role with the keys it effectively holds (every grantable key for "
                    + "the `SYSTEMADMIN` tier) and, for a custom role, the roles it inherits.")
            List<PlatformRoleView> roles) {
    }

    /** One platform user's roles and direct grants. */
    public record PlatformUserGrants(
            @Schema(description = "The user's principal id.") String id,
            @Schema(description = "The login name.") String username,
            @Schema(description = "The roles held: the access tier and every custom role assigned.")
            List<String> roles,
            @Schema(description = "The permissions granted to the user directly.") List<String> permissions) {
    }

    /** One platform role. */
    public record PlatformRoleView(
            @Schema(description = "The role's name.") String name,
            @Schema(description = "A custom role of the platform (can be deleted and can inherit).") boolean custom,
            @Schema(description = "The `SYSTEMADMIN` tier, which holds every key.") boolean wildcard,
            @Schema(description = "The keys the role effectively holds.") List<String> permissions,
            @Schema(description = "The custom roles it inherits directly.") List<String> inherits) {
    }

    /** The whole matrix. Needs {@code MANAGE_APP_USERS}. */
    public PlatformPermissionsView view(Caller caller) {
        require(caller);
        PermissionsMatrixService.Matrix built = matrix.build(Realm.APPLICATION, null);
        return new PlatformPermissionsView(
                built.users().stream().map(row -> new PlatformUserGrants(row.principalId(), row.username(),
                        row.roles(), row.directPermissions())).toList(),
                built.assignableRoles(),
                built.grantablePermissions().stream().map(Permission::key).toList(),
                built.roles().stream().map(row -> new PlatformRoleView(row.name(), row.custom(), row.wildcard(),
                        row.heldPermissions(), row.inherits())).toList());
    }

    /** Assigns {@code role} to a user ({@code permissions.role-assigned}). */
    public void assignRole(Caller caller, String userId, String role, Mode mode) {
        User target = reachableUser(caller, userId);
        rules.requireCovers(caller, role, "role");
        change(caller, mode, () -> admin.assignRole(caller.actingPerson(), null, target.principalId(), role),
                "permissions.role-assigned", "user=" + target.principalId() + " role=" + role);
    }

    /** Takes {@code role} from a user ({@code permissions.role-revoked}); never the user's access tier. */
    public void revokeRole(Caller caller, String userId, String role, Mode mode) {
        User target = reachableUser(caller, userId);
        rules.requireCovers(caller, role, "role");
        change(caller, mode, () -> admin.revokeRole(caller.actingPerson(), null, target.principalId(), role),
                "permissions.role-revoked", "user=" + target.principalId() + " role=" + role);
    }

    /** Grants a permission to a user directly ({@code permissions.permission-granted}). */
    public void grantPermission(Caller caller, String userId, String key, Mode mode) {
        User target = reachableUser(caller, userId);
        Permission permission = permission(caller, key);
        change(caller, mode, () -> admin.grantPermission(caller.actingPerson(), null, target.principalId(),
                permission), "permissions.permission-granted", "user=" + target.principalId() + " permission=" + key);
    }

    /** Removes a permission granted to a user directly ({@code permissions.permission-revoked}). */
    public void revokePermission(Caller caller, String userId, String key, Mode mode) {
        User target = reachableUser(caller, userId);
        Permission permission = permission(caller, key);
        change(caller, mode, () -> admin.revokePermission(caller.actingPerson(), null, target.principalId(),
                permission), "permissions.permission-revoked", "user=" + target.principalId() + " permission=" + key);
    }

    /** Adds a permission to a role ({@code permissions.role-permission-granted}). */
    public void grantToRole(Caller caller, String role, String key, Mode mode) {
        require(caller);
        Permission permission = permission(caller, key);
        rules.requireHoldersInReach(caller, role);
        change(caller, mode, () -> admin.grantToRole(caller.actingPerson(), null, role, permission),
                "permissions.role-permission-granted", "role=" + role + " permission=" + key);
    }

    /** Takes a permission from a role ({@code permissions.role-permission-revoked}). */
    public void revokeFromRole(Caller caller, String role, String key, Mode mode) {
        require(caller);
        Permission permission = permission(caller, key);
        rules.requireHoldersInReach(caller, role);
        change(caller, mode, () -> admin.revokeFromRole(caller.actingPerson(), null, role, permission),
                "permissions.role-permission-revoked", "role=" + role + " permission=" + key);
    }

    /**
     * Creates a custom role, optionally inheriting existing custom roles ({@code permissions.role-created}). The name
     * is 1 to 64 letters, digits, {@code _} or {@code -}, and must be free.
     */
    public void createRole(Caller caller, String name, List<String> inherits, Mode mode) {
        require(caller);
        Set<String> parents = inherits == null ? Set.of() : new LinkedHashSet<>(inherits);
        for (String parent : parents) {
            rules.requireCovers(caller, parent, "inherits");
        }
        change(caller, mode, () -> admin.createRole(caller.actingPerson(), null, name, Set.of(), parents),
                "permissions.role-created", "role=" + name + (parents.isEmpty() ? "" : " inherits="
                        + String.join(",", parents)));
    }

    /** Deletes a custom role that no other role inherits ({@code permissions.role-deleted}). */
    public void deleteRole(Caller caller, String role, Mode mode) {
        require(caller);
        rules.requireCovers(caller, role, "role"); // its holders lose what it carries: a token takes only what it holds
        rules.requireHoldersInReach(caller, role);
        change(caller, mode, () -> admin.deleteRole(caller.actingPerson(), null, role), "permissions.role-deleted",
                "role=" + role);
    }

    /** Makes {@code role} inherit {@code parent}; a cycle is refused ({@code permissions.role-inherit-added}). */
    public void addInherit(Caller caller, String role, String parent, Mode mode) {
        require(caller);
        rules.requireCovers(caller, parent, "parent");
        rules.requireHoldersInReach(caller, role);
        change(caller, mode, () -> admin.addRoleInherit(caller.actingPerson(), null, role, parent),
                "permissions.role-inherit-added", "role=" + role + " inherits=" + parent);
    }

    /** Removes the edge {@code role → parent} ({@code permissions.role-inherit-removed}). */
    public void removeInherit(Caller caller, String role, String parent, Mode mode) {
        require(caller);
        rules.requireCovers(caller, parent, "parent");
        rules.requireHoldersInReach(caller, role);
        change(caller, mode, () -> admin.removeRoleInherit(caller.actingPerson(), null, role, parent),
                "permissions.role-inherit-removed", "role=" + role + " inherits=" + parent);
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private void require(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_APP_USERS);
    }

    private User reachableUser(Caller caller, String userId) {
        require(caller);
        User target = users.findByPrincipalId(userId == null ? "" : userId).orElseThrow(() ->
                new OperationException(Kind.NOT_FOUND, "user.not-found", "There is no platform user with the id '"
                        + userId + "'."));
        rules.requireMayActOn(caller, target);
        return target;
    }

    private Permission permission(Caller caller, String key) {
        Permission permission = catalog.find(key == null ? "" : key)
                .filter(found -> found.realm() == Realm.APPLICATION)
                .orElseThrow(() -> new OperationException(Kind.UNPROCESSABLE, "permission.not-found", "There is no "
                        + "platform permission '" + key + "'; the matrix lists the grantable ones.", "permission",
                        Map.of()));
        if (!rules.coversPermission(caller, permission)) {
            throw new OperationException(Kind.FORBIDDEN, "permission.beyond-authority", "This token does not hold '"
                    + key + "', so it cannot hand it out or take it away.", "permission", Map.of());
        }
        return permission;
    }

    /**
     * Applies one change through the bounded-grant service and audits it. A dry run runs the same change with its
     * writes skipped ({@link mx.quest.runway.authz.AuthorizationAdminService#dryRun}), so it refuses what the change
     * would refuse, and writes no line.
     */
    private void change(Caller caller, Mode mode, Runnable action, String auditAction, String detail) {
        try {
            if (mode.applies()) {
                action.run();
            } else {
                admin.dryRun(action);
            }
        } catch (AccessDeniedException refused) {
            throw new OperationException(Kind.FORBIDDEN, "permissions.not-allowed", refused.getMessage() + ".");
        } catch (IllegalArgumentException invalid) {
            throw new OperationException(Kind.UNPROCESSABLE, "permissions.invalid", invalid.getMessage() + ".");
        } catch (IllegalStateException conflict) {
            throw new OperationException(Kind.CONFLICT, "permissions.conflict", conflict.getMessage() + ".");
        }
        if (!mode.applies()) {
            return;
        }
        activity.record(caller.auditActor(), auditAction, caller.withAuditDetail(detail));
    }
}
