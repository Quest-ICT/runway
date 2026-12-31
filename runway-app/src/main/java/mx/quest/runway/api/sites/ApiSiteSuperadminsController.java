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
import java.util.function.Supplier;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.sites.SiteSuperadminOperations;
import mx.quest.runway.ops.sites.SiteSuperadminOperations.SuperadminView;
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
 * Site superadmins in the admin API: an adapter over
 * {@link SiteSuperadminOperations}, which checks the caller, validates and writes the activity and site logs itself.
 */
@RestController
@Tag(name = "Site superadmins", description = "The people who hold every power on the sites assigned to them. "
        + "Creating one, resetting a password and assigning a site need `SET_CREDENTIALS` as well as "
        + "`MANAGE_TENANT_MASTERS`: each hands someone a sign-in that outlives any token.")
public class ApiSiteSuperadminsController {

    private static final String ID = "The superadmin's id (not the username).";
    private static final String DRY_RUN = ApiSitesController.DRY_RUN;
    private static final String KEY = ApiSitesController.KEY;
    private static final String BASE = ApiPaths.APP + "/site-superadmins";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final SiteSuperadminOperations operations;
    private final IdempotencyService idempotency;

    public ApiSiteSuperadminsController(SiteSuperadminOperations operations, IdempotencyService idempotency) {
        this.operations = operations;
        this.idempotency = idempotency;
    }

