package mx.quest.runway.console;

import mx.quest.runway.ops.users.ProviderLinks;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.sites.SiteOperations;
import mx.quest.runway.ops.sites.SiteSuperadminOperations;
import mx.quest.runway.security.TenantMasterStore;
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
 * The application-realm <b>Site masters</b> screen ({@code /__app/masters}): the tenant superadmins — a global
 * identity managed by application users, each assignable to one or more tenancies. List (with assignments),
 * create (provisioning one for an initial tenancy), reset a password, assign / unassign a tenancy, suspend /
 * resume, and delete. A password reset or a suspension ends the superadmin's open sessions on their next request
 * ({@code AccountStateFilter}).
 * An adapter over {@link SiteSuperadminOperations}, the operations the admin API calls too, which check the
 * caller, validate and write the activity and site logs; the master/wildcard gate stays as an outer check.
 */
@Controller
@RequestMapping("/__app/masters")
public class SiteMastersController {

    private final TenantMasterStore masters;
    private final SiteSuperadminOperations operations;
    private final PlatformAuthority platformAuthority;
    private final MessageSource messages;
    private final mx.quest.runway.ops.users.SecondFactors secondFactors;
    private final ProviderLinks providerLinks;

    public SiteMastersController(TenantMasterStore masters, SiteSuperadminOperations operations,
                                PlatformAuthority platformAuthority,
                                @Qualifier("operatorAwareMessageSource") MessageSource messages,
                                mx.quest.runway.ops.users.SecondFactors secondFactors, ProviderLinks providerLinks) {
        this.secondFactors = secondFactors;
        this.providerLinks = providerLinks;
        this.masters = masters;
        this.operations = operations;
        this.platformAuthority = platformAuthority;
        this.messages = messages;
    }

    @GetMapping
    public String list(Model model) {
        model.addAttribute("masters", masters.list());
        model.addAttribute("twoFactorOn", secondFactors.activeAmong(null, masters.list()));
        model.addAttribute("providerLinked", providerLinks.linkedAmong(null, masters.list()));
        if (!secondFactors.readable(null)) { // the badges would say "nobody"
            model.addAttribute("twoFactorUnreadable", true);
        }
        if (!providerLinks.readable(null)) {
            model.addAttribute("providerLinksUnreadable", true);
        }
        model.addAttribute("contentTemplate", "operator/app/masters");
        model.addAttribute("pageTitleKey", "op.masters.title");
        return "operator/op-layout";
    }

    @PostMapping("/create")
    public String create(@RequestParam String username, @RequestParam String password,
                         @RequestParam(required = false) String displayName, @RequestParam(required = false) String email,
                         @RequestParam String siteId, Authentication authentication, RedirectAttributes redirect) {
        return run(authentication, redirect, caller -> operations.create(caller, username, password, displayName,
                email, siteId, Mode.APPLY), "Created tenant superadmin '" + username.trim() + "'.");
    }

    @PostMapping("/reset-password")
    public String resetPassword(@RequestParam String principalId, @RequestParam String password,
                                Authentication authentication, RedirectAttributes redirect) {
        return run(authentication, redirect, caller -> operations.resetPassword(caller, principalId, password,
                Mode.APPLY), "Password reset.");
    }

    /**
     * Changes a tenant superadmin's display name and recovery email. Without a recovery email the superadmin
     * cannot use "Forgot your password?", and until 1.0.0 no screen could add one after creation.
     */
    @PostMapping("/{principalId}/edit")
    public String edit(@PathVariable String principalId, @RequestParam(required = false) String displayName,
                       @RequestParam(required = false) String email, Authentication authentication,
                       RedirectAttributes redirect) {
        return run(authentication, redirect, caller -> operations.edit(caller, principalId,
                Patch.of(displayName), Patch.of(email), Mode.APPLY),
                "Saved the superadmin's details.");
    }

    @PostMapping("/assign")
    public String assign(@RequestParam String principalId, @RequestParam String siteId,
                         Authentication authentication, RedirectAttributes redirect) {
        return run(authentication, redirect, caller -> operations.assign(caller, principalId, siteId, Mode.APPLY),
                "Assigned to '" + siteId.trim() + "'.");
    }

