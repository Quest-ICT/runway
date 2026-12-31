package mx.quest.runway.security;

import java.util.Optional;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import org.springframework.security.authentication.AuthenticationEventPublisher;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.stereotype.Component;

/** Builds each realm's {@link SecondFactorSignIn} for its security chain. */
@Component
class SecondFactorSignIns {

    private final TwoFactorService twoFactor;
    private final SignInSettingsStore settings;
    private final LoginAttemptGate gate;
    private final SignInNotices notices;
    private final AuthenticationEventPublisher events;
    private final AppUserStore appUsers;
    private final SiteUserStore siteUsers;
    private final TenantMasterStore masters;
    private final SiteResolver sites;
    private final AppActivityLog activity;
    private final SiteLogService siteLog;
    private final SsoSettingsStore sso;
    private final SsoLinkStore links;

    SecondFactorSignIns(TwoFactorService twoFactor, SignInSettingsStore settings, LoginAttemptGate gate,
                        SignInNotices notices, AuthenticationEventPublisher events, AppUserStore appUsers,
                        SiteUserStore siteUsers, TenantMasterStore masters, SiteResolver sites, AppActivityLog activity,
                        SiteLogService siteLog, SsoSettingsStore sso, SsoLinkStore links) {
        this.links = links;
        this.sso = sso;
        this.twoFactor = twoFactor;
        this.settings = settings;
        this.gate = gate;
        this.notices = notices;
        this.events = events;
        this.appUsers = appUsers;
        this.siteUsers = siteUsers;
        this.masters = masters;
        this.sites = sites;
        this.activity = activity;
        this.siteLog = siteLog;
    }

    SecondFactorSignIn application(SecurityContextRepository contexts, CsrfTokenRepository csrf) {
        return new SecondFactorSignIn(new SecondFactorSignIn.RealmRules("/app/login", "/__app", "/__app/account", null,
                request -> "Runway " + request.getServerName(), () -> "Runway", appUsers::findByPrincipalId,
                user -> AccountRef.platform(user.principalId())),
                user -> !appUsers.isPinned(user.principalId()) && passwordRefused(user, SsoSettings.PLATFORM,
                        AccountRef.platform(user.principalId()), settings.platform().required()),
                SignInJournal.platform(activity),
                twoFactor, settings, gate, notices, events, contexts, csrf);
    }

    SecondFactorSignIn tenant(SecurityContextRepository contexts, CsrfTokenRepository csrf) {
        return new SecondFactorSignIn(new SecondFactorSignIn.RealmRules("/login", "/__admin", "/__admin/account",
                () -> sites.current().map(Site::id),
                request -> sites.current().map(Site::name).orElse("Runway"),
                () -> sites.current().map(Site::name).orElse("Runway"), this::ofThisSite, this::accountOf),
                user -> sites.current().map(Site::id).filter(site -> passwordRefused(user, site, accountOf(user),
                        settings.requiredOn(site))).isPresent(),
                SignInJournal.site(sites, siteLog), twoFactor, settings, gate, notices, events, contexts, csrf);
    }

    /**
     * Whether {@code console} takes no password of this account. Everybody's where it refuses passwords; and that of a linked
     * account that has no second factor where one is required and the provider's own counts. Such a person never sets one up,
     * because they come in through the provider, so whoever has the password would be let through to set up their own phone.
     */
    private boolean passwordRefused(User user, String console, AccountRef account, boolean secondFactorRequired) {
        SsoSettings now = sso.current();
        return now.requiredOn(console) || secondFactorRequired && twoFactor.enrolmentId(account).isEmpty()
                && links.of(account, user.realm()).stream().anyMatch(link -> now.signInOn(console).stream()
                        .anyMatch(provider -> provider.checksSecondFactor() && provider.issuer().equals(link.issuer())));
    }

    private Optional<User> ofThisSite(String principalId) {
        return sites.current().flatMap(site -> siteUsers.findByPrincipalId(site.id(), principalId)
                .or(() -> masters.findByPrincipalId(principalId).filter(master -> master.assignedTo(site.id()))));
    }

    /**
     * A superadmin has one second factor for every site they manage; a site's own user has theirs with the site. The same
     * rule as {@link SecondFactorConfirmation#account}.
     */
    private AccountRef accountOf(User user) {
        return user.master() ? AccountRef.platform(user.principalId()) : AccountRef.siteUser(sites.current().map(Site::id)
                .orElseThrow(() -> new IllegalStateException("no site is bound to this request")), user.principalId());
    }
}
