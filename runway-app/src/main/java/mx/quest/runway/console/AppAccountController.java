package mx.quest.runway.console;

import mx.quest.runway.sso.SsoSettings;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.LoginAttemptGate;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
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
 * The application operator's own <b>Account</b> ({@code /__app/account}): your display name and recovery email, and
 * your password. No admin
 * gate — every authenticated app user may change their <em>own</em> credential — but the current password must
 * verify first, and it only ever touches the signed-in principal's own record ({@link AppUserStore}). Wrong current
 * passwords are limited and journaled ({@link AccountSupport}). Shares the {@code operator/account} form template
 * with the tenant account.
 */
@Controller
public class AppAccountController {

    private final AppUserStore users;
    private final PasswordEncoder passwordEncoder;
    private final AppActivityLog activity;
    private final LoginAttemptGate loginGate;
    private final MessageSource messages;
    private final WrongPasswordCounter wrongPasswords;
    private final TwoFactorAccount twoFactor;
    private final SsoAccount sso;

    public AppAccountController(AppUserStore users, PasswordEncoder passwordEncoder, AppActivityLog activity,
                                LoginAttemptGate loginGate,
                                @Qualifier("operatorAwareMessageSource") MessageSource messages,
                                WrongPasswordCounter wrongPasswords, TwoFactorAccount twoFactor, SsoAccount sso) {
        this.sso = sso;
        this.twoFactor = twoFactor;
        this.wrongPasswords = wrongPasswords;
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.activity = activity;
        this.loginGate = loginGate;
        this.messages = messages;
    }

    @GetMapping("/__app/account")
    public String form(Authentication authentication, Model model, HttpServletRequest request) {
        twoFactor.show(AccountSupport.principal(authentication), model, request);
        sso.show(AccountSupport.principal(authentication), SsoSettings.PLATFORM, model, request);
        model.addAttribute("self", self(authentication));
        model.addAttribute("accountAction", "/__app/account");
        model.addAttribute("contentTemplate", "operator/account");
        model.addAttribute("pageTitleKey", "op.account.title");
        return "operator/op-layout";
    }

    @PostMapping("/__app/account")
    public String change(@RequestParam String currentPassword, @RequestParam String newPassword,
                         @RequestParam String confirmPassword, Authentication authentication,
                         RedirectAttributes redirect, HttpServletRequest request) {
        User self = self(authentication);
        return AccountSupport.changePassword(self, currentPassword, newPassword, confirmPassword, checks(self),
                journaled(self, "account.password-changed"), redirect, request);
    }

    /** Saves your own display name and recovery email ({@link AccountSupport#changeProfile}). */
    @PostMapping("/__app/account/profile")
    public String profile(@RequestParam(required = false) String displayName,
                          @RequestParam(required = false) String recoveryEmail,
                          @RequestParam(required = false) String currentPassword, Authentication authentication,
                          RedirectAttributes redirect, HttpServletRequest request) {
        User self = self(authentication);
        return AccountSupport.changeProfile(self, displayName, recoveryEmail, currentPassword, checks(self),
                journaled(self, "account.profile-changed"), redirect, request);
    }

    // ---- two-factor sign-in (TwoFactorAccount) -----------------------------------------------------------------

    @PostMapping("/__app/account/two-factor/start")
    public String startTwoFactor(Authentication authentication, RedirectAttributes redirect, HttpServletRequest request) {
        twoFactor.start(AccountSupport.principal(authentication), request, redirect);
        return "redirect:/__app/account#two-factor";
    }

    @PostMapping("/__app/account/two-factor/cancel")
    public String cancelTwoFactor(Authentication authentication, HttpServletRequest request) {
        twoFactor.cancel(AccountSupport.principal(authentication), request);
        return "redirect:/__app/account#two-factor";
    }