    @PostMapping("/unassign")
    public String unassign(@RequestParam String principalId, @RequestParam String siteId,
                           Authentication authentication, RedirectAttributes redirect) {
        return run(authentication, redirect, caller -> operations.unassign(caller, principalId, siteId, Mode.APPLY),
                "Unassigned from '" + siteId.trim() + "'.");
    }

    /**
     * Suspends a tenant superadmin: sign-in to every assigned site is refused, and each open session ends on its
     * next request. Password and assignments are kept. Same guards as an application user's suspension
     * ({@link ConsoleUserService#setTenantMasterEnabled}); journaled as {@code master.suspended}.
     */
    @PostMapping("/{principalId}/suspend")
    public String suspend(@PathVariable String principalId, Authentication authentication,
                          RedirectAttributes redirect) {
        return setEnabled(principalId, false, authentication, redirect);
    }

    /** Resumes a suspended tenant superadmin (sign-in allowed again, same password); journaled as {@code master.resumed}. */
    @PostMapping("/{principalId}/resume")
    public String resume(@PathVariable String principalId, Authentication authentication,
                         RedirectAttributes redirect) {
        return setEnabled(principalId, true, authentication, redirect);
    }

    /** Removes a superadmin's second factor, on every site they manage ({@link SiteSuperadminOperations#removeTwoFactor}). */
    @PostMapping("/{principalId}/remove-two-factor")
    public String removeTwoFactor(@PathVariable String principalId, Authentication authentication,
                                  RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            SiteSuperadminOperations.SuperadminView updated = operations.removeTwoFactor(
                    ConsoleCallers.platform(authentication), principalId, Mode.APPLY);
            redirect.addFlashAttribute("flash", messages.getMessage("op.users.twoFactorRemoved",
                    new Object[] {updated.username()}, LocaleContextHolder.getLocale()));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (IllegalStateException | java.io.UncheckedIOException e) {
            redirect.addFlashAttribute("error", e.getMessage()); // a failed write: never a 500
        }
        return "redirect:/__app/masters";
    }

    @PostMapping("/{principalId}/remove-provider-links")
    public String removeProviderLinks(@PathVariable String principalId, Authentication authentication,
                                  RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            SiteSuperadminOperations.SuperadminView updated = operations.removeProviderLinks(
                    ConsoleCallers.platform(authentication), principalId, Mode.APPLY);
            redirect.addFlashAttribute("flash", messages.getMessage("op.users.providerLinksRemoved",
                    new Object[] {updated.username()}, LocaleContextHolder.getLocale()));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (IllegalStateException | java.io.UncheckedIOException e) {
            redirect.addFlashAttribute("error", e.getMessage()); // a failed write: never a 500
        }
        return "redirect:/__app/masters";
    }

    private String setEnabled(String principalId, boolean enabled, Authentication authentication,
                              RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            SiteSuperadminOperations.SuperadminView updated = operations.setEnabled(
                    ConsoleCallers.platform(authentication), principalId, enabled, Mode.APPLY);
            redirect.addFlashAttribute("flash", messages.getMessage(
                    enabled ? "op.masters.resumed" : "op.masters.suspended", new Object[] {updated.username()},
                    LocaleContextHolder.getLocale()));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (IllegalStateException | java.io.UncheckedIOException e) {
            redirect.addFlashAttribute("error", e.getMessage()); // a store guard or a failed write: never a 500
        }
        return "redirect:/__app/masters";
    }

    @PostMapping("/{principalId}/delete")
    public String delete(@PathVariable String principalId, Authentication authentication, RedirectAttributes redirect) {
        return run(authentication, redirect, caller -> operations.delete(caller, principalId, Mode.APPLY),
                "Deleted the superadmin.");
    }

    /** Runs one operation as the signed-in person and flashes its outcome; the operation writes the log lines. */
    private String run(Authentication authentication, RedirectAttributes redirect,
                       java.util.function.Consumer<mx.quest.runway.ops.Caller> action, String success) {
        platformAuthority.require(authentication);
        try {
            action.accept(ConsoleCallers.platform(authentication));
            redirect.addFlashAttribute("flash", success);
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (RuntimeException e) {
            redirect.addFlashAttribute("error", e.getMessage());
        }
        return "redirect:/__app/masters";
    }
}
