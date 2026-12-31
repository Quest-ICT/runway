package mx.quest.runway.console;

import jakarta.servlet.http.HttpServletRequest;
import mx.quest.runway.mail.PlatformMailer;
import java.util.Optional;
import mx.quest.runway.recovery.RecoveryLinks;
import mx.quest.runway.security.SignInPrompt;
import mx.quest.runway.security.SsoSignIns;
import mx.quest.runway.sso.SsoSettings;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Serves the application-realm sign-in page ({@code GET /app/login}) on the operator chrome — a standalone,
 * menu-less Thymeleaf page (the login layout deliberately omits the topbar/menu but keeps the chrome and the
 * messages area). The {@code POST /app/login} is handled by Spring Security's form-login filter
 * ({@code AppSecurityConfig}), not a controller; the {@code ?error} / {@code ?logout} flags drive the page's
 * alerts. Replaces the interim {@code @ResponseBody} login that {@code AppConsoleController} used to serve.
 *
 * <p>The {@code recoveryEnabled} flag drives the "Forgot your password?" link: it is shown only when the
 * platform mail account is configured and the console has a known address for the link ({@link RecoveryLinks});
 * there is no way to email a usable reset link otherwise.
 */
@Controller
public class AppLoginController {

    private final PlatformMailer mailer;
    private final RecoveryLinks links;
    private final SsoSignIns sso;

    public AppLoginController(PlatformMailer mailer, RecoveryLinks links, SsoSignIns sso) {
        this.sso = sso;
        this.mailer = mailer;
        this.links = links;
    }

    @GetMapping("/app/login")
    public String login(Model model, HttpServletRequest request) {
        Optional<SignInPrompt> prompt = SignInPrompt.of(request);
        if (prompt.isPresent()) {
            model.addAttribute("prompt", prompt.get());
            model.addAttribute("loginPath", "/app/login");
            model.addAttribute("consoleName", "Runway");
            return SignInPrompt.VIEW;
        }
        model.addAttribute("recoveryEnabled", mailer.isConfigured() && links.appBase(request).isPresent());
        sso.show(model, SsoSettings.PLATFORM, request);
        return "operator/login-app";
    }
}
