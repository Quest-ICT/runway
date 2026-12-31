package mx.quest.runway.console;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.ui.Model;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import mx.quest.runway.security.AccountStateFilter;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SecondFactorConfirmation;
import mx.quest.runway.security.SsoSignIn;
import mx.quest.runway.security.SsoSignIns;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.twofactor.AccountRef;

/**
 * The <b>Sign-in providers</b> card of the Account screen, on both consoles: a person links their own account to themselves
 * at a provider, and unlinks it. Linking adds a way in, so it needs the current password, and a code from whoever has two
 * factors; the controllers check the password first.
 */
@Component
public class SsoAccount {

    private static final Logger log = LoggerFactory.getLogger(SsoAccount.class);
    /** For how long after linking the screen may say so; the address that asks for it can be written by anybody. */
    private static final long JUST_LINKED = Duration.ofMinutes(2).toMillis();
    private static final DateTimeFormatter SHOWN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm xxx");

    /**
     * @param provider the provider's name, or its issuer when no provider here has it any more
     * @param as       what the provider called the person when they linked it
     * @param current  whether the open session was made through this link, and ends with it
     */
    public record Linked(String id, String provider, String as, String since, boolean current) {
    }

    /**
     * What the card shows.
     *
     * @param offered     providers the account could be linked to
     * @param ready       the one whose link may be followed now, the password having been checked; else {@code null}
     * @param hasPassword whether the account has a password; one made by a provider's rule has none
     */
    public record Card(List<Linked> links, List<SsoSignIns.Button> offered, SsoSignIns.Button ready, String loginPath,
                       boolean hasPassword) {
        /** Whether there is anything to show. */
        public boolean shown() {
            return !links.isEmpty() || !offered.isEmpty();
        }
    }

    private final SsoSignIns signIns;
    private final SsoSettingsStore settings;
    private final SsoLinkStore links;
    private final AppUserStore appUsers;
    private final SiteStore sites;
    private final SecondFactorConfirmation confirmation;
    private final MessageSource messages;

    public SsoAccount(SsoSignIns signIns, SsoSettingsStore settings, SsoLinkStore links,
                      AppUserStore appUsers, SiteStore sites, SecondFactorConfirmation confirmation,
                      @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.signIns = signIns;
        this.settings = settings;
        this.links = links;
        this.appUsers = appUsers;
        this.sites = sites;
        this.confirmation = confirmation;
        this.messages = messages;
    }

    /** @param console {@link SsoSettings#PLATFORM} or the site's id */
    void show(RunwayUserDetails person, String console, Model model, HttpServletRequest request) {
        AccountRef account = confirmation.account(person);
        SsoSettings providers = settings.current();
        List<SsoLinkStore.Link> own;
        boolean readable = true;
        try {
            own = links.of(account, person.realm());
        } catch (RuntimeException unreadable) {
            log.warn("the links of an account to sign-in providers cannot be read: {}", unreadable.toString());
            own = List.of();
            readable = false;
        }
        List<Linked> shown = own.stream().map(link -> new Linked(link.id(), providers.providers().stream()
                .filter(p -> p.issuer().equals(link.issuer())).map(SsoSettings.Provider::name).findFirst()
                .orElse(link.issuer()), link.shownAs(), SHOWN.format(Instant.ofEpochMilli(link.linkedAt()).atZone(ZoneId.systemDefault())),
                person.throughProviderLink(link.id()))).toList();
        List<SsoLinkStore.Link> have = own;
        List<SsoSignIns.Button> offered = !readable ? List.of() : signIns.buttons(console).stream().filter(button -> providers.provider(button.id())
                .filter(p -> have.stream().noneMatch(link -> link.issuer().equals(p.issuer()))).isPresent()).toList();
        model.addAttribute("sso", new Card(shown, offered, offered.stream()
                .filter(button -> SsoSignIn.linkingAllowed(request, person, console, button.id())).findFirst().orElse(null),
                console.equals(SsoSettings.PLATFORM) ? "/app/login" : "/login", !person.user().passwordHash().isEmpty()));
        if (!readable) {
            model.addAttribute("ssoProblem", "op.sso.error.linksUnreadable");
        } else {
            SsoSignIns.problem(request).ifPresent(key -> model.addAttribute("ssoProblem", key));
        }
        long now = System.currentTimeMillis();
        model.addAttribute("ssoLinked", request.getParameter("sso-linked") != null
                && own.stream().anyMatch(link -> Math.abs(now - link.linkedAt()) < JUST_LINKED));
    }

