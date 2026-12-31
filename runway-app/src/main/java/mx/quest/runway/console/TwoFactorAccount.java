package mx.quest.runway.console;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import mx.quest.runway.security.AccountStateFilter;
import mx.quest.runway.security.NewRecoveryCodes;
import mx.quest.runway.security.RecentConfirmation;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SecondFactorConfirmation;
import mx.quest.runway.security.SignInNotices;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.ui.Model;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The <b>Two-factor sign-in</b> card of the Account screen, on both consoles: a person turns their own second factor on
 * and off, makes new recovery codes and makes Runway forget the browsers it remembers. Nobody does it for them; an
 * administrator can only remove one ({@code ops.users.SecondFactors}).
 *
 * <p>Turning it on needs the current password and a code; everything that weakens it needs the current password and a
 * code as well, so that a borrowed session is not enough. The controllers check the password first ({@link AccountSupport}).
 */
@Component
public class TwoFactorAccount {

    private static final Logger log = LoggerFactory.getLogger(TwoFactorAccount.class);
    private static final String SETUP_KEY = "RUNWAY_TWO_FACTOR_SETUP::";
    private static final Duration SETUP_LIFETIME = Duration.ofMinutes(20);
    private static final DateTimeFormatter SHOWN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm xxx");

    /** A secret being set up, encrypted, in the session; {@code replacing} when it takes the place of another phone's. */
    private record PendingSetup(String sealedSecret, long startedAt, boolean replacing) implements Serializable {
        private static final long serialVersionUID = 1L;
    }

    /**
     * What the card shows.
     *
     * @param on           whether the second factor is on
     * @param since        when it was turned on
     * @param recoveryLeft recovery codes still unused
     * @param browsers     browsers remembered
     * @param available    whether this server can set one up
     * @param required     whether this console requires one, so it cannot be turned off
     * @param setup        the QR code and secret while it is being set up, else {@code null}
     * @param newCodes     recovery codes to show now, once
     * @param unreadable   whether the stored state cannot be read
     */
    public record Card(boolean on, String since, int recoveryLeft, int browsers, boolean available, boolean required,
                       TwoFactorService.Setup setup, List<String> newCodes, boolean unreadable) {
    }

    private final TwoFactorService twoFactor;
    private final SecondFactorConfirmation confirmation;
    private final SignInSettingsStore settings;
    private final SignInNotices notices;
    private final SiteResolver sites;
    private final MessageSource messages;

    public TwoFactorAccount(TwoFactorService twoFactor, SecondFactorConfirmation confirmation,
                            SignInSettingsStore settings, SignInNotices notices, SiteResolver sites,
                            @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.twoFactor = twoFactor;
        this.confirmation = confirmation;
        this.settings = settings;
        this.notices = notices;
        this.sites = sites;
        this.messages = messages;
    }

    /** Runs {@code change}; a damaged file, or a cluster that does not answer, is a message and never an error page. */
    void guarded(RedirectAttributes redirect, Runnable change) {
        try {
            change.run();
        } catch (UncheckedIOException unreadable) {
            log.error("a second factor could not be changed", unreadable);
            say(redirect, "error", "op.twoFactor.unreadable");
        }
    }

    void show(RunwayUserDetails person, Model model, HttpServletRequest request) {
        model.addAttribute("twoFactor", card(person, request));
    }

    private Card card(RunwayUserDetails person, HttpServletRequest request) {
        List<String> codes = NewRecoveryCodes.take(request, twoFactor, confirmation.account(person));
        Optional<TwoFactorService.Status> read;
        try {
            read = twoFactor.status(confirmation.account(person));
        } catch (RuntimeException unreadable) {
            return new Card(false, "", 0, 0, false, false, null, codes, true);
        }
        Optional<TwoFactorService.Status> status = read;
        TwoFactorService.Setup setup = pending(person, request).filter(p -> p.replacing() == status.isPresent())
                .map(p -> twoFactor.setup(confirmation.consoleName(person, request), person.getUsername(),
                        twoFactor.unseal(p.sealedSecret()))).orElse(null);
        return new Card(status.isPresent(),
                status.map(s -> SHOWN.format(Instant.ofEpochMilli(s.enabledAt()).atZone(ZoneId.systemDefault()))).orElse(""),
                status.map(TwoFactorService.Status::recoveryLeft).orElse(0),
                status.map(TwoFactorService.Status::browsers).orElse(0), twoFactor.available(), required(person), setup,
                codes, false);
    }

    private boolean required(RunwayUserDetails person) {
        return person.realm() == Realm.APPLICATION ? settings.platform().required()
                : sites.current().map(Site::id).map(settings::requiredOn).orElse(false);
    }

    /** Shows the QR code from the next page on. */
    void start(RunwayUserDetails person, HttpServletRequest request, RedirectAttributes redirect) {
        if (!available(redirect)) {
            return;
        }
        begin(person, request, false);
    }

    /**
     * Shows a new QR code to somebody who has a second factor already, for another phone: the old one goes on working until
     * the new app's first code. The only way to change phones where the console requires a second factor.
     */
    void move(RunwayUserDetails person, String code, HttpServletRequest request, RedirectAttributes redirect) {
        if (available(redirect) && confirmed(person, code, request, redirect)) {
            begin(person, request, true);
        }
    }

