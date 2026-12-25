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
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/**
 * A site's roles and permissions: which roles each user holds, the
 * permissions granted to a user directly, the site's custom roles with their inheritance, and the permissions added
 * to or taken from a role. For the admin API; every change goes through {@link AuthorizationAdminService}, the same
 * bounded-grant service the console's permissions screen uses, with the caller's acting person (a token's issuer) as
 * the actor.
 *
 * <p><b>Who may.</b> Everything here, reading included, needs {@code MANAGE_ROLES}: for a person the site's
 * superadmin or an administrator, as on the console; for a token the capability, which only such an issuer can put on
 * it. The whole matrix is sensitive (it maps who can do what), so reading it is gated like changing it.
 *
 * <p><b>Bounded.</b> On top of the store-side rule, a token hands out only what it holds
 * ({@link SiteUserAuthorityRules}): a role only when it holds every key the role carries, a permission (to a user or
 * a role) only when it holds it, an inheritance edge only when it holds every key of the inherited role; it takes
 * them away (deleting a role, removing an edge) on the same terms; and it changes a user's roles or grants only for a
 * user within its reach. A change of a role changes what every holder of it may do, so a token changes a role (its
 * permissions, its inheritance, deleting it) only while everyone who holds it is within its reach. Every change is
 * written to the site's audit log with the console's action names ({@code permissions.*}).
 *
 * <p>Each change is an edge set or removed, so repeating it changes nothing (PUT and DELETE in the API). A dry run
 * checks the caller and the input and stores nothing; the store's own graph checks (a cycle, a role still inherited)
 * run only when the change is applied.
 */
@Service
public class SitePermissionOperations {

    private final OperationGuard guard;
    private final SiteUserAuthorityRules rules;
    private final PermissionsMatrixService matrix;
    private final AuthorizationAdminService admin;
    private final PermissionCatalog catalog;
    private final SiteUserStore users;
    private final SiteLogService siteLog;

    public SitePermissionOperations(OperationGuard guard, SiteUserAuthorityRules rules, PermissionsMatrixService matrix,
                                    AuthorizationAdminService admin, PermissionCatalog catalog, SiteUserStore users,
                                    SiteLogService siteLog) {
        this.guard = guard;
        this.rules = rules;
        this.matrix = matrix;
        this.admin = admin;
        this.catalog = catalog;
        this.users = users;
        this.siteLog = siteLog;
    }

    /**
     * The site's permissions as the API shows them.
     *
     * @param users                the site's users with the roles (access tier included) and direct grants they hold
     * @param assignableRoles      every role that can be assigned: {@code ADMIN}, {@code OPERATOR} and the custom roles
     * @param grantablePermissions every permission key that can be granted in the site realm
     * @param roles                each assignable role with the keys it effectively holds (all grantable keys for the
     *                             {@code ADMIN} tier) and, for a custom role, the roles it inherits
     */
    public record PermissionsView(
            @Schema(description = "The site's users with the roles (access tier included) and direct grants they hold.")
                    List<UserGrants> users,
            @Schema(description = "Every role that can be assigned: `ADMIN`, `OPERATOR` and the custom roles.")
                    List<String> assignableRoles,
            @Schema(description = "Every permission key that can be granted in the site realm.")
                    List<String> grantablePermissions,
            @Schema(description = "Each assignable role with the keys it effectively holds (all grantable keys for "
                    + "the `ADMIN` tier) and, for a custom role, the roles it inherits.") List<RoleView> roles) {
    }

    /**
     * @param id          the user's principal id
     * @param username    the login name
     * @param roles       the roles held: the access tier and every custom role assigned
     * @param permissions the permissions granted to the user directly
     */
    public record UserGrants(
            @Schema(description = "The user's principal id.") String id,
            @Schema(description = "The login name.") String username,
            @Schema(description = "The roles held: the access tier and every custom role assigned.")
                    List<String> roles,
            @Schema(description = "The permissions granted to the user directly.") List<String> permissions) {
    }

