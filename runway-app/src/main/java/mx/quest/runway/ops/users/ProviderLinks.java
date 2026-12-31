package mx.quest.runway.ops.users;

import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.twofactor.AccountRef;

/**
 * What the administration of accounts does with their links to sign-in providers: say who has one, and remove them. Nobody
 * makes one for somebody else, which would be a way to sign in as them.
 */
@Component
public class ProviderLinks {

    private static final Logger log = LoggerFactory.getLogger(ProviderLinks.class);

    private final SsoLinkStore links;

    public ProviderLinks(SsoLinkStore links) {
        this.links = links;
    }

    /** Whether the account is linked to a provider; {@code null} when that cannot be read. */
    public Boolean linked(AccountRef account, Realm realm) {
        try {
            return !links.of(account, realm).isEmpty();
        } catch (RuntimeException unreadable) {
            log.warn("whether an account is linked to a sign-in provider cannot be read: {}", unreadable.toString());
            return null;
        }
    }

    /** Whether it can be read who is linked on {@code siteId}, or among platform accounts for {@code null}. */
    public boolean readable(String siteId) {
        try {
            links.list(siteId);
            return true;
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** The ids of those among {@code users} who are linked, for a list; none when that cannot be read. */
    public Set<String> linkedAmong(String siteId, List<User> users) {
        List<SsoLinkStore.Link> all;
        try {
            all = links.list(siteId);
        } catch (RuntimeException unreadable) {
            log.warn("who is linked to a sign-in provider cannot be read, so the list of accounts does not say it: {}",
                    unreadable.toString());
            return Set.of();
        }
        return users.stream().filter(user -> all.stream().anyMatch(link -> link.realm() == user.realm()
                && link.principalId().equals(user.principalId()))).map(User::principalId).collect(Collectors.toSet());
    }

    /**
     * Refuses a removal that is not somebody else's: one's own goes through the Account screen, which knows whether a way
     * in is left ({@link SecondFactors#requireSomeoneElse}).
     */
    public void requireSomeoneElse(Caller caller, User target) {
        if (caller.actingPerson().principalId().equals(target.principalId())) {
            throw new OperationException(Kind.FORBIDDEN, "user.own-provider-links", "Your own account is unlinked from a "
                    + "sign-in provider on your Account screen.").withConsoleMessage("op.users.error.ownProviderLinks");
        }
    }

    /** Refuses when there is nothing to remove, or that cannot be told. */
    public void requireLinked(AccountRef account, Realm realm) {
        Boolean linked = linked(account, realm);
        if (linked == null) {
            throw unreadable();
        }
        if (!linked) {
            throw new OperationException(Kind.CONFLICT, "user.no-provider-link", "This account is not linked to a sign-in "
                    + "provider.", null, Map.of()).withConsoleMessage("op.users.error.noProviderLink");
        }
    }

    /** Removes every link of the account; the sessions made through them end on their next request. */
    public void remove(AccountRef account, Realm realm) {
        try {
            links.forget(account, realm);
        } catch (UncheckedIOException failed) {
            log.error("the provider links of an account could not be removed", failed);
            throw unreadable();
        }
    }

    private static OperationException unreadable() {
        return new OperationException(Kind.UNAVAILABLE, "user.provider-links-unreadable", "The stored links to sign-in "
                + "providers could not be read or written, so nothing was changed. The server's log says why.")
                .withConsoleMessage("op.users.error.providerLinksUnreadable");
    }

    /** Drops what is left of a deleted account. Never fails the deletion. */
    public void forget(AccountRef account, Realm realm) {
        try {
            links.forget(account, realm);
        } catch (RuntimeException failed) {
            log.warn("the provider links of a deleted account could not be dropped; its id is never used again: {}",
                    failed.toString());
        }
    }
}
