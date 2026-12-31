package mx.quest.runway.api.sites;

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
import mx.quest.runway.ops.sites.SiteDashboardOperations;
import mx.quest.runway.ops.sites.SiteDashboardOperations.SiteDashboard;
import mx.quest.runway.ops.users.SiteUserOperations;
import mx.quest.runway.ops.users.SiteUserOperations.Created;
import mx.quest.runway.ops.users.SiteUserOperations.NewSiteUser;
import mx.quest.runway.ops.users.SiteUserOperations.SiteUserView;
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
 * A site's users and its dashboard in the admin API: an adapter over
 * {@link SiteUserOperations} and {@link SiteDashboardOperations}, which check the caller, apply the bounded-authority
 * rule and write the site's audit log themselves. Site tokens only.
 */
@RestController
@Tag(name = "Site users", description = "The people who sign in to one site's console, below its superadmins. A "
        + "token reaches only users who hold nothing the token does not hold, and never a superadmin. Creating a "
        + "user and setting a password also need `SET_SITE_CREDENTIALS`: each hands someone a sign-in that outlives "
        + "the token.")
public class ApiSiteUsersController {

    private static final String SITE_ID = "The site's id; it must be the token's own site.";
    private static final String ID = "The user's id (not the username).";
    private static final String DRY_RUN = ApiSitesController.DRY_RUN;
    private static final String KEY = ApiSitesController.KEY;
    private static final String BASE = ApiPaths.SITES + "/{siteId}/users";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final SiteUserOperations operations;
    private final SiteDashboardOperations dashboards;
    private final IdempotencyService idempotency;

    public ApiSiteUsersController(SiteUserOperations operations, SiteDashboardOperations dashboards,
                                  IdempotencyService idempotency) {
        this.operations = operations;
        this.dashboards = dashboards;
        this.idempotency = idempotency;
    }

    @GetMapping(ApiPaths.SITES + "/{siteId}/dashboard")
    @Operation(summary = "Read the site's dashboard", description = "The counts the site console's home shows and the "
            + "plugin cards the token may see. Any token of the site. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The dashboard.")
    public SiteDashboard dashboard(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                   Authentication authentication) {
        return dashboards.dashboard(caller(authentication), siteId);
    }

