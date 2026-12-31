package mx.quest.runway.console;

import mx.quest.runway.ops.users.ProviderLinks;
import java.util.List;
import mx.quest.runway.authz.Role;
import mx.quest.runway.authz.RoleStore;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.sites.SiteOperations;
import mx.quest.runway.ops.users.SiteUserOperations;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.User;
import mx.quest.runway.site.SiteResolver;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The tenant console's <b>Users</b> screen ({@code /__admin/users}): the bound tenancy's sub-users. List /
 * create / edit (display name, recovery email, access tier) / suspend / resume / reset-password / delete over
 * {@link SiteUserStore}, every change through {@link SiteUserOperations} (shared with the admin API), always scoped
 * to the resolved tenancy — a tenant manager can never reach another tenancy's users. A created sub-user belongs
 * to exactly this tenancy.
 *
 * <p><b>Gates.</b> The screen opens with {@code MANAGE_USERS} or {@code DELETE_USERS}; create / edit / suspend /
 * resume / reset-password need {@code MANAGE_USERS}, delete needs {@code DELETE_USERS} (method security, so the
 * site's superadmin and administrators pass as before and an operator needs the grant). On top of the verb, every
 * action on an existing user passes {@link SiteUserAuthority#requireMayActOn}: a holder who is not a site
 * administrator reaches only users who hold nothing beyond their own permissions — never an administrator. A
 * non-administrator creates {@code OPERATOR}-tier users only, without custom roles (role assignment stays with
 * the administrators). A new user's login name must be free on this site — not held, case-insensitively, by
 * another user of the site or by a tenant superadmin assigned to it ({@link SiteUserStore#save}); otherwise a
 * {@code MANAGE_USERS} holder could create a user named like the superadmin and sign in under that name.
 *
 * <p><b>A user's role model has two layers.</b> The <em>access tier</em> ({@code OPERATOR} or {@code ADMIN})
 * lives in the user's own record ({@code User.roles()}) — it is the coarse console-access gate (see
 * {@code TenantSiteAuthorizationManager}) and the Spring authority, so every console user must have exactly
 * one. Any additional <em>custom roles</em> are layered on through the per-tenancy grant file via
 * {@link AuthorizationAdminService#assignRole} — the same channel the permissions matrix uses, so create and
 * the matrix agree on where a custom-role assignment is stored (and a later revoke can find it).
 */
@Controller
@RequestMapping("/__admin/users")
public class TenantUsersController {

    private final SiteUserStore siteUsers;
    private final SiteResolver siteResolver;
    private final SiteUserAuthority userAuthority;
    private final RoleStore roleStore;
    private final SiteUserOperations operations;
    private final MessageSource messages;
    private final mx.quest.runway.ops.users.SecondFactors secondFactors;
    private final ProviderLinks providerLinks;

    public TenantUsersController(SiteUserStore siteUsers, SiteResolver siteResolver, SiteUserAuthority userAuthority,
                                 RoleStore roleStore, SiteUserOperations operations,
                                 @Qualifier("operatorAwareMessageSource") MessageSource messages,
                                 mx.quest.runway.ops.users.SecondFactors secondFactors, ProviderLinks providerLinks) {
        this.secondFactors = secondFactors;
        this.providerLinks = providerLinks;
        this.siteUsers = siteUsers;
        this.siteResolver = siteResolver;
        this.userAuthority = userAuthority;
        this.roleStore = roleStore;
        this.operations = operations;
        this.messages = messages;
    }

    /**
     * The users list. Every affordance is shown only where the action behind it would be allowed (UX only — each
     * POST re-checks): {@code canManage}/{@code canDelete} for the verbs, {@code siteAdmin} for the tier choice
     * and custom roles, {@code manageable} for the rows this manager may act on.
     */
    @GetMapping
    @PreAuthorize("@authz.may('MANAGE_USERS') or @authz.may('DELETE_USERS')")
    public String list(Authentication authentication, Model model) {
        String tenancyId = tenancy();
        RunwayUserDetails actor = actor(authentication);
        List<User> users = siteUsers.list(tenancyId);
        model.addAttribute("users", users);
        model.addAttribute("twoFactorOn", secondFactors.activeAmong(tenancyId, users));
        model.addAttribute("providerLinked", providerLinks.linkedAmong(tenancyId, users));
        if (!secondFactors.readable(tenancyId)) { // the badges would say "nobody"
            model.addAttribute("twoFactorUnreadable", true);
        }
        if (!providerLinks.readable(tenancyId)) {
            model.addAttribute("providerLinksUnreadable", true);
        }
        // The signed-in manager's own row offers no Suspend and no tier change (the service refuses both).
        model.addAttribute("selfId", actor.principalId());
        boolean siteAdmin = userAuthority.isSiteAdmin(actor, tenancyId);
        model.addAttribute("siteAdmin", siteAdmin);
        model.addAttribute("canManage", userAuthority.mayManage(actor, tenancyId));
        model.addAttribute("canDelete", userAuthority.mayDelete(actor, tenancyId));
        model.addAttribute("manageable", users.stream().filter(u -> userAuthority.mayActOn(actor, tenancyId, u))
                .map(User::principalId).collect(java.util.stream.Collectors.toSet()));
        model.addAttribute("customRoles", siteAdmin
                ? roleStore.siteRoleList(tenancyId).stream().map(Role::name).toList() : List.of());
        model.addAttribute("contentTemplate", "operator/admin/users");
        model.addAttribute("pageTitleKey", "op.users.title");
        return "operator/op-layout";
    }

    /**
     * Creates a user of this site through {@link SiteUserOperations#create}, which applies the tier, custom-role and
     * free-username rules. A non-administrator creates {@code OPERATOR}-tier users only, without custom roles.
     */
    @PostMapping("/create")
    @PreAuthorize("@authz.may('MANAGE_USERS')")
    public String create(@RequestParam String username, @RequestParam String password, @RequestParam String tier,
                         @RequestParam(name = "roles", required = false) List<String> roles,
                         @RequestParam(required = false) String displayName, @RequestParam(required = false) String email,
                         Authentication authentication, RedirectAttributes redirect) {
        String tenancyId = tenancy();
        return run(redirect, () -> {
            SiteUserOperations.Created created = operations.create(caller(authentication, tenancyId), tenancyId,
                    new SiteUserOperations.NewSiteUser(username, password, tier, roles, displayName, email),
                    Mode.APPLY);
            return "Created user '" + created.user().username() + "'" + (created.roles().isEmpty() ? "."
                    : " with role(s): " + String.join(", ", created.roles()) + ".");
        });
    }

    /**
     * Edits one of this tenancy's users: display name, recovery email and, except for the manager's own account,
     * access tier ({@link SiteUserOperations#edit}). An absent field keeps its value.
     */
    @PostMapping("/{principalId}/edit")
    @PreAuthorize("@authz.may('MANAGE_USERS')")
    public String edit(@PathVariable String principalId, @RequestParam(required = false) String displayName,
                       @RequestParam(required = false) String email, @RequestParam(required = false) String tier,
                       Authentication authentication, RedirectAttributes redirect) {
        String tenancyId = tenancy();
        return run(redirect, () -> message("op.users.edit.saved", operations.edit(caller(authentication, tenancyId),
                tenancyId, principalId, patch(displayName), patch(email), patch(tier), Mode.APPLY).username()));
    }

    /** Suspends one of this tenancy's users: sign-in refused, and an open session is dropped on its next request. */
    @PostMapping("/{principalId}/suspend")
    @PreAuthorize("@authz.may('MANAGE_USERS')")
    public String suspend(@PathVariable String principalId, Authentication authentication,
                          RedirectAttributes redirect) {
        return setEnabled(principalId, false, authentication, redirect);
    }

    /** Resumes a suspended user of this tenancy (sign-in allowed again; the password is unchanged). */
    @PostMapping("/{principalId}/resume")
    @PreAuthorize("@authz.may('MANAGE_USERS')")
    public String resume(@PathVariable String principalId, Authentication authentication,
                         RedirectAttributes redirect) {
        return setEnabled(principalId, true, authentication, redirect);
    }

    /** Removes a user's second factor ({@link SiteUserOperations#removeTwoFactor}): they lost phone and recovery codes. */
    @PostMapping("/{principalId}/remove-two-factor")
    @PreAuthorize("@authz.may('MANAGE_USERS')")
    public String removeTwoFactor(@PathVariable String principalId, Authentication authentication,
                                  RedirectAttributes redirect) {
        String tenancyId = tenancy();
        return run(redirect, () -> message("op.users.twoFactorRemoved", operations.removeTwoFactor(
                caller(authentication, tenancyId), tenancyId, principalId, Mode.APPLY).username()));
    }

    @PostMapping("/{principalId}/remove-provider-links")
    @PreAuthorize("@authz.may('MANAGE_USERS')")
    public String removeProviderLinks(@PathVariable String principalId, Authentication authentication,
                                  RedirectAttributes redirect) {
        String tenancyId = tenancy();
        return run(redirect, () -> message("op.users.providerLinksRemoved", operations.removeProviderLinks(
                caller(authentication, tenancyId), tenancyId, principalId, Mode.APPLY).username()));
    }

    private String setEnabled(String principalId, boolean enabled, Authentication authentication,
                              RedirectAttributes redirect) {
        String tenancyId = tenancy();
        return run(redirect, () -> message(enabled ? "op.users.resumed" : "op.users.suspended",
                operations.setEnabled(caller(authentication, tenancyId), tenancyId, principalId, enabled, Mode.APPLY)
                        .username()));
    }

    /**
     * Sets one of this site's users' password. Every open session of that user on this site ends on its next
     * request ({@code AccountStateFilter} sees the hash change); an administrator resetting their OWN password
     * here keeps this session, like the Account screen.
     */
    @PostMapping("/reset-password")
    @PreAuthorize("@authz.may('MANAGE_USERS')")
    public String resetPassword(@RequestParam String principalId, @RequestParam String password,
                                Authentication authentication, RedirectAttributes redirect,
                                jakarta.servlet.http.HttpServletRequest request) {
        String tenancyId = tenancy();
        return run(redirect, () -> {
            String username = operations.resetPassword(caller(authentication, tenancyId), tenancyId, principalId,
                    password, Mode.APPLY).username();
            operations.record(tenancyId, principalId)
                    .ifPresent(updated -> mx.quest.runway.security.AccountStateFilter.rebindIfSelf(request, updated));
            return "Reset the password for '" + username + "'.";
        });
    }

    /** Deletes one of this site's users: {@code DELETE_USERS}, within the same target bound as the other actions. */
    @PostMapping("/{principalId}/delete")
    @PreAuthorize("@authz.may('DELETE_USERS')")
    public String delete(@PathVariable String principalId, Authentication authentication, RedirectAttributes redirect) {
        String tenancyId = tenancy();
        return run(redirect, () -> {
            operations.delete(caller(authentication, tenancyId), tenancyId, principalId, Mode.APPLY);
            return "Deleted the user.";
        });
    }

    /** Runs one change, flashing its success message or the operation's refusal (never a 500). */
    private String run(RedirectAttributes redirect, java.util.function.Supplier<String> change) {
        try {
            redirect.addFlashAttribute("flash", change.get());
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (IllegalStateException | java.io.UncheckedIOException e) {
            redirect.addFlashAttribute("error", e.getMessage()); // a store guard or a failed write: never a 500
        }
        return "redirect:/__admin/users";
    }

    private static Caller caller(Authentication authentication, String tenancyId) {
        return ConsoleCallers.person(authentication, tenancyId);
    }

    private static Patch<String> patch(String value) {
        return value == null ? Patch.keep() : Patch.of(value);
    }

    private RunwayUserDetails actor(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof RunwayUserDetails principal) {
            return principal;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "not authenticated in this realm");
    }

    private String message(String key, Object arg) {
        return messages.getMessage(key, arg == null ? null : new Object[] {arg}, key, LocaleContextHolder.getLocale());
    }

    private String tenancy() {
        return siteResolver.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy")).id();
    }
}
