package mx.quest.runway.console;

import java.util.List;
import mx.quest.runway.authz.Role;
import mx.quest.runway.authz.RoleStore;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.users.AppUserOperations;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.RunwaySecurityProperties;
import mx.quest.runway.security.RunwayUserDetails;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The application-realm <b>App users</b> screen ({@code /__app/users}): the platform operators. List, create
 * (as {@code SYSTEMADMIN} or {@code SYSTEMOPERATOR} — never a second superadmin, which the store's fail-closed
 * validation forbids), edit (display name, recovery email, access tier), suspend / resume, reset a password, and
 * delete, through {@link AppUserOperations}, which the admin API calls too and which holds the rules below; a platform
 * operation gated to the master/wildcard admin. The <b>pinned application superadmin</b> can never be deleted, suspended or have its tier
 * changed here (the undeletable-last-master rule) — its identity is guarded structurally; only its profile
 * (display name, email) is editable.
 */
@Controller
@RequestMapping("/__app/users")
public class AppUsersController {

    private final AppUserStore users;
    private final RunwaySecurityProperties security;
    private final PlatformAuthority platformAuthority;
    private final RoleStore roleStore;
    private final AppUserOperations operations;
    private final MessageSource messages;

    public AppUsersController(AppUserStore users, RunwaySecurityProperties security,
                             PlatformAuthority platformAuthority, RoleStore roleStore, AppUserOperations operations,
                             @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.users = users;
        this.security = security;
        this.platformAuthority = platformAuthority;
        this.roleStore = roleStore;
        this.operations = operations;
        this.messages = messages;
    }

    @GetMapping
    public String list(Model model, Authentication authentication) {
        model.addAttribute("users", users.list());
        model.addAttribute("masterId", security.getAppMasterId());
        // The signed-in operator's own row offers no Suspend, no Delete and no tier change (the service refuses them).
        model.addAttribute("selfId", authentication != null
                && authentication.getPrincipal() instanceof RunwayUserDetails self ? self.principalId() : "");
        model.addAttribute("customRoles", roleStore.appRoleList().stream().map(Role::name).toList());
        model.addAttribute("contentTemplate", "operator/app/users");
        model.addAttribute("pageTitleKey", "op.users.title");
        return "operator/op-layout";
    }

    @PostMapping("/create")
    public String create(@RequestParam String username, @RequestParam String password,
                         @RequestParam(required = false) String displayName, @RequestParam(required = false) String email,
                         @RequestParam String tier, @RequestParam(name = "roles", required = false) List<String> roles,
                         Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            AppUserOperations.Created created = operations.create(ConsoleCallers.platform(authentication),
                    new AppUserOperations.NewAppUser(username, password, tier, roles, displayName, email), Mode.APPLY);
            redirect.addFlashAttribute("flash", "Created application user '" + created.user().username() + "'"
                    + (created.roles().isEmpty() ? "." : " with role(s): " + String.join(", ", created.roles())
                    + "."));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        }
        return "redirect:/__app/users";
    }

    /**
     * Edits an application user's display name, recovery email and — except for the pinned superadmin and the
     * operator's own account — access tier, through {@link AppUserOperations#edit}; a refusal is a flash error. A
     * field the form does not send keeps its value (the pinned superadmin's recovery email only it may change).
     */
    @PostMapping("/{principalId}/edit")
    public String edit(@PathVariable String principalId, @RequestParam(required = false) String displayName,
                       @RequestParam(required = false) String email, @RequestParam(required = false) String tier,
                       Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            AppUserOperations.AppUserView updated = operations.edit(ConsoleCallers.platform(authentication),
                    principalId, displayName == null ? Patch.keep() : Patch.of(displayName),
                    email == null ? Patch.keep() : Patch.of(email), Patch.of(tier), Mode.APPLY);
            redirect.addFlashAttribute("flash", message("op.users.edit.saved", updated.username()));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (IllegalStateException | java.io.UncheckedIOException e) {
            redirect.addFlashAttribute("error", e.getMessage()); // a store guard or a failed write: never a 500
        }
        return "redirect:/__app/users";
    }

    /** Suspends an application user: sign-in refused, and an open session is dropped on its next request. */
    @PostMapping("/{principalId}/suspend")
    public String suspend(@PathVariable String principalId, Authentication authentication,
                          RedirectAttributes redirect) {
        return setEnabled(principalId, false, authentication, redirect);
    }

    /** Resumes a suspended application user (sign-in allowed again; the password is unchanged). */
    @PostMapping("/{principalId}/resume")
    public String resume(@PathVariable String principalId, Authentication authentication,
                         RedirectAttributes redirect) {
        return setEnabled(principalId, true, authentication, redirect);
    }

    private String setEnabled(String principalId, boolean enabled, Authentication authentication,
                              RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            AppUserOperations.AppUserView updated = operations.setEnabled(ConsoleCallers.platform(authentication),
                    principalId, enabled, Mode.APPLY);
            redirect.addFlashAttribute("flash",
                    message(enabled ? "op.users.resumed" : "op.users.suspended", updated.username()));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (IllegalStateException | java.io.UncheckedIOException e) {
            redirect.addFlashAttribute("error", e.getMessage()); // a store guard or a failed write: never a 500
        }
        return "redirect:/__app/users";
    }

    private String message(String key, Object arg) {
        return messages.getMessage(key, new Object[] {arg}, key, LocaleContextHolder.getLocale());
    }

    /**
     * Sets another user's password through {@link AppUserOperations#resetPassword}. Every open session of that user
     * ends on its next request ({@code AccountStateFilter} sees the hash change); an administrator resetting their
     * OWN password here keeps this session, like the Account screen.
     */
    @PostMapping("/reset-password")
    public String resetPassword(@RequestParam String principalId, @RequestParam String password,
                                Authentication authentication, RedirectAttributes redirect,
                                jakarta.servlet.http.HttpServletRequest request) {
        platformAuthority.require(authentication);
        try {
            AppUserOperations.AppUserView updated = operations.resetPassword(ConsoleCallers.platform(authentication),
                    principalId, password, Mode.APPLY);
            operations.record(principalId).ifPresent(user ->
                    mx.quest.runway.security.AccountStateFilter.rebindIfSelf(request, user));
            redirect.addFlashAttribute("flash", "Reset the password for '" + updated.username() + "'.");
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (RuntimeException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/__app/users";
    }

    @PostMapping("/{principalId}/delete")
    public String delete(@PathVariable String principalId,
                         Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            operations.delete(ConsoleCallers.platform(authentication), principalId, Mode.APPLY);
            redirect.addFlashAttribute("flash", "Deleted the user.");
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (RuntimeException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/__app/users";
    }

    private static String orBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
