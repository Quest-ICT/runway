package mx.quest.runway.security;

import jakarta.servlet.http.HttpServletRequest;
import java.io.UncheckedIOException;
import java.util.Optional;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.TwoFactorService;
import mx.quest.runway.web.ClientIp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;

/**
 * Asks a signed-in person for a code before something serious: a new API token, a change of their own second factor, or
 * whatever a plugin guards. It applies the limits of the sign-in: a wrong code counts for the account and for the
 * address, and is journaled.
 */
@Component
public class SecondFactorConfirmation {

    /** The answer. */
    public enum Answer {
        OK, WRONG,
        /** Too many wrong codes for the account: only a recovery code is accepted for now. */
        REFUSED,
        /** Too many failures from this address: nothing is accepted for now. */
        LOCKED,
        /** The stored secret cannot be read on this server: only a recovery code is accepted. */
        UNREADABLE,
        NOT_ACTIVE
    }

    private static final Logger log = LoggerFactory.getLogger(SecondFactorConfirmation.class);

    private final TwoFactorService twoFactor;
    private final LoginAttemptGate gate;
    private final SignInNotices notices;
    private final SiteResolver sites;
    private final AppActivityLog activity;
    private final SiteLogService siteLog;

    public SecondFactorConfirmation(TwoFactorService twoFactor, LoginAttemptGate gate, SignInNotices notices,
                                    SiteResolver sites, AppActivityLog activity, SiteLogService siteLog) {
        this.twoFactor = twoFactor;
        this.gate = gate;
        this.notices = notices;
        this.sites = sites;
        this.activity = activity;
        this.siteLog = siteLog;
    }

    /** Where {@code person}'s second factor is kept. Theirs is the site bound to the request, for a site's own user. */
    public AccountRef account(RunwayUserDetails person) {
        if (person.realm() == Realm.APPLICATION || person.master()) {
            return AccountRef.platform(person.principalId());
        }
        return AccountRef.siteUser(sites.current().map(Site::id)
                .orElseThrow(() -> new IllegalStateException("no site is bound to this request")), person.principalId());
    }

    /** Whether {@code person} has a second factor. Throws when that cannot be read. */
    public boolean active(RunwayUserDetails person) {
        return twoFactor.status(account(person)).isPresent();
    }

    /** Checks a code {@code person} typed. {@link Answer#NOT_ACTIVE} when they have no second factor to confirm with. */
    public Answer confirm(RunwayUserDetails person, String code, HttpServletRequest request) {
        AccountRef account = account(person);
        if (twoFactor.status(account).isEmpty()) {
            return Answer.NOT_ACTIVE;
        }
        String ip = ClientIp.of(request);
        if (gate.isLocked(ip)) {
            return Answer.LOCKED;
        }
        TwoFactorService.Outcome outcome = twoFactor.verify(account, code);
        return switch (outcome.result()) {
            case ACCEPTED -> {
                RecentConfirmation.record(request, person.secondFactorId());
                yield Answer.OK;
            }
            case RECOVERY_USED -> {
                RecentConfirmation.record(request, person.secondFactorId());
                journal(person, "account.recovery-code-used", "left=" + outcome.recoveryLeft());
                yield Answer.OK;
            }
            case NOT_ENROLLED -> Answer.NOT_ACTIVE;
            case REFUSED -> Answer.REFUSED;
            case UNREADABLE -> Answer.UNREADABLE;
            case WRONG -> {
                if (outcome.counted()) {
                    gate.recordFailure(ip);
                    journal(person, "account.code-check-failed", "ip=" + ip);
                }
                if (outcome.refusalBegan()) {
                    journal(person, "login.codes-refused", "ip=" + ip);
                    notices.tell(person.user(), SignInNotices.Kind.GUESSING, noticeName(person),
                            LocaleContextHolder.getLocale());
                }
                yield Answer.WRONG;
            }
        };
    }

    /**
     * What to tell someone who must confirm and did not, or empty when they may go on: the code was right, or they have
     * no second factor.
     *
     * @return the message key
     */
    public Optional<String> refusal(RunwayUserDetails person, String code, HttpServletRequest request) {
        Answer answer;
        try {
            answer = confirm(person, code, request);
        } catch (UncheckedIOException unreadable) { // a damaged file, or a cluster that does not answer
            log.error("the code of '{}' could not be checked", person.getUsername(), unreadable);
            return Optional.of("op.twoFactor.unreadable");
        }
        return switch (answer) {
            case OK, NOT_ACTIVE -> Optional.empty();
            case WRONG -> Optional.of("op.code.wrong");
            case REFUSED -> Optional.of("op.code.refused");
            case LOCKED -> Optional.of("op.login.locked");
            case UNREADABLE -> Optional.of("op.code.unreadable");
        };
    }

    /**
     * How the console is called in a notice. For the platform never with the request's host name: whoever sends the request
     * chooses that, and the owner would get it in a genuine mail.
     */
    public String noticeName(RunwayUserDetails person) {
        return person.realm() == Realm.APPLICATION ? "Runway" : sites.current().map(Site::name).orElse("Runway");
    }

    /** How the console is called in the authenticator app of the person who asks. */
    public String consoleName(RunwayUserDetails person, HttpServletRequest request) {
        return person.realm() == Realm.APPLICATION ? "Runway " + request.getServerName()
                : sites.current().map(Site::name).orElse("Runway");
    }

    /** Writes to the journal of the console the person is on. */
    public void journal(RunwayUserDetails person, String action, String detail) {
        if (person.realm() == Realm.APPLICATION) {
            activity.record(person.getUsername(), action, detail);
        } else {
            sites.current().ifPresent(site -> siteLog.audit(site.id(), person.getUsername(), action, detail));
        }
    }
}
