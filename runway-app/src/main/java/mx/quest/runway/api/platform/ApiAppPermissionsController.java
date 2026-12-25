package mx.quest.runway.api.platform;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.api.sites.ApiSitesController;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.users.PlatformPermissionOperations;
import mx.quest.runway.ops.users.PlatformPermissionOperations.PlatformPermissionsView;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The platform's roles and permissions in the admin API: an adapter over {@link PlatformPermissionOperations}, which
 * checks the caller, applies the bounded-authority rule and writes the platform activity log itself.
 */
@RestController
@Tag(name = "Platform roles and permissions", description = "Who holds which role and permission on the platform, "
        + "the platform's custom roles and what each role carries. Everything here needs `MANAGE_APP_USERS`. A token "
        + "hands out only what it holds itself, and changes only users within its reach.")
public class ApiAppPermissionsController {

    private static final String USER_ID = "The user's id (not the username).";
    private static final String ROLE = "A role's name: `SYSTEMADMIN`, `SYSTEMOPERATOR` or a custom role of the "
            + "platform.";
    private static final String CUSTOM_ROLE = "A custom role's name.";
    private static final String KEY_PARAM = "A permission key from `grantablePermissions`. A plugin's key contains "
            + "`|`, sent percent-encoded as `%7C`.";
    private static final String DRY_RUN = ApiPlatformSettingsController.DRY_RUN;
    private static final String BASE = ApiPaths.APP;
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;
    private static final String ROLE_REFUSALS = "`auth.forbidden`; `permission.beyond-authority` or "
            + "`role.beyond-authority`: the change touches a permission the token does not hold, or a user who holds the "
            + "role holds more than the token does (a change of a role reaches every holder).";
    private static final String REFUSALS = "`permissions.not-allowed`, `permission.beyond-authority`, "
            + "`role.beyond-authority`, `user.beyond-authority`, or a missing permission.";

    private final PlatformPermissionOperations operations;
    private final IdempotencyService idempotency;

    public ApiAppPermissionsController(PlatformPermissionOperations operations, IdempotencyService idempotency) {
        this.operations = operations;
        this.idempotency = idempotency;
    }

    @GetMapping(BASE + "/permissions")
    @Operation(summary = "Read the platform's roles and permissions",
            description = "Every user with the roles and direct "
            + "grants they hold, every assignable role with the keys it effectively holds, and every grantable key. "
            + "Needs `MANAGE_APP_USERS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The matrix.")
    public PlatformPermissionsView read(Authentication authentication) {
        return operations.view(caller(authentication));
    }