    /**
     * Asked before anything is used up or replaced: without the platform's key a new secret, or new codes on their way to
     * the screen, cannot be encrypted, and somebody who lives on recovery codes until the key is back must not lose them.
     */
    private boolean available(RedirectAttributes redirect) {
        if (!twoFactor.available()) {
            say(redirect, "error", "op.twoFactor.noKey");
        }
        return twoFactor.available();
    }

    private void begin(RunwayUserDetails person, HttpServletRequest request, boolean replacing) {
        request.getSession(true).setAttribute(key(person), new PendingSetup(twoFactor.newSealedSecret(),
                System.currentTimeMillis(), replacing));
    }

    void cancel(RunwayUserDetails person, HttpServletRequest request) {
        request.getSession(true).removeAttribute(key(person));
    }

    /** Turns it on, once the password was checked. Every other session of the account ends on its next request. */
    void turnOn(RunwayUserDetails person, String code, HttpServletRequest request, RedirectAttributes redirect) {
        PendingSetup pending = pending(person, request).orElse(null);
        if (pending == null) {
            say(redirect, "error", "op.twoFactor.setupOver");
            return;
        }
        AccountRef account = confirmation.account(person);
        Optional<List<String>> codes;
        try {
            String secret = twoFactor.unseal(pending.sealedSecret());
            codes = pending.replacing() ? twoFactor.replace(account, secret, code) : twoFactor.enable(account, secret, code);
        } catch (IllegalStateException already) {
            cancel(person, request);
            say(redirect, "error", "op.twoFactor.setupOver");
            return;
        }
        if (codes.isEmpty()) {
            say(redirect, "error", "op.code.wrong");
            return;
        }
        cancel(person, request);
        NewRecoveryCodes.keep(request, twoFactor, confirmation.account(person), codes.get());
        AccountStateFilter.rebindSecondFactor(request, person, twoFactor.enrolmentId(account));
        RecentConfirmation.record(request, twoFactor.enrolmentId(account)); // the password and a code, just now
        confirmation.journal(person, "account.two-factor-on", pending.replacing() ? "another phone" : "");
        tell(person, SignInNotices.Kind.TURNED_ON);
        say(redirect, "flash", "op.twoFactor.turnedOn");
    }

    void turnOff(RunwayUserDetails person, String code, HttpServletRequest request, RedirectAttributes redirect) {
        if (required(person)) {
            say(redirect, "error", "op.twoFactor.isRequired");
            return;
        }
        if (!confirmed(person, code, request, redirect)) {
            return;
        }
        twoFactor.remove(confirmation.account(person));
        AccountStateFilter.rebindSecondFactor(request, person, "");
        confirmation.journal(person, "account.two-factor-off", "");
        tell(person, SignInNotices.Kind.TURNED_OFF);
        say(redirect, "flash", "op.twoFactor.turnedOff");
    }

    void newCodes(RunwayUserDetails person, String code, HttpServletRequest request, RedirectAttributes redirect) {
        if (!available(redirect) || !confirmed(person, code, request, redirect)) {
            return;
        }
        twoFactor.newRecoveryCodes(confirmation.account(person))
                .ifPresent(codes -> NewRecoveryCodes.keep(request, twoFactor, confirmation.account(person), codes));
        confirmation.journal(person, "account.recovery-codes-renewed", "");
        say(redirect, "flash", "op.twoFactor.newCodes");
    }

    /** Needs no password: it only makes Runway ask more often. */
    void forgetBrowsers(RunwayUserDetails person, RedirectAttributes redirect) {
        twoFactor.forgetBrowsers(confirmation.account(person));
        confirmation.journal(person, "account.browsers-forgotten", "");
        say(redirect, "flash", "op.twoFactor.forgotten");
    }

    private boolean confirmed(RunwayUserDetails person, String code, HttpServletRequest request,
                              RedirectAttributes redirect) {
        Optional<String> refusal = confirmation.refusal(person, code, request);
        refusal.ifPresent(key -> say(redirect, "error", key));
        return refusal.isEmpty();
    }

    private void tell(RunwayUserDetails person, SignInNotices.Kind kind) {
        notices.tell(person.user(), kind, confirmation.noticeName(person), LocaleContextHolder.getLocale());
    }

    private void say(RedirectAttributes redirect, String kind, String key) {
        redirect.addFlashAttribute(kind, messages.getMessage(key, null, key, LocaleContextHolder.getLocale()));
    }

    private Optional<PendingSetup> pending(RunwayUserDetails person, HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(key(person)) instanceof PendingSetup pending)) {
            return Optional.empty();
        }
        if (System.currentTimeMillis() - pending.startedAt() > SETUP_LIFETIME.toMillis()) {
            session.removeAttribute(key(person));
            return Optional.empty();
        }
        return Optional.of(pending);
    }

    private String key(RunwayUserDetails person) {
        return SETUP_KEY + confirmation.account(person).key();
    }
}