    /**
     * @param name        the role's name
     * @param custom      a custom role of this site (can be deleted and can inherit)
     * @param wildcard    the {@code ADMIN} tier, which holds every key
     * @param permissions the keys the role effectively holds
     * @param inherits    the custom roles it inherits directly
     */
    public record RoleView(
            @Schema(description = "The role's name.") String name,
            @Schema(description = "A custom role of this site (can be deleted and can inherit).") boolean custom,
            @Schema(description = "The `ADMIN` tier, which holds every key.") boolean wildcard,
            @Schema(description = "The keys the role effectively holds.") List<String> permissions,
            @Schema(description = "The custom roles it inherits directly.") List<String> inherits) {
    }

    /** The whole matrix. Needs {@code MANAGE_ROLES}. */
    public PermissionsView view(Caller caller, String siteId) {
        require(caller, siteId);
        PermissionsMatrixService.Matrix built = matrix.build(Realm.TENANT, siteId);
        return new PermissionsView(
                built.users().stream().map(row -> new UserGrants(row.principalId(), row.username(), row.roles(),
                        row.directPermissions())).toList(),
                built.assignableRoles(),
                built.grantablePermissions().stream().map(Permission::key).toList(),
                built.roles().stream().map(row -> new RoleView(row.name(), row.custom(), row.wildcard(),
                        row.heldPermissions(), row.inherits())).toList());
    }

    /** Assigns {@code role} to a user ({@code permissions.role-assigned}). */
    public void assignRole(Caller caller, String siteId, String userId, String role, Mode mode) {
        User target = reachableUser(caller, siteId, userId);
        requireCovers(caller, siteId, role);
        change(caller, siteId, mode, () -> admin.assignRole(caller.actingPerson(), siteId, target.principalId(), role),
                "permissions.role-assigned", "user=" + target.principalId() + " role=" + role);
    }

    /** Takes {@code role} from a user ({@code permissions.role-revoked}); never the user's access tier. */
    public void revokeRole(Caller caller, String siteId, String userId, String role, Mode mode) {
        User target = reachableUser(caller, siteId, userId);
        requireCovers(caller, siteId, role);
        change(caller, siteId, mode, () -> admin.revokeRole(caller.actingPerson(), siteId, target.principalId(), role),
                "permissions.role-revoked", "user=" + target.principalId() + " role=" + role);
    }

    /** Grants a permission to a user directly ({@code permissions.permission-granted}). */
    public void grantPermission(Caller caller, String siteId, String userId, String key, Mode mode) {
        User target = reachableUser(caller, siteId, userId);
        Permission permission = permission(caller, siteId, key);
        change(caller, siteId, mode, () -> admin.grantPermission(caller.actingPerson(), siteId, target.principalId(),
                permission), "permissions.permission-granted", "user=" + target.principalId() + " permission=" + key);
    }

    /** Removes a permission granted to a user directly ({@code permissions.permission-revoked}). */
    public void revokePermission(Caller caller, String siteId, String userId, String key, Mode mode) {
        User target = reachableUser(caller, siteId, userId);
        Permission permission = permission(caller, siteId, key);
        change(caller, siteId, mode, () -> admin.revokePermission(caller.actingPerson(), siteId,
                target.principalId(), permission), "permissions.permission-revoked",
                "user=" + target.principalId() + " permission=" + key);
    }

    /** Adds a permission to a role ({@code permissions.role-permission-granted}). */
    public void grantToRole(Caller caller, String siteId, String role, String key, Mode mode) {
        require(caller, siteId);
        Permission permission = permission(caller, siteId, key);
        rules.requireHoldersInReach(caller, siteId, role);
        change(caller, siteId, mode, () -> admin.grantToRole(caller.actingPerson(), siteId, role, permission),
                "permissions.role-permission-granted", "role=" + role + " permission=" + key);
    }

    /** Takes a permission from a role ({@code permissions.role-permission-revoked}). */
    public void revokeFromRole(Caller caller, String siteId, String role, String key, Mode mode) {
        require(caller, siteId);
        Permission permission = permission(caller, siteId, key);
        rules.requireHoldersInReach(caller, siteId, role);
        change(caller, siteId, mode, () -> admin.revokeFromRole(caller.actingPerson(), siteId, role, permission),
                "permissions.role-permission-revoked", "role=" + role + " permission=" + key);
    }

