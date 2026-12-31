package mx.quest.runway.console;

import mx.quest.runway.log.SiteLogService;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import mx.quest.runway.security.LoginAttemptGate;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.site.SiteResolver;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The tenant user's own <b>Account</b> ({@code /__admin/account}): your display name and recovery email, and your
 * password. The signed-in
 * tenant principal is either a tenant superadmin (stored globally in {@link TenantMasterStore}) or a sub-user of
 * the bound tenancy ({@link SiteUserStore}); the record is loaded from the right store by the principal's
 * {@code master()} flag, and only that record is ever touched. Wrong current passwords are limited and journaled
 * ({@link AccountSupport}). Shares the {@code operator/account} form.
 */
@Controller
public class TenantAccountController {

    private final TenantMasterStore masters;
    private final SiteUserStore siteUsers;
    private final SiteResolver siteResolver;
    private final PasswordEncoder passwordEncoder;
    private final SiteLogService siteLog;
    private final LoginAttemptGate loginGate;
    private final MessageSource messages;
    private final WrongPasswordCounter wrongPasswords;
    private final TwoFactorAccount twoFactor;
    private final SsoAccount sso;

    public TenantAccountController(TenantMasterStore masters, SiteUserStore siteUsers, SiteResolver siteResolver,
                                   PasswordEncoder passwordEncoder, SiteLogService siteLog,
                                   LoginAttemptGate loginGate,
                                   @Qualifier("operatorAwareMessageSource") MessageSource messages,
                                   WrongPasswordCounter wrongPasswords, TwoFactorAccount twoFactor, SsoAccount sso) {
        this.sso = sso;
        this.twoFactor = twoFactor;
        this.wrongPasswords = wrongPasswords;
        this.siteLog = siteLog;
        this.masters = masters;
        this.siteUsers = siteUsers;
        this.siteResolver = siteResolver;
        this.passwordEncoder = passwordEncoder;
        this.loginGate = loginGate;
        this.messages = messages;
    }

    @GetMapping("/__admin/account")
    public String form(Authentication authentication, Model model, HttpServletRequest request) {
        twoFactor.show(AccountSupport.principal(authentication), model, request);
        sso.show(AccountSupport.principal(authentication), console(), model, request);
        model.addAttribute("self", self(AccountSupport.principal(authentication)).user());
        model.addAttribute("accountAction", "/__admin/account");
        model.addAttribute("contentTemplate", "operator/account");
        model.addAttribute("pageTitleKey", "op.account.title");
        return "operator/op-layout";
    }

    @PostMapping("/__admin/account")
    public String change(@RequestParam String currentPassword, @RequestParam String newPassword,
                         @RequestParam String confirmPassword, Authentication authentication,
                         RedirectAttributes redirect, HttpServletRequest request) {
        Self self = self(AccountSupport.principal(authentication));
        return AccountSupport.changePassword(self.user(), currentPassword, newPassword, confirmPassword,
                checks(self), journaled(self, "account.password-changed"), redirect, request);
    }

    /** Saves your own display name and recovery email ({@link AccountSupport#changeProfile}). */
    @PostMapping("/__admin/account/profile")
    public String profile(@RequestParam(required = false) String displayName,
                          @RequestParam(required = false) String recoveryEmail,
                          @RequestParam(required = false) String currentPassword, Authentication authentication,
                          RedirectAttributes redirect, HttpServletRequest request) {
        Self self = self(AccountSupport.principal(authentication));
        return AccountSupport.changeProfile(self.user(), displayName, recoveryEmail, currentPassword, checks(self),
                journaled(self, "account.profile-changed"), redirect, request);
    }

    // ---- two-factor sign-in (TwoFactorAccount) -----------------------------------------------------------------

    @PostMapping("/__admin/account/two-factor/start")
    public String startTwoFactor(Authentication authentication, RedirectAttributes redirect, HttpServletRequest request) {
        twoFactor.start(AccountSupport.principal(authentication), request, redirect);
        return "redirect:/__admin/account#two-factor";
    }

    @PostMapping("/__admin/account/two-factor/cancel")
    public String cancelTwoFactor(Authentication authentication, HttpServletRequest request) {
        twoFactor.cancel(AccountSupport.principal(authentication), request);
        return "redirect:/__admin/account#two-factor";
    }

