package mx.quest.runway.security;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import org.springframework.ui.Model;

import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.sso.OidcClient;
import mx.quest.runway.sso.SsoSecrets;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettingsStore;

/** Builds each realm's {@link SsoSignIn} for its security chain, and tells the sign-in pages what to offer. */
@Component
public class SsoSignIns {

    /** A provider's button. */
    public record Button(String id, String name) {
    }

    private final SsoSettingsStore settings;
    private final SsoSecrets secrets;
    private final OidcClient providers;
    private final SsoAccounts accounts;
    private final SiteResolver sites;
    private final AppActivityLog activity;
    private final SiteLogService siteLog;
    private final AppUserStore appUsers;

    public SsoSignIns(SsoSettingsStore settings, SsoSecrets secrets, OidcClient providers, SsoAccounts accounts,
                      SiteResolver sites, AppActivityLog activity, SiteLogService siteLog, AppUserStore appUsers) {
        this.appUsers = appUsers;
        this.settings = settings;
        this.secrets = secrets;
        this.providers = providers;
        this.accounts = accounts;
        this.sites = sites;
        this.activity = activity;
        this.siteLog = siteLog;
    }

    SsoSignIn application(SecondFactorSignIn next) {
        return new SsoSignIn(new SsoSignIn.RealmRules("/app/login", "/__app/account",
                () -> Optional.of(SsoSettings.PLATFORM), user -> !appUsers.isPinned(user.principalId())
                        && settings.current().requiredOn(SsoSettings.PLATFORM)), settings, secrets, providers, accounts, next,
                SignInJournal.platform(activity));
    }

    SsoSignIn tenant(SecondFactorSignIn next) {
        return new SsoSignIn(new SsoSignIn.RealmRules("/login", "/__admin/account", () -> sites.current().map(Site::id),
                user -> sites.current().map(Site::id).filter(settings.current()::requiredOn).isPresent()),
                settings, secrets, providers, accounts, next, SignInJournal.site(sites, siteLog));
    }

    /** The providers people can sign in to {@code console} with. */
    public List<Button> buttons(String console) {
        return settings.current().signInOn(console).stream().map(p -> new Button(p.id(), p.name())).toList();
    }

    /** What a sign-in page shows: the buttons, whether passwords are refused, and why the last attempt failed. */
    public void show(Model model, String console, HttpServletRequest request) {
        model.addAttribute("ssoButtons", buttons(console));
        model.addAttribute("ssoRequired", settings.current().requiredOn(console));
        if (request.getAttribute(SsoSignIn.OFFER_ATTRIBUTE) instanceof SsoNewAccount asked) {
            model.addAttribute("ssoNewAccount", asked.username());
            model.addAttribute("ssoNewAccountId", asked.id());
        }
        problem(request).ifPresent(key -> model.addAttribute("ssoProblem", key));
    }

    /** The message key of the problem in the address; only one of ours, since anybody can write an address. */
    public static Optional<String> problem(HttpServletRequest request) {
        String sent = request.getParameter(SsoSignIn.PROBLEM_PARAM);
        for (SsoSignIn.Problem problem : SsoSignIn.Problem.values()) {
            if (problem.key().equals(sent == null ? null : sent.toLowerCase(Locale.ROOT))) {
                return Optional.of("op.sso.problem." + problem.key());
            }
        }
        return Optional.empty();
    }
}