    /**
     * Creates a custom role, optionally inheriting existing custom roles ({@code permissions.role-created}). The name
     * is 1 to 64 letters, digits, {@code _} or {@code -}, and must be free.
     */
    public void createRole(Caller caller, String siteId, String name, List<String> inherits, Mode mode) {
        require(caller, siteId);
        Set<String> parents = inherits == null ? Set.of() : new LinkedHashSet<>(inherits);
        for (String parent : parents) {
            requireCovers(caller, siteId, parent);
        }
        change(caller, siteId, mode, () -> admin.createRole(caller.actingPerson(), siteId, name, Set.of(), parents),
                "permissions.role-created", "role=" + name + (parents.isEmpty() ? "" : " inherits="
                        + String.join(",", parents)));
    }

    /** Deletes a custom role that no other role inherits ({@code permissions.role-deleted}). */
    public void deleteRole(Caller caller, String siteId, String role, Mode mode) {
        require(caller, siteId);
        requireCovers(caller, siteId, role); // its holders lose what it carries: a token takes away only what it holds
        rules.requireHoldersInReach(caller, siteId, role);
        change(caller, siteId, mode, () -> admin.deleteRole(caller.actingPerson(), siteId, role),
                "permissions.role-deleted", "role=" + role);
    }

    /** Makes {@code role} inherit {@code parent}; a cycle is refused ({@code permissions.role-inherit-added}). */
    public void addInherit(Caller caller, String siteId, String role, String parent, Mode mode) {
        require(caller, siteId);
        requireCovers(caller, siteId, parent);
        rules.requireHoldersInReach(caller, siteId, role);
        change(caller, siteId, mode, () -> admin.addRoleInherit(caller.actingPerson(), siteId, role, parent),
                "permissions.role-inherit-added", "role=" + role + " inherits=" + parent);
    }

    /** Removes the edge {@code role → parent} ({@code permissions.role-inherit-removed}). */
    public void removeInherit(Caller caller, String siteId, String role, String parent, Mode mode) {
        require(caller, siteId);
        requireCovers(caller, siteId, parent);
        rules.requireHoldersInReach(caller, siteId, role);
        change(caller, siteId, mode, () -> admin.removeRoleInherit(caller.actingPerson(), siteId, role, parent),
                "permissions.role-inherit-removed", "role=" + role + " inherits=" + parent);
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private void require(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.MANAGE_ROLES);
    }

    private User reachableUser(Caller caller, String siteId, String userId) {
        require(caller, siteId);
        User target = users.findByPrincipalId(siteId, userId == null ? "" : userId).orElseThrow(() ->
                new OperationException(Kind.NOT_FOUND, "user.not-found", "There is no user with the id '" + userId
                        + "' on this site."));
        rules.requireMayActOn(caller, siteId, target);
        return target;
    }

    private void requireCovers(Caller caller, String siteId, String role) {
        if (!rules.coversRole(caller, siteId, role)) {
            throw new OperationException(Kind.FORBIDDEN, "role.beyond-authority", "The role '" + role + "' carries a "
                    + "permission this token does not hold.", "role", Map.of());
        }
    }

    private Permission permission(Caller caller, String siteId, String key) {
        Permission permission = catalog.find(key == null ? "" : key).filter(found -> found.realm() == Realm.TENANT)
                .orElseThrow(() -> new OperationException(Kind.UNPROCESSABLE, "permission.not-found", "There is no "
                        + "site permission '" + key + "'; the matrix lists the grantable ones.", "permission",
                        Map.of()));
        if (!rules.coversPermission(caller, siteId, permission)) {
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
    private void change(Caller caller, String siteId, Mode mode, Runnable action, String auditAction, String detail) {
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
        siteLog.auditNow(siteId, caller.auditActor(), auditAction, caller.withAuditDetail(detail));
    }
}
