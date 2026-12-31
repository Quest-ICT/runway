package mx.quest.runway.ops.users;

import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.security.SignInNotices;
import mx.quest.runway.security.User;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.TwoFactorService;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;

/**
 * What an administrator sees and may do about somebody else's second factor: whether there is one, and removing it for a
 * person who lost their phone and their recovery codes. The three kinds of account share it; each operation checks its own
 * permissions and reach first.
 */
@Component
public class SecondFactors {

    private static final Logger log = LoggerFactory.getLogger(SecondFactors.class);

    private final TwoFactorService twoFactor;
    private final SignInNotices notices;
    private final SiteStore sites;

    public SecondFactors(TwoFactorService twoFactor, SignInNotices notices, SiteStore sites) {
        this.sites = sites;
        this.twoFactor = twoFactor;
        this.notices = notices;
    }

    /** Whether the account has a second factor; {@code null} when that cannot be read. */
    public Boolean active(AccountRef account) {
        try {
            return enrolled(account);
        } catch (RuntimeException unreadable) {
            log.warn("whether an account has a second factor cannot be read: {}", unreadable.toString());
            return null;
        }
    }

    private boolean enrolled(AccountRef account) {
        return !twoFactor.enrolmentId(account).isEmpty();
    }

    /** Whether it can be read who has a second factor on {@code siteId}, or among platform accounts for {@code null}. */
    public boolean readable(String siteId) {
        try {
            enrolled(new AccountRef(siteId, "nobody"));
            return true;
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** The ids of those among {@code users} who have a second factor, for a list; none when that cannot be read. */
    public Set<String> activeAmong(String siteId, List<User> users) {
        if (!readable(siteId)) {
            log.warn("who has a second factor cannot be read, so the list of accounts does not say it");
            return Set.of();
        }
        return users.stream().map(User::principalId).filter(id -> Boolean.TRUE.equals(active(new AccountRef(siteId, id))))
                .collect(Collectors.toSet());
    }

    /**
     * Refuses a removal that is not somebody else's: one's own goes through the Account screen, which asks for the
     * password and a code. Without this rule a borrowed session, or a token, could turn it off here.
     */
    public void requireSomeoneElse(Caller caller, User target) {
        if (caller.actingPerson().principalId().equals(target.principalId())) {
            throw new OperationException(Kind.FORBIDDEN, "user.own-two-factor", "Your own two-factor sign-in is turned off "
                    + "on your Account screen, with your password and a code.").withConsoleMessage(
                    "op.users.error.ownTwoFactor");
        }
    }

    /** Refuses when there is nothing to remove, or that cannot be told. */
    public void requireActive(AccountRef account) {
        Boolean active = active(account);
        if (active == null) {
            throw unreadable();
        }
        if (!active) {
            throw new OperationException(Kind.CONFLICT, "user.no-two-factor", "This account has no two-factor sign-in.",
                    null, Map.of()).withConsoleMessage("op.users.error.noTwoFactor");
        }
    }

    /** Removes it and tells the owner. Their open sessions end on their next request. */
    public void remove(AccountRef account, User owner) {
        String console = account.siteId() == null ? "Runway"
                : sites.find(account.siteId()).map(Site::name).orElse(account.siteId());
        try {
            twoFactor.remove(account);
        } catch (UncheckedIOException failed) {
            log.error("a second factor could not be removed", failed);
            throw unreadable();
        }
        notices.tell(owner, SignInNotices.Kind.TURNED_OFF, console, LocaleContextHolder.getLocale());
    }

    private static OperationException unreadable() {
        return new OperationException(Kind.UNAVAILABLE, "user.two-factor-unreadable", "The stored two-factor data could "
                + "not be read or written, so nothing was changed. The server's log says why.")
                .withConsoleMessage("op.users.error.twoFactorUnreadable");
    }

    /** Drops what is left of a deleted account. Never fails the deletion. */
    public void forget(AccountRef account) {
        try {
            twoFactor.remove(account);
        } catch (RuntimeException failed) {
            log.warn("the second factor of a deleted account could not be dropped; its id is never used again: {}",
                    failed.toString());
        }
    }
}