    @GetMapping(BASE)
    @Operation(summary = "List site superadmins", description = "Lists every site superadmin by username, with their "
            + "sites. Needs `MANAGE_TENANT_MASTERS` or `VIEW_TENANCIES`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of superadmins.")
    public ApiPage<SuperadminView> list(
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(caller(authentication)), SuperadminView::id, limit, cursor);
    }

    @GetMapping(BASE + "/{id}")
    @Operation(summary = "Read a site superadmin", description = "Needs `MANAGE_TENANT_MASTERS` or `VIEW_TENANCIES`. "
            + "Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The superadmin.")
    @ApiResponse(responseCode = "404", description = "`superadmin.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SuperadminView read(@Parameter(description = ID) @PathVariable String id, Authentication authentication) {
        return operations.get(caller(authentication), id);
    }

    /** A new superadmin. */
    @Schema(name = "SuperadminCreateBody", description = "A new site superadmin.")
    public record CreateBody(
            @Schema(description = "The login name; free among superadmins and the site's users. It cannot start with "
                    + "`api:`, nor be `system` or `cli`: the audit log writes tokens and the server itself that way.")
            String username,
            @Schema(description = "The password; stored only as a hash and never returned.",
                    accessMode = Schema.AccessMode.WRITE_ONLY) String password,
            @Schema(description = "The name shown in the console; the username when absent.") String displayName,
            @Schema(description = "A recovery address for \"Forgot your password?\"; optional.") String email,
            @Schema(description = "The first site assigned.") String siteId) {
        @Override
        public String toString() {
            return "CreateBody[username=" + username + ", password=***, siteId=" + siteId + "]";
        }
    }

    @PostMapping(BASE)
    @Operation(summary = "Create a site superadmin", description = "Creates a superadmin assigned to one site. Needs "
            + "`MANAGE_TENANT_MASTERS` and `SET_CREDENTIALS`. Written to the activity log as `master.created` and to "
            + "the site's audit log as `master.assigned`.")
    @ApiResponse(responseCode = "201", description = "Created.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SuperadminView.class)))
    @ApiResponse(responseCode = "400", description = "`user.invalid-username`, `user.invalid-password`, "
            + "`user.invalid-email`, `user.display-name-too-long`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.username-taken`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`site.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> create(@RequestBody CreateBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode), () -> ResponseEntity
                .status(HttpStatus.CREATED).body(operations.create(caller, body.username(), body.password(),
                        body.displayName(), body.email(), body.siteId(), mode)));
    }

    /** The documented shape of a profile change. */
    @Schema(name = "SuperadminEditDoc",
            description = "A change to a superadmin's profile. An absent field keeps its value.")
    public record EditDoc(@Schema(description = "The name shown in the console; empty for the username.")
                          String displayName,
                          @Schema(description = "The recovery address; empty for none.") String email) {
    }

    @PatchMapping(BASE + "/{id}")
    @Operation(summary = "Change a superadmin's profile", description = "Changes the display name and recovery "
            + "address. Needs `MANAGE_TENANT_MASTERS`. Written to the activity log as `master.edited`.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = EditDoc.class))))
    @ApiResponse(responseCode = "200", description = "The superadmin as changed.")
    public SuperadminView edit(@Parameter(description = ID) @PathVariable String id, @RequestBody PatchBody body,
                               @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                               Authentication authentication) {
        JsonPatch patch = JsonPatch.of(body, "displayName", "email");
        return operations.edit(caller(authentication), id, patch.text("displayName"), patch.text("email"),
                Mode.of(dryRun));
    }

    /** A site named in a request. */
    @Schema(description = "A site.")
    public record SiteBody(@Schema(description = "The site's id.") String siteId) {
    }

    @PostMapping(BASE + "/{id}/assign")
    @Operation(summary = "Assign a site to a superadmin", description = "Gives the superadmin every power on another "
            + "site. Needs `MANAGE_TENANT_MASTERS` and `SET_CREDENTIALS`. Written to the activity log and to the "
            + "site's audit log as `master.assigned`.")
    @ApiResponse(responseCode = "200", description = "The superadmin as changed.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SuperadminView.class)))
    @ApiResponse(responseCode = "409", description = "`user.username-taken`: a user of that site has the same "
            + "username.", content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> assign(@Parameter(description = ID) @PathVariable String id, @RequestBody SiteBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode),
                () -> ResponseEntity.ok(operations.assign(caller, id, body.siteId(), mode)));
    }

    @PostMapping(BASE + "/{id}/unassign")
    @Operation(summary = "Take a site from a superadmin", description = "Refused while they are the site's only "
            + "superadmin. Needs `MANAGE_TENANT_MASTERS`. Written to the activity log and to the site's audit log "
            + "as `master.unassigned`.")
    @ApiResponse(responseCode = "200", description = "The superadmin as changed.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SuperadminView.class)))
    @ApiResponse(responseCode = "409", description = "`superadmin.sole`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> unassign(@Parameter(description = ID) @PathVariable String id,
                                      @RequestBody SiteBody body,
                                      @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                      Boolean dryRun,
                                      @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                              required = false) String key,
                                      Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new ApiSitesController.Echo(body, mode),
                () -> ResponseEntity.ok(operations.unassign(caller, id, body.siteId(), mode)));
    }

    @PostMapping(BASE + "/{id}/enable")
    @Operation(summary = "Let a superadmin sign in again", description = "Needs `MANAGE_TENANT_MASTERS`. Written to "
            + "the activity log as `master.resumed`.")
    @ApiResponse(responseCode = "200", description = "The superadmin as changed.")
    public SuperadminView enable(@Parameter(description = ID) @PathVariable String id,
                                 @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                 Authentication authentication) {
        return operations.setEnabled(caller(authentication), id, true, Mode.of(dryRun));
    }

    @PostMapping(BASE + "/{id}/disable")
    @Operation(summary = "Stop a superadmin signing in", description = "Refuses sign-in and ends their open sessions "
            + "on their next request; password and sites are kept. Needs `MANAGE_TENANT_MASTERS`. Written to the "
            + "activity log as `master.suspended`.")
    @ApiResponse(responseCode = "200", description = "The superadmin as changed.")
    public SuperadminView disable(@Parameter(description = ID) @PathVariable String id,
                                  @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                  Authentication authentication) {
        return operations.setEnabled(caller(authentication), id, false, Mode.of(dryRun));
    }

    /** A new password. */
    @Schema(description = "A new password.")
    public record PasswordBody(@Schema(description = "The new password; stored only as a hash.",
            accessMode = Schema.AccessMode.WRITE_ONLY) String password) {
        @Override
        public String toString() {
            return "PasswordBody[***]";
        }
    }

    @PostMapping(BASE + "/{id}/reset-password")
    @Operation(summary = "Set a superadmin's password", description = "Sets the password; tokens the superadmin "
            + "issued are suspended until reactivated, as after any password change. Needs `MANAGE_TENANT_MASTERS` "
            + "and `SET_CREDENTIALS`. Written to the activity log and to each of their sites' audit logs as "
            + "`master.password-reset`.")
    @ApiResponse(responseCode = "200", description = "Set.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SuperadminView.class)))
    public ResponseEntity<?> resetPassword(@Parameter(description = ID) @PathVariable String id,
                                           @RequestBody PasswordBody body,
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
    @Operation(summary = "Remove a site superadmin's two-factor sign-in", description = "For someone who lost their phone and their "
            + "recovery codes. Their password alone is enough afterwards, or they set it up again where it is required. "
            + "Their open sessions end on their next request, and they are told by mail when mail works. Needs `MANAGE_TENANT_MASTERS` and `SET_CREDENTIALS`. "
            + "Written to the activity log and to each of their sites' audit logs as `master.two-factor-removed`.")
    @ApiResponse(responseCode = "200", description = "Removed; the account.")
    @ApiResponse(responseCode = "403", description = "A missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "There is no such account.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.no-two-factor`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.two-factor-unreadable`: the stored two-factor data could "
            + "not be read or written; nothing was changed, and the server's log says why.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SuperadminView removeTwoFactor(@Parameter(description = ID) @PathVariable String id,
                                       @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                       Authentication authentication) {
        return operations.removeTwoFactor(caller(authentication), id, Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}/provider-links")
    @Operation(summary = "Remove a site superadmin's links to sign-in providers", description = "They can no longer sign in through a provider until they link "
            + "their account again; an account without a password cannot sign in at all until it gets one. The sessions "
            + "made through a provider end on their next request. Needs `MANAGE_TENANT_MASTERS` and `SET_CREDENTIALS`. "
            + "Written to the activity log and to each of their sites' audit logs as `master.provider-links-removed`.")
    @ApiResponse(responseCode = "200", description = "Removed; the account.")
    @ApiResponse(responseCode = "403", description = "A missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "There is no such account.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`user.no-provider-link`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`user.provider-links-unreadable`: the stored links could "
            + "not be read or written; nothing was changed, and the server's log says why.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SuperadminView removeProviderLinks(@Parameter(description = ID) @PathVariable String id,
                                       @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                       Authentication authentication) {
        return operations.removeProviderLinks(caller(authentication), id, Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}")
    @Operation(summary = "Delete a site superadmin", description = "Refused while they are any site's only "
            + "superadmin. **Irreversible.** Needs `MANAGE_TENANT_MASTERS`. Written to the activity log as "
            + "`master.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; the superadmin as they were.")
    @ApiResponse(responseCode = "409", description = "`superadmin.sole`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public SuperadminView delete(@Parameter(description = ID) @PathVariable String id,
                                 @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                 Authentication authentication) {
        return operations.delete(caller(authentication), id, Mode.of(dryRun));
    }

    private ResponseEntity<?> once(Caller.Token caller, HttpServletRequest request, String key, Object echo,
                                   Supplier<ResponseEntity<?>> call) {
        return idempotency.run(caller.principal().tokenId(), request.getMethod(), RequestPaths.normalized(request),
                key, echo, call);
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