    @PostMapping("/__admin/account/two-factor/on")
    public String turnTwoFactorOn(@RequestParam(required = false) String currentPassword,
                                  @RequestParam(required = false) String code, Authentication authentication,
                                  RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request,
                person -> twoFactor.turnOn(person, code, request, redirect));
    }

    @PostMapping("/__admin/account/two-factor/move")
    public String moveTwoFactor(@RequestParam(required = false) String currentPassword,
                                @RequestParam(required = false) String code, Authentication authentication,
                                RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request,
                person -> twoFactor.move(person, code, request, redirect));
    }

    @PostMapping("/__admin/account/two-factor/off")
    public String turnTwoFactorOff(@RequestParam(required = false) String currentPassword,
                                   @RequestParam(required = false) String code, Authentication authentication,
                                   RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request,
                person -> twoFactor.turnOff(person, code, request, redirect));
    }

    @PostMapping("/__admin/account/two-factor/recovery-codes")
    public String newRecoveryCodes(@RequestParam(required = false) String currentPassword,
                                   @RequestParam(required = false) String code, Authentication authentication,
                                   RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request,
                person -> twoFactor.newCodes(person, code, request, redirect));
    }

    @PostMapping("/__admin/account/two-factor/forget-browsers")
    public String forgetBrowsers(Authentication authentication, RedirectAttributes redirect) {
        twoFactor.guarded(redirect, () -> twoFactor.forgetBrowsers(AccountSupport.principal(authentication), redirect));
        return "redirect:/__admin/account#two-factor";
    }

    // ---- sign-in providers (SsoAccount) -------------------------------------------------------------------------

    @PostMapping("/__admin/account/sso/link")
    public String linkProvider(@RequestParam(required = false) String provider,
                               @RequestParam(required = false) String currentPassword,
                               @RequestParam(required = false) String code, Authentication authentication,
                               RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request, "#sso",
                person -> sso.link(person, console(), provider, code, request, redirect));
    }

    @PostMapping("/__admin/account/sso/unlink")
    public String unlinkProvider(@RequestParam(required = false) String link, Authentication authentication,
                                 RedirectAttributes redirect, HttpServletRequest request) {
        return sso.unlink(AccountSupport.principal(authentication), console(), link, request, redirect)
                ? "redirect:/login?logout" : "redirect:/__admin/account#sso";
    }

    private String console() {
        return siteResolver.current().orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "no bound tenancy")).id();
    }

    private String afterPassword(String currentPassword, Authentication authentication, RedirectAttributes redirect,
                                 HttpServletRequest request, java.util.function.Consumer<RunwayUserDetails> then) {
        return afterPassword(currentPassword, authentication, redirect, request, "#two-factor", then);
    }

    private String afterPassword(String currentPassword, Authentication authentication, RedirectAttributes redirect,
                                 HttpServletRequest request, String card,
                                 java.util.function.Consumer<RunwayUserDetails> then) {
        Self self = self(AccountSupport.principal(authentication));
        String refused = AccountSupport.passwordRefused(AccountSupport.principal(authentication), self.user(),
                currentPassword, checks(self), redirect, request);
        if (refused != null) {
            return refused.equals("redirect:/__admin/account") ? refused + card : refused; // else to the sign-in page
        }
        twoFactor.guarded(redirect, () -> then.accept(AccountSupport.principal(authentication)));
        return "redirect:/__admin/account" + card;
    }

    /** The shared rules, with each wrong current password journaled in the site the request was made on. */
    private AccountSupport.Checks checks(Self self) {
        String siteId = siteResolver.current().map(site -> site.id()).orElse(null);
        java.util.function.Consumer<String> onWrong = siteId == null ? ip -> { }
                : ip -> siteLog.audit(siteId, self.user().username(), "account.password-check-failed", "ip=" + ip);
        return new AccountSupport.Checks(passwordEncoder, loginGate, messages, "/__admin/account", "/login",
                wrongPasswords, onWrong);
    }

    /** The signed-in user's own record and how to change it. */
    private record Self(User user, Function<UnaryOperator<User>, Optional<User>> update) {
    }

    /**
     * Loads the principal's own record from the right store: a tenant superadmin from {@link TenantMasterStore}, a
     * site user from the bound site's {@link SiteUserStore}.
     */
    private Self self(RunwayUserDetails principal) {
        if (principal.master()) {
            return new Self(byId(masters.list(), principal.principalId()),
                    change -> masters.update(principal.principalId(), change));
        }
        String tenancyId = siteResolver.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy")).id();
        return new Self(byId(siteUsers.list(tenancyId), principal.principalId()),
                change -> siteUsers.update(tenancyId, principal.principalId(), change));
    }

    /**
     * The update, journaled in the site the request was made on, as the app console does for its accounts, and only
     * when it changed something.
     */
    private Function<UnaryOperator<User>, Optional<User>> journaled(Self self, String action) {
        String siteId = siteResolver.current().map(site -> site.id()).orElse(null);
        return siteId == null ? self.update() : change -> AccountSupport.journaled(self.update(), change,
                () -> siteLog.audit(siteId, self.user().username(), action, ""));
    }

    private static User byId(java.util.List<User> candidates, String principalId) {
        return candidates.stream().filter(user -> user.principalId().equals(principalId)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "no account"));
    }
}
