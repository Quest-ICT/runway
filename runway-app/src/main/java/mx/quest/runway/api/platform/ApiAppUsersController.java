package mx.quest.runway.api.platform;

import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.function.Supplier;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.api.sites.ApiSiteSuperadminsController;
import mx.quest.runway.api.sites.ApiSitesController;
import mx.quest.runway.ops.users.AppUserOperations;
import mx.quest.runway.ops.users.AppUserOperations.AppUserView;
import mx.quest.runway.ops.users.AppUserOperations.Created;
import mx.quest.runway.ops.users.AppUserOperations.NewAppUser;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The platform's users in the admin API: an adapter over {@link AppUserOperations}, which checks the caller, applies
 * the bounded-authority rule and writes the platform activity log itself. Platform tokens only.
 */
@RestController
@Tag(name = "Platform users", description = "The operators who sign in to the application console. Everything here "
        + "needs `MANAGE_APP_USERS`. A token reaches only users who hold nothing the token does not hold, and never "
        + "the pinned application superadmin. Creating a user and setting a password also need `SET_CREDENTIALS`: each "
        + "hands someone a sign-in that outlives the token.")
public class ApiAppUsersController {

    private static final String ID = "The user's id (not the username).";
    private static final String DRY_RUN = ApiPlatformSettingsController.DRY_RUN;
    private static final String KEY = ApiPlatformSettingsController.KEY;
    private static final String BASE = ApiPaths.APP + "/users";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final AppUserOperations operations;
    private final IdempotencyService idempotency;

    public ApiAppUsersController(AppUserOperations operations, IdempotencyService idempotency) {
        this.operations = operations;
        this.idempotency = idempotency;
    }

