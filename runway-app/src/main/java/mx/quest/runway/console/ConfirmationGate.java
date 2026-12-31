package mx.quest.runway.console;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import mx.quest.runway.security.RecentConfirmation;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SecondFactorConfirmation;
import mx.quest.runway.web.RequestPaths;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.server.PathContainer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.FlashMap;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.support.RequestContextUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Asks a person with two-factor sign-in for a code before a change that <b>gives somebody a way in</b>: accounts and their
 * rights, API tokens, a restore, the mail account that carries reset links, where a console answers, a plugin and its
 * settings, the server settings, and what the sign-in itself asks. Without it, whoever borrows an open session could make themselves an account or a token, and the
 * second factor would have protected nothing.
 *
 * <p>One code counts for {@link RecentConfirmation#LASTS}. The screens those changes are made on show a card that asks for
 * it (the shell's {@code confirmPage}); a change sent without it is refused and nothing is done. People without a second
 * factor are not asked, and an API token never comes this way.
 *
 * <p>The list is by path, checked before any controller runs, so that no screen can forget to ask.
 */
@Controller
public class ConfirmationGate implements HandlerInterceptor, WebMvcConfigurer {

    /** Stands for a change made on the screen with the same address. */
    private static final String ITSELF = "";

    /** The guarded changes ({@code POST}), and the screen each is made on. */
    static final Map<PathPattern, String> GUARDED = guarded(
            "/__app/users/**", "/__app/users",
            "/__app/masters/**", "/__app/masters",
            "/__app/permissions/**", "/__app/permissions",
            "/__app/api-tokens", "/__app/api-tokens",
            "/__app/api-tokens/rotate", "/__app/api-tokens",
            "/__app/api-tokens/reactivate", "/__app/api-tokens",
            "/__app/backups/create-site", "/__app/backups",
            "/__app/backups/{siteId}/restore", "/__app/backups",
            "/__app/backups/{siteId}/{name}/restore", "/__app/backups",
            "/__app/settings", "/__app/settings",
            "/__app/settings/confirm-mail", "/__app/settings",
            "/__app/settings/sign-in", "/__app/settings",
            "/__app/sso", "/__app/sso",
            "/__app/sso/{id}/use", "/__app/sso",
            "/__app/sso/{id}/remove", "/__app/sso",
            "/__app/sites/create", "/__app/sites",
            "/__app/sites/install-demo", "/__app/sites",
            "/__app/sites/{id}/hosts", "/__app/sites",
            "/__app/plugins/upload", "/__app/plugins",
            "/__app/plugins/{id}/enable", "/__app/plugins",
            "/__app/plugins/{id}/retry", "/__app/plugins",
            "/__app/plugins/{id}/settings", ITSELF,
            "/__app/config/{screen}", ITSELF,
            "/__app/config/{screen}/adopt", "/__app/config",
            "/__admin/users/**", "/__admin/users",
            "/__admin/permissions/**", "/__admin/permissions",
            "/__admin/api-tokens", "/__admin/api-tokens",
            "/__admin/api-tokens/rotate", "/__admin/api-tokens",
            "/__admin/api-tokens/reactivate", "/__admin/api-tokens",
            "/__admin/backups/restore", "/__admin/backups",
            "/__admin/backups/{name}/restore", "/__admin/backups",
            "/__admin/config/sign-in", "/__admin/config");

    private static Map<PathPattern, String> guarded(String... pairs) {
        Map<PathPattern, String> rules = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            rules.put(PathPatternParser.defaultInstance.parse(pairs[i]), pairs[i + 1]);
        }
        return rules;
    }

    private final SecondFactorConfirmation confirmation;
    private final MessageSource messages;

    public ConfirmationGate(SecondFactorConfirmation confirmation,
                            @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.confirmation = confirmation;
        this.messages = messages;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/__app/**", "/__admin/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        if (!"POST".equals(request.getMethod()) || !mustConfirm(request, person().orElse(null))) {
            return true;
        }
        PathContainer path = PathContainer.parsePath(request.getRequestURI().substring(request.getContextPath().length()));
        for (Map.Entry<PathPattern, String> rule : GUARDED.entrySet()) {
            if (rule.getKey().matches(path)) {
                FlashMap flash = RequestContextUtils.getOutputFlashMap(request);
                flash.put("error", message("op.confirm.first"));
                String screen = screenOf(rule.getValue(), RequestPaths.normalized(request));
                RequestContextUtils.saveOutputFlashMap(screen, request, response);
                response.sendRedirect(screen);
                return false;
            }
        }
        return true;
    }

    /**
     * The screen {@code request} shows, when its changes need a code that was not given yet; the shell then shows the card
     * that asks for it.
     */
    static Optional<String> page(HttpServletRequest request, RunwayUserDetails person) {
        String path = RequestPaths.normalized(request);
        return person != null && !person.secondFactorId().isEmpty() && !RecentConfirmation.fresh(request, person)
                && isScreen(path) ? Optional.of(path) : Optional.empty();
    }

    /** Where a refused change goes back to. */
    private static String screenOf(String screen, String change) {
        if (screen.equals("/__app/config")) {
            return change.replaceFirst("/adopt$", ""); // that screen has the change's address without its last part
        }
        return screen.equals(ITSELF) ? change : screen;
    }

    /** Whether guarded changes are made on the screen at {@code path}. Only plain addresses: it may come from a form. */
    private static boolean isScreen(String path) {
        if (!path.matches("/[A-Za-z0-9/_.-]+") || path.contains("..")) {
            return false;
        }
        PathContainer parsed = PathContainer.parsePath(path);
        return GUARDED.entrySet().stream().anyMatch(rule -> rule.getValue().equals(ITSELF)
                ? rule.getKey().matches(parsed) : rule.getValue().equals(path));
    }

    /** The session's own word on the second factor: {@code AccountStateFilter} ends it when that is no longer true. */
    private static boolean mustConfirm(HttpServletRequest request, RunwayUserDetails person) {
        return person != null && !person.secondFactorId().isEmpty() && !RecentConfirmation.given(request, person);
    }

    /** Takes the code of the card and goes back to the screen it was on. */
    @PostMapping({"/__app/account/confirm", "/__admin/account/confirm"})
    public String confirm(@RequestParam(required = false) String code, @RequestParam(required = false) String back,
                          Authentication authentication, HttpServletRequest request, RedirectAttributes redirect) {
        RunwayUserDetails person = AccountSupport.principal(authentication);
        Optional<String> refusal = confirmation.refusal(person, code, request);
        if (refusal.isPresent()) {
            redirect.addFlashAttribute("error", messages.getMessage(refusal.get(), null, refusal.get(),
                    LocaleContextHolder.getLocale())); // no arguments: those sentences are not patterns
        } else {
            redirect.addFlashAttribute("flash", message("op.confirm.done"));
        }
        String console = RequestPaths.normalized(request).startsWith("/__app/") ? "/__app/" : "/__admin/";
        return "redirect:" + (back != null && back.startsWith(console) && isScreen(back) ? back
                : console + "account");
    }

    private static Optional<RunwayUserDetails> person() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof RunwayUserDetails person
                ? Optional.of(person) : Optional.empty();
    }

    /** One of this class's own sentences, which are written as patterns for the minutes. */
    private String message(String key) {
        return messages.getMessage(key, new Object[] {RecentConfirmation.LASTS.toMinutes()}, key,
                LocaleContextHolder.getLocale());
    }
}