    @GetMapping(BASE)
    @Operation(summary = "List the site's users", description = "Lists the site's users by username; `manageable` "
            + "says whether this token may act on each. Needs `MANAGE_USERS` or `DELETE_USERS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of users.")
    public ApiPage<SiteUserView> list(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(caller(authentication), siteId).users(), SiteUserView::id, limit, cursor);
    }

    @GetMapping(BASE + "/{id}")
    @Operation(summary = "Read a site user", description = "Needs `MANAGE_USERS` or `DELETE_USERS`. Changes "
            + "nothing.")
    @ApiResponse(responseCode = "200", description = "The user.")
    @ApiResponse(responseCode = "404", description = "`user.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public SiteUserView read(@Parameter(description = SITE_ID) @PathVariable String siteId,
                             @Parameter(description = ID) @PathVariable String id, Authentication authentication) {
        return operations.get(caller(authentication), siteId, id);
    }

    /** A new user. */
    @Schema(name = "SiteUserCreateBody", description = "A new site user.")
    public record CreateBody(
            @Schema(description = "The login name; free among the site's users and superadmins, ignoring case. It cannot start with "
                    + "`api:`, nor be `system` or `cli`: the audit log writes tokens and the server itself that way.")
            String username,
            @Schema(description = "The first password, chosen by the caller; stored only as a hash and never "
                    + "returned.", accessMode = Schema.AccessMode.WRITE_ONLY) String password,
            @Schema(description = "The access tier: `OPERATOR` (only what is granted) or `ADMIN` (everything on the "
                    + "site). The token must hold every key the tier carries.") String tier,
            @Schema(description = "Custom roles of the site to assign as well; needs `MANAGE_ROLES`, and the token "
                    + "must hold every key each role carries. Optional.") List<String> roles,
            @Schema(description = "The name shown in the console; the username when absent.") String displayName,
            @Schema(description = "A recovery address for \"Forgot your password?\"; optional.") String email) {
        @Override
        public String toString() {
            return "CreateBody[username=" + username + ", password=***, tier=" + tier + ", roles=" + roles + "]";
        }
    }

    @PostMapping(BASE)
    @Operation(summary = "Create a site user", description = "Creates a user with a password the caller chooses. "
            + "Needs `MANAGE_USERS` and `SET_SITE_CREDENTIALS`. Written to the site's audit log as `user.created`.")
    @ApiResponse(responseCode = "201", description = "Created; the user and the custom roles assigned.",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = Created.class)))
    @ApiResponse(responseCode = "400", description = "`user.invalid-username`, `user.invalid-password`, "
            + "`user.invalid-tier`, `user.invalid-email`, `user.display-name-too-long`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`user.tier-not-allowed`, `user.roles-admin-only`, "
            + "`role.beyond-authority`, or a missing permission.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.username-taken`, `role.assign-failed`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`role.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> create(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                    @RequestBody CreateBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode), () -> {
            Created created = operations.create(caller, siteId, new NewSiteUser(body.username(), body.password(),
                    body.tier(), body.roles(), body.displayName(), body.email()), mode);
            return ResponseEntity.status(HttpStatus.CREATED).body(created);
        });
    }

    /** The documented shape of a change. */
    @Schema(name = "SiteUserEditDoc", description = "A change to a site user. An absent field keeps its value.")
    public record EditDoc(@Schema(description = "The name shown in the console; empty for the username.")
                          String displayName,
                          @Schema(description = "The recovery address; empty for none.") String email,
                          @Schema(description = "The access tier, `OPERATOR` or `ADMIN`; not your issuer's own. The "
                                  + "token must hold every key of both the old and the new tier.") String tier) {
    }

    @PatchMapping(BASE + "/{id}")
    @Operation(summary = "Change a site user", description = "Changes the display name, recovery address and access "
            + "tier. Needs `MANAGE_USERS`, and the user within reach. Written to the site's audit log as "
            + "`user.updated`.", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            content = @Content(schema = @Schema(implementation = EditDoc.class))))
    @ApiResponse(responseCode = "200", description = "The user as changed.")
    @ApiResponse(responseCode = "400", description = "`user.invalid-tier`, `user.invalid-email`, `user.display-name-too-long`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, `user.tier-not-allowed`, "
            + "`user.issuer-password` (the recovery address of the token's issuer), or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.self-tier`, `user.protected`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SiteUserView edit(@Parameter(description = SITE_ID) @PathVariable String siteId,
                             @Parameter(description = ID) @PathVariable String id, @RequestBody PatchBody body,
                             @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                             Authentication authentication) {
        JsonPatch patch = JsonPatch.of(body, "displayName", "email", "tier");
        return operations.edit(caller(authentication), siteId, id, patch.text("displayName"), patch.text("email"),
                patch.text("tier"), Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{id}/suspend")
    @Operation(summary = "Suspend a site user", description = "Refuses sign-in and ends their open sessions on their "
            + "next request; the password is kept. Not the token's issuer. Needs `MANAGE_USERS`, and the user within "
            + "reach. Written to the site's audit log as `user.suspended`.")
    @ApiResponse(responseCode = "200", description = "The user as changed.")
    @ApiResponse(responseCode = "409", description = "`user.self-suspend`, `user.protected`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SiteUserView suspend(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                @Parameter(description = ID) @PathVariable String id,
                                @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                Authentication authentication) {
        return operations.setEnabled(caller(authentication), siteId, id, false, Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{id}/resume")
    @Operation(summary = "Resume a site user", description = "Lets a suspended user sign in again with the same "
            + "password. Needs `MANAGE_USERS`, and the user within reach. Written to the site's audit log as "
            + "`user.resumed`.")
    @ApiResponse(responseCode = "200", description = "The user as changed.")
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.protected`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SiteUserView resume(@Parameter(description = SITE_ID) @PathVariable String siteId,
                               @Parameter(description = ID) @PathVariable String id,
                               @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                               Authentication authentication) {
        return operations.setEnabled(caller(authentication), siteId, id, true, Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{id}/reset-password")
    @Operation(summary = "Set a site user's password", description = "Sets the password to one the caller chooses; "
            + "nothing is generated or returned, and the user's open sessions end on their next request. Not the "
            + "token's issuer (`user.issuer-password`). Needs `MANAGE_USERS` and `SET_SITE_CREDENTIALS`, and the "
            + "user within reach. Written to the site's audit log as `user.password-reset`.")
    @ApiResponse(responseCode = "200", description = "Set; the user.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SiteUserView.class)))
    @ApiResponse(responseCode = "400", description = "`user.invalid-password`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, `user.issuer-password`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`user.not-found`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> resetPassword(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                           @Parameter(description = ID) @PathVariable String id,
                                           @RequestBody ApiSiteSuperadminsController.PasswordBody body,
                                           @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                           Boolean dryRun,
                                           @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                                   required = false) String key,
                                           Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode),
                () -> ResponseEntity.ok(operations.resetPassword(caller, siteId, id, body.password(), mode)));
    }

    @DeleteMapping(BASE + "/{id}/two-factor")
    @Operation(summary = "Remove a site user's two-factor sign-in", description = "For someone who lost their phone and their "
            + "recovery codes. Their password alone is enough afterwards, or they set it up again where it is required. "
            + "Their open sessions end on their next request, and they are told by mail when mail works. Needs `MANAGE_USERS` and `SET_SITE_CREDENTIALS`, and the user within reach. "
            + "Written to the site's audit log as `user.two-factor-removed`.")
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
    public SiteUserView removeTwoFactor(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                       @Parameter(description = ID) @PathVariable String id,
                                       @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                       Authentication authentication) {
        return operations.removeTwoFactor(caller(authentication), siteId, id, Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}/provider-links")
    @Operation(summary = "Remove a site user's links to sign-in providers", description = "They can no longer sign in through a provider until they link "
            + "their account again; an account without a password cannot sign in at all until it gets one. The sessions "
            + "made through a provider end on their next request. Never the token's issuer's own. Needs `MANAGE_USERS` and `SET_SITE_CREDENTIALS`, and the user within reach. "
            + "Written to the site's audit log as `user.provider-links-removed`.")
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
    public SiteUserView removeProviderLinks(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                       @Parameter(description = ID) @PathVariable String id,
                                       @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                       Authentication authentication) {
        return operations.removeProviderLinks(caller(authentication), siteId, id, Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}")
    @Operation(summary = "Delete a site user", description = "**Irreversible** except by restoring a backup. Needs "
            + "`DELETE_USERS`, and the user within reach. Written to the site's audit log as `user.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; the user as they were.")
    @ApiResponse(responseCode = "404", description = "`user.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`user.beyond-authority`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SiteUserView delete(@Parameter(description = SITE_ID) @PathVariable String siteId,
                               @Parameter(description = ID) @PathVariable String id,
                               @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                               Authentication authentication) {
        return operations.delete(caller(authentication), siteId, id, Mode.of(dryRun));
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