    @PostMapping("/__app/account/two-factor/on")
    public String turnTwoFactorOn(@RequestParam(required = false) String currentPassword,
                                  @RequestParam(required = false) String code, Authentication authentication,
                                  RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request,
                person -> twoFactor.turnOn(person, code, request, redirect));
    }

    @PostMapping("/__app/account/two-factor/move")
    public String moveTwoFactor(@RequestParam(required = false) String currentPassword,
                                @RequestParam(required = false) String code, Authentication authentication,
                                RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request,
                person -> twoFactor.move(person, code, request, redirect));
    }

    @PostMapping("/__app/account/two-factor/off")
    public String turnTwoFactorOff(@RequestParam(required = false) String currentPassword,
                                   @RequestParam(required = false) String code, Authentication authentication,
                                   RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request,
                person -> twoFactor.turnOff(person, code, request, redirect));
    }

    @PostMapping("/__app/account/two-factor/recovery-codes")
    public String newRecoveryCodes(@RequestParam(required = false) String currentPassword,
                                   @RequestParam(required = false) String code, Authentication authentication,
                                   RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request,
                person -> twoFactor.newCodes(person, code, request, redirect));
    }

    @PostMapping("/__app/account/two-factor/forget-browsers")
    public String forgetBrowsers(Authentication authentication, RedirectAttributes redirect) {
        twoFactor.guarded(redirect, () -> twoFactor.forgetBrowsers(AccountSupport.principal(authentication), redirect));
        return "redirect:/__app/account#two-factor";
    }

    // ---- sign-in providers (SsoAccount) -------------------------------------------------------------------------

    @PostMapping("/__app/account/sso/link")
    public String linkProvider(@RequestParam(required = false) String provider,
                               @RequestParam(required = false) String currentPassword,
                               @RequestParam(required = false) String code, Authentication authentication,
                               RedirectAttributes redirect, HttpServletRequest request) {
        return afterPassword(currentPassword, authentication, redirect, request, "#sso",
                person -> sso.link(person, SsoSettings.PLATFORM, provider, code, request, redirect));
    }

    @PostMapping("/__app/account/sso/unlink")
    public String unlinkProvider(@RequestParam(required = false) String link, Authentication authentication,
                                 RedirectAttributes redirect, HttpServletRequest request) {
        return sso.unlink(AccountSupport.principal(authentication), SsoSettings.PLATFORM, link, request, redirect)
                ? "redirect:/app/login?logout" : "redirect:/__app/account#sso";
    }

    private String afterPassword(String currentPassword, Authentication authentication, RedirectAttributes redirect,
                                 HttpServletRequest request, java.util.function.Consumer<RunwayUserDetails> then) {
        return afterPassword(currentPassword, authentication, redirect, request, "#two-factor", then);
    }

    private String afterPassword(String currentPassword, Authentication authentication, RedirectAttributes redirect,
                                 HttpServletRequest request, String card,
                                 java.util.function.Consumer<RunwayUserDetails> then) {
        User self = self(authentication);
        String refused = AccountSupport.passwordRefused(AccountSupport.principal(authentication), self,
                currentPassword, checks(self), redirect, request);
        if (refused != null) {
            return refused.equals("redirect:/__app/account") ? refused + card : refused; // else to the sign-in page
        }
        twoFactor.guarded(redirect, () -> then.accept(AccountSupport.principal(authentication)));
        return "redirect:/__app/account" + card;
    }

    /** The update of the caller's own record, journaled only when it changed something. */
    private Function<UnaryOperator<User>, Optional<User>> journaled(User self, String action) {
        return change -> AccountSupport.journaled(own -> users.update(self.principalId(), own), change,
                () -> activity.record(self.username(), action, ""));
    }

    private AccountSupport.Checks checks(User self) {
        return new AccountSupport.Checks(passwordEncoder, loginGate, messages, "/__app/account", "/app/login",
                wrongPasswords, ip -> activity.record(self.username(), "account.password-check-failed", "ip=" + ip));
    }

    private User self(Authentication authentication) {
        RunwayUserDetails principal = AccountSupport.principal(authentication);
        return users.findByPrincipalId(principal.principalId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "no account"));
    }
}