    @PutMapping(BASE + "/users/{userId}/roles/{role}")
    @Operation(summary = "Assign a role to a user", description = "Needs `MANAGE_APP_USERS`; the token must hold every "
            + "key the role carries. Written to the platform activity log as `permissions.role-assigned`.")
    @ApiResponse(responseCode = "200", description = "The matrix after the change; for a dry run, as it still is.")
    @ApiResponse(responseCode = "403", description = REFUSALS, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`permissions.invalid`: no such role.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PlatformPermissionsView assignRole(@Parameter(description = USER_ID) @PathVariable String userId,
                                      @Parameter(description = ROLE) @PathVariable String role,
                                      @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                      Authentication authentication) {
        Caller.Token caller = caller(authentication);
        operations.assignRole(caller, userId, role, Mode.of(dryRun));
        return operations.view(caller);
    }

    @DeleteMapping(BASE + "/users/{userId}/roles/{role}")
    @Operation(summary = "Take a role from a user", description = "Not the user's access tier, which is changed on "
            + "the user. Needs `MANAGE_APP_USERS`; the token must hold every key the role carries. Written to the "
            + "platform activity log as `permissions.role-revoked`.")
    @ApiResponse(responseCode = "200", description = "The matrix after the change; for a dry run, as it still is.")
    @ApiResponse(responseCode = "403", description = REFUSALS, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PlatformPermissionsView revokeRole(@Parameter(description = USER_ID) @PathVariable String userId,
                                      @Parameter(description = ROLE) @PathVariable String role,
                                      @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                      Authentication authentication) {
        Caller.Token caller = caller(authentication);
        operations.revokeRole(caller, userId, role, Mode.of(dryRun));
        return operations.view(caller);
    }

    @PutMapping(BASE + "/users/{userId}/permissions/{key}")
    @Operation(summary = "Grant a permission to a user",
            description = "Needs `MANAGE_APP_USERS`; the token must hold the "
            + "key. Written to the platform activity log as `permissions.permission-granted`.")
    @ApiResponse(responseCode = "200", description = "The matrix after the change; for a dry run, as it still is.")
    @ApiResponse(responseCode = "422", description = "`permission.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PlatformPermissionsView grantPermission(@Parameter(description = USER_ID) @PathVariable String userId,
                                           @Parameter(description = KEY_PARAM) @PathVariable String key,
                                           @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                           Boolean dryRun, Authentication authentication) {
        Caller.Token caller = caller(authentication);
        operations.grantPermission(caller, userId, key, Mode.of(dryRun));
        return operations.view(caller);
    }

    @DeleteMapping(BASE + "/users/{userId}/permissions/{key}")
    @Operation(summary = "Remove a permission granted to a user", description = "Removes a direct grant; what the "
            + "user's roles carry is unchanged. Needs `MANAGE_APP_USERS`; the token must hold the key. Written to the "
            + "platform activity log as `permissions.permission-revoked`.")
    @ApiResponse(responseCode = "200", description = "The matrix after the change; for a dry run, as it still is.")
    @ApiResponse(responseCode = "404", description = "`user.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PlatformPermissionsView revokePermission(@Parameter(description = USER_ID) @PathVariable String userId,
                                            @Parameter(description = KEY_PARAM) @PathVariable String key,
                                            @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                            Boolean dryRun, Authentication authentication) {
        Caller.Token caller = caller(authentication);
        operations.revokePermission(caller, userId, key, Mode.of(dryRun));
        return operations.view(caller);
    }

    /** A new custom role. */
    @Schema(name = "AppRoleBody", description = "A new custom role.")
    public record RoleBody(
            @Schema(description = "1 to 64 letters, digits, `_` or `-`; not a reserved or existing role's name.")
            String name,
            @Schema(description = "Existing custom roles it inherits; the token must hold every key of each. "
                    + "Optional.") List<String> inherits) {
    }

    @PostMapping(BASE + "/roles")
    @Operation(summary = "Create a custom role", description = "Creates a role that carries no permission of its own "
            + "yet. Needs `MANAGE_APP_USERS`. Written to the platform activity log as `permissions.role-created`.")
    @ApiResponse(responseCode = "201", description = "Created; the matrix after the change (for a dry run, as it still is).", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = PlatformPermissionsView.class)))
    @ApiResponse(responseCode = "422", description = "`permissions.invalid`: a malformed or taken name, or an unknown "
            + "role inherited.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> createRole(@RequestBody RoleBody body,
                                        @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                        Boolean dryRun,
                                        @Parameter(description = ApiPlatformSettingsController.KEY) @RequestHeader(
                                                name = "Idempotency-Key", required = false) String key,
                                        Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request), key,
                new ApiSitesController.Echo(body, mode), () -> {
                    operations.createRole(caller, body.name(), body.inherits(), mode);
                    return ResponseEntity.status(HttpStatus.CREATED).body(operations.view(caller));
                });
    }

    @DeleteMapping(BASE + "/roles/{role}")
    @Operation(summary = "Delete a custom role", description = "Refused while another role inherits it. Users who "
            + "held it lose what it carried. Needs `MANAGE_APP_USERS`. Written to the platform activity log as "
            + "`permissions.role-deleted`.")
    @ApiResponse(responseCode = "200", description = "The matrix after the change; for a dry run, as it still is.")
    @ApiResponse(responseCode = "403", description = ROLE_REFUSALS, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`permissions.invalid`: not a custom role, or still inherited.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public PlatformPermissionsView deleteRole(@Parameter(description = CUSTOM_ROLE) @PathVariable String role,
                                      @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                      Authentication authentication) {
        Caller.Token caller = caller(authentication);
        operations.deleteRole(caller, role, Mode.of(dryRun));
        return operations.view(caller);
    }

    @PutMapping(BASE + "/roles/{role}/permissions/{key}")
    @Operation(summary = "Add a permission to a role", description = "Every holder of the role gains it. Not on "
            + "`SYSTEMADMIN`, which holds every key already. Needs `MANAGE_APP_USERS`; the token must hold the key. "
            + "Written to the platform activity log as `permissions.role-permission-granted`.")
    @ApiResponse(responseCode = "200", description = "The matrix after the change; for a dry run, as it still is.")
    @ApiResponse(responseCode = "403", description = ROLE_REFUSALS, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`permissions.invalid`: no such role, or one that cannot be "
            + "changed; `permission.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PlatformPermissionsView grantToRole(@Parameter(description = ROLE) @PathVariable String role,
                                       @Parameter(description = KEY_PARAM) @PathVariable String key,
                                       @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                       Boolean dryRun, Authentication authentication) {
        Caller.Token caller = caller(authentication);
        operations.grantToRole(caller, role, key, Mode.of(dryRun));
        return operations.view(caller);
    }

    @DeleteMapping(BASE + "/roles/{role}/permissions/{key}")
    @Operation(summary = "Take a permission from a role", description = "Every holder of the role loses it, unless "
            + "granted another way. Needs `MANAGE_APP_USERS`; the token must hold the key. Written to the platform "
            + "activity log as `permissions.role-permission-revoked`.")
    @ApiResponse(responseCode = "200", description = "The matrix after the change; for a dry run, as it still is.")
    @ApiResponse(responseCode = "403", description = ROLE_REFUSALS, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`permissions.invalid`: no such role, or one that cannot be "
            + "changed; `permission.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PlatformPermissionsView revokeFromRole(@Parameter(description = ROLE) @PathVariable String role,
                                          @Parameter(description = KEY_PARAM) @PathVariable String key,
                                          @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                          Boolean dryRun, Authentication authentication) {
        Caller.Token caller = caller(authentication);
        operations.revokeFromRole(caller, role, key, Mode.of(dryRun));
        return operations.view(caller);
    }

    @PutMapping(BASE + "/roles/{role}/inherits/{parent}")
    @Operation(summary = "Make a custom role inherit another", description = "Holders of `role` gain what `parent` "
            + "carries; a cycle is refused. Needs `MANAGE_APP_USERS`; the token must hold every key of `parent`. "
            + "Written to the platform activity log as `permissions.role-inherit-added`.")
    @ApiResponse(responseCode = "200", description = "The matrix after the change; for a dry run, as it still is.")
    @ApiResponse(responseCode = "403", description = ROLE_REFUSALS, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`permissions.invalid`: no such role, or one that cannot be "
            + "changed; `permission.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`permissions.conflict`: the edge would make a cycle.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public PlatformPermissionsView addInherit(@Parameter(description = CUSTOM_ROLE) @PathVariable String role,
                                      @Parameter(description = "The custom role to inherit.") @PathVariable
                                      String parent,
                                      @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                      Authentication authentication) {
        Caller.Token caller = caller(authentication);
        operations.addInherit(caller, role, parent, Mode.of(dryRun));
        return operations.view(caller);
    }

    @DeleteMapping(BASE + "/roles/{role}/inherits/{parent}")
    @Operation(summary = "Stop a custom role inheriting another",
            description = "Needs `MANAGE_APP_USERS`. Written to the "
            + "platform activity log as `permissions.role-inherit-removed`.")
    @ApiResponse(responseCode = "200", description = "The matrix after the change; for a dry run, as it still is.")
    @ApiResponse(responseCode = "403", description = ROLE_REFUSALS, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`permissions.invalid`: no such role, or one that cannot be "
            + "changed; `permission.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PlatformPermissionsView removeInherit(@Parameter(description = CUSTOM_ROLE) @PathVariable String role,
                                         @Parameter(description = "The inherited custom role.") @PathVariable
                                         String parent,
                                         @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                         Boolean dryRun, Authentication authentication) {
        Caller.Token caller = caller(authentication);
        operations.removeInherit(caller, role, parent, Mode.of(dryRun));
        return operations.view(caller);
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