    /** Opens the way to the provider, the password having been checked. */
    void link(RunwayUserDetails person, String console, String providerId, String code, HttpServletRequest request,
              RedirectAttributes redirect) {
        if (signIns.buttons(console).stream().noneMatch(button -> button.id().equals(providerId))) {
            say(redirect, "error", "op.sso.error.notFound");
        } else if (person.secondFactorId().isEmpty() || confirmation.refusal(person, code, request)
                .map(refusal -> {
                    say(redirect, "error", refusal);
                    return refusal;
                }).isEmpty()) {
            SsoSignIn.allowLinking(request, person, console, providerId);
        }
    }

    /**
     * Removes one of the person's own links, unless nothing would be left that lets them in to {@code console}: a password
     * counts only where the console takes it, and a link only while its provider is used there. A site superadmin has one set
     * of links for all their sites, so none of those may be lost by it either.
     *
     * @return whether the open session was made through that link, and has ended with it
     */
    synchronized boolean unlink(RunwayUserDetails person, String console, String linkId, HttpServletRequest request,
                                RedirectAttributes redirect) {
        AccountRef account = confirmation.account(person);
        try {
            List<SsoLinkStore.Link> own = links.of(account, person.realm());
            if (onlyWayIn(person, own, linkId, console)) {
                say(redirect, "error", "op.sso.error.onlyWayIn");
                return false;
            }
            Optional<String> lost = otherSites(person, account, console).filter(site -> onlyWayIn(person, own, linkId, site))
                    .findFirst();
            if (lost.isPresent()) {
                say(redirect, "error", "op.sso.error.onlyWayInAt", sites.find(lost.get()).map(Site::name)
                        .filter(name -> !name.isBlank()).orElse(lost.get()));
                return false;
            }
            if (!links.remove(account, person.realm(), linkId)) {
                return false;
            }
        } catch (UncheckedIOException unreadable) {
            log.error("an account could not be unlinked from a sign-in provider", unreadable);
            say(redirect, "error", "op.sso.error.linksUnreadable");
            return false;
        }
        confirmation.journal(person, "account.provider-unlinked", "");
        if (person.throughProviderLink(linkId)) {
            AccountStateFilter.signOutIfSelf(request, person.user());
            return true;
        }
        say(redirect, "flash", "op.sso.unlinked");
        return false;
    }

    /** Whether the person comes in to {@code console} through the link {@code linkId} and could not without it. */
    private boolean onlyWayIn(RunwayUserDetails person, List<SsoLinkStore.Link> own, String linkId, String console) {
        return own.stream().anyMatch(link -> link.id().equals(linkId) && letsIn(link, console))
                && !passwordLetsIn(person, console)
                && own.stream().noneMatch(link -> !link.id().equals(linkId) && letsIn(link, console));
    }

    /** The other sites a site superadmin manages where people sign in through a provider; of anybody else, none. */
    private Stream<String> otherSites(RunwayUserDetails person, AccountRef account, String console) {
        if (account.siteId() != null || person.realm() != Realm.TENANT) {
            return Stream.empty();
        }
        return settings.current().providers().stream().flatMap(provider -> provider.uses().stream())
                .map(SsoSettings.Use::console).distinct().filter(site -> !site.equals(SsoSettings.PLATFORM)
                        && !site.equals(console) && person.user().assignedTo(site) && sites.exists(site));
    }

    /** Whether people can sign in to {@code console} through the link; any may count again while the settings cannot be read. */
    private boolean letsIn(SsoLinkStore.Link link, String console) {
        return !settings.readable() || settings.current().signInOn(console).stream()
                .anyMatch(provider -> provider.issuer().equals(link.issuer()));
    }

    private boolean passwordLetsIn(RunwayUserDetails person, String console) {
        return !person.user().passwordHash().isEmpty() && (!settings.current().requiredOn(console)
                || console.equals(SsoSettings.PLATFORM) && appUsers.isPinned(person.principalId()));
    }

    private void say(RedirectAttributes redirect, String kind, String key, Object... arguments) {
        redirect.addFlashAttribute(kind, messages.getMessage(key, arguments, key, LocaleContextHolder.getLocale()));
    }
}