    @GetMapping(BASE)
    @Operation(summary = "List the platform users", description = "Lists the platform users by username; `manageable` "
            + "says whether this token may act on each. Needs `MANAGE_APP_USERS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of users.")
    public ApiPage<AppUserView> list(
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(caller(authentication)), AppUserView::id, limit, cursor);
    }

    @GetMapping(BASE + "/{id}")
    @Operation(summary = "Read a platform user", description = "Needs `MANAGE_APP_USERS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The user.")
    @ApiResponse(responseCode = "404", description = "`user.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public AppUserView read(@Parameter(description = ID) @PathVariable String id, Authentication authentication) {
        return operations.get(caller(authentication), id);
    }

    /** A new user. */
    @Schema(name = "AppUserCreateBody", description = "A new platform user.")
    public record CreateBody(
            @Schema(description = "The login name; free among the platform's users, ignoring case. It cannot start with "
                    + "`api:`, nor be `system` or `cli`: the audit log writes tokens and the server itself that way.")
            String username,
            @Schema(description = "The first password, chosen by the caller; stored only as a hash and never "
                    + "returned.", accessMode = Schema.AccessMode.WRITE_ONLY) String password,
            @Schema(description = "The access tier: `SYSTEMOPERATOR` (only what is granted) or `SYSTEMADMIN` (every "
                    + "grantable platform permission). The token must hold every key the tier carries.") String tier,
            @Schema(description = "Platform custom roles to assign as well; the token "
                    + "must hold every key each role carries. Optional.") List<String> roles,
            @Schema(description = "The name shown in the console; the username when absent.") String displayName,
            @Schema(description = "A recovery address for \"Forgot your password?\"; optional.") String email) {
        @Override
        public String toString() {
            return "CreateBody[username=" + username + ", password=***, tier=" + tier + ", roles=" + roles + "]";
        }
    }

    @PostMapping(BASE)
    @Operation(summary = "Create a platform user", description = "Creates a user with a password the caller chooses. "
            + "Needs `MANAGE_APP_USERS` and `SET_CREDENTIALS`. Written to the platform activity log as "
            + "`appuser.created`.")
    @ApiResponse(responseCode = "201", description = "Created; the user and the custom roles assigned.",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = Created.class)))
    @ApiResponse(responseCode = "400", description = "`user.invalid-username`, `user.invalid-password`, "
            + "`user.invalid-tier`, `user.invalid-email`, `user.display-name-too-long`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`user.tier-not-allowed`, `role.beyond-authority`, "
            + "or a missing permission.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.username-taken`, `role.assign-failed`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`role.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.write-failed`: the server could not write its user file; nothing was changed.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> create(@RequestBody CreateBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode), () -> {
            Created created = operations.create(caller, new NewAppUser(body.username(), body.password(),
                    body.tier(), body.roles(), body.displayName(), body.email()), mode);
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        });
    }

    /** The documented shape of a change. */
    @Schema(name = "AppUserEditDoc", description = "A change to a platform user. An absent field keeps its value.")
    public record EditDoc(@Schema(description = "The name shown in the console; empty for the username.")
                          String displayName,
                          @Schema(description = "The recovery address; empty for none.") String email,
                          @Schema(description = "The access tier, `SYSTEMOPERATOR` or `SYSTEMADMIN`; not your issuer's "
                                  + "own nor the pinned superadmin's. The token must hold every key of both the old "
                                  + "and the new tier.") String tier) {
    }

    @PatchMapping(BASE + "/{id}")
    @Operation(summary = "Change a platform user",
            description = "Changes the display name, recovery address and access "
            + "tier. A changed recovery address also needs `SET_CREDENTIALS`. Needs `MANAGE_APP_USERS`, and the user "
            + "within reach. Written to the platform activity log as `appuser.updated`.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            content = @Content(schema = @Schema(implementation = EditDoc.class))))
    @ApiResponse(responseCode = "200", description = "The user as changed.")
    @ApiResponse(responseCode = "400", description = "`user.invalid-tier`, `user.invalid-email`, "
            + "`user.display-name-too-long`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, `user.tier-not-allowed`, "
            + "`user.pinned-credentials` and `user.issuer-password` (the recovery address of the pinned superadmin or "
            + "of the token's issuer), or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.self-tier`, `user.pinned-tier`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.write-failed`: the server could not write its user file; nothing was changed.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public AppUserView edit(@Parameter(description = ID) @PathVariable String id, @RequestBody PatchBody body,
                             @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                             Authentication authentication) {
        JsonPatch patch = JsonPatch.of(body, "displayName", "email", "tier");
        return operations.edit(caller(authentication), id, patch.text("displayName"), patch.text("email"),
                patch.text("tier"), Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{id}/suspend")
    @Operation(summary = "Suspend a platform user",
            description = "Refuses sign-in and ends their open sessions on their "
            + "next request; the password is kept. Not the token's issuer nor the pinned superadmin. Needs "
            + "`MANAGE_APP_USERS`, and the user within reach. Written to the platform activity log as "
            + "`appuser.suspended`.")
    @ApiResponse(responseCode = "200", description = "The user as changed.")
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.self-suspend`, `user.pinned-suspend`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.write-failed`: the server could not write its user file; nothing was changed.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public AppUserView suspend(@Parameter(description = ID) @PathVariable String id,
                                @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                Authentication authentication) {
        return operations.setEnabled(caller(authentication), id, false, Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{id}/resume")
    @Operation(summary = "Resume a platform user", description = "Lets a suspended user sign in again with the same "
            + "password. Needs `MANAGE_APP_USERS`, and the user within reach. Written to the platform activity log as "
            + "`appuser.resumed`.")
    @ApiResponse(responseCode = "200", description = "The user as changed.")
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.write-failed`: the server could not write its user file; nothing was changed.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public AppUserView resume(@Parameter(description = ID) @PathVariable String id,
                               @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                               Authentication authentication) {
        return operations.setEnabled(caller(authentication), id, true, Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{id}/reset-password")
    @Operation(summary = "Set a platform user's password", description = "Sets the password to one the caller chooses; "
            + "nothing is generated or returned, and the user's open sessions end on their next request. Not the "
            + "token's issuer (`user.issuer-password`). Needs `MANAGE_APP_USERS` and `SET_CREDENTIALS`, and the "
            + "user within reach. Written to the platform activity log as `appuser.password-reset`.")
    @ApiResponse(responseCode = "200", description = "Set; the user.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = AppUserView.class)))
    @ApiResponse(responseCode = "400", description = "`user.invalid-password`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, `user.pinned-credentials`, "
            + "`user.issuer-password`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.write-failed`: the server could not write its user file; nothing was changed.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> resetPassword(@Parameter(description = ID) @PathVariable String id,
                                           @RequestBody ApiSiteSuperadminsController.PasswordBody body,
                                           @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                           Boolean dryRun,
                                           @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                                   required = false) String key,
                                           Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode),
                () -> ResponseEntity.ok(operations.resetPassword(caller, id, body.password(), mode)));
    }

    @DeleteMapping(BASE + "/{id}/two-factor")
    @Operation(summary = "Remove a platform user's two-factor sign-in", description = "For someone who lost their phone and their "
            + "recovery codes. Their password alone is enough afterwards, or they set it up again where it is required. "
            + "Their open sessions end on their next request, and they are told by mail when mail works. Never the pinned superadmin's, which no token reaches. Needs `MANAGE_APP_USERS` and `SET_CREDENTIALS`, and the user within reach. "
            + "Written to the platform activity log as `appuser.two-factor-removed`.")
    @ApiResponse(responseCode = "200", description = "Removed; the account.")
    @ApiResponse(responseCode = "403", description = "`user.own-two-factor` (the token's issuer), "
            + "`user.beyond-authority`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "There is no such account.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.no-two-factor`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.two-factor-unreadable`: the stored two-factor data could "
            + "not be read or written; nothing was changed, and the server's log says why.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public AppUserView removeTwoFactor(@Parameter(description = ID) @PathVariable String id,
                                       @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                       Authentication authentication) {
        return operations.removeTwoFactor(caller(authentication), id, Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}/provider-links")
    @Operation(summary = "Remove a platform user's links to sign-in providers", description = "They can no longer sign in through a provider until they link "
            + "their account again; an account without a password cannot sign in at all until it gets one. The sessions "
            + "made through a provider end on their next request. Never the token's issuer's own. Needs `MANAGE_APP_USERS` and `SET_CREDENTIALS`, and the user within reach. "
            + "Written to the platform activity log as `appuser.provider-links-removed`.")
    @ApiResponse(responseCode = "200", description = "Removed; the account.")
    @ApiResponse(responseCode = "403", description = "`user.own-provider-links` (the token's issuer), "
            + "`user.beyond-authority`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "There is no such account.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.no-provider-link`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.provider-links-unreadable`: the stored links could "
            + "not be read or written; nothing was changed, and the server's log says why.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public AppUserView removeProviderLinks(@Parameter(description = ID) @PathVariable String id,
                                       @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                       Authentication authentication) {
        return operations.removeProviderLinks(caller(authentication), id, Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}")
    @Operation(summary = "Delete a platform user",
            description = "**Irreversible** except by restoring a backup. Never the "
            + "pinned superadmin. Needs `MANAGE_APP_USERS`, and the user within reach. Written to the platform "
            + "activity log as `appuser.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; the user as they were.")
    @ApiResponse(responseCode = "409", description = "`user.pinned-delete`, `user.self-delete` (the token's issuer).",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.write-failed`: the server could not write its user file; nothing was changed.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public AppUserView delete(@Parameter(description = ID) @PathVariable String id,
                               @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                               Authentication authentication) {
        return operations.delete(caller(authentication), id, Mode.of(dryRun));
    }

    private ResponseEntity<?> once(Caller.Token caller, HttpServletRequest request, String key,
                                   ApiSitesController.Echo echo, Supplier<ResponseEntity<?>> call) {
        return idempotency.run(caller.principal().tokenId(), request.getMethod(), RequestPaths.normalized(request),
                key, echo, call);
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
