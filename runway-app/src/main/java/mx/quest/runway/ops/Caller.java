package mx.quest.runway.ops;

import java.util.Objects;
import mx.quest.runway.authz.TokenPrincipal;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.spi.model.Realm;

/**
 * Who is performing an operation: a signed-in person in the console, or an API token.
 * Operations take the actor from here, never from {@code SecurityContextHolder}, so an operation behaves the same on
 * the request thread and in a job.
 *
 * <p>Permission questions about a caller go through {@link OperationGuard}, which answers a person exactly as the
 * console always has (master and wildcard pass every key) and a token through its own keys, bounded by its issuer
 * as the issuer is at the moment of the call.
 */
public sealed interface Caller permits Caller.Person, Caller.Token {

    /** The realm the caller acts in. A caller never crosses realms. */
    Realm realm();

    /** The site the caller acts for in the site realm; {@code null} in the platform realm. */
    String siteId();

    /** The actor written to audit lines: a person's username, or {@code api:<token-id>} for a token. */
    String auditActor();

    /**
     * What an audit line adds about the caller, ready to be appended to the line's detail: empty for a person;
     * {@code via=api token=<name> issuer=<principalId> ip=<address>} for a token.
     */
    String auditDetail();

    /**
     * The tenancy a permission question is asked in when the operation names no other: the caller's site in the site
     * realm, {@code null} in the platform realm.
     */
    default String tenancy() {
        return realm() == Realm.TENANT ? siteId() : null;
    }

    /** {@code detail} with this caller's {@link #auditDetail()} appended, separated by a space when both are set. */
    default String withAuditDetail(String detail) {
        String extra = auditDetail();
        if (extra.isEmpty()) {
            return detail == null ? "" : detail;
        }
        return detail == null || detail.isEmpty() ? extra : detail + " " + extra;
    }

    /**
     * The person on whose behalf the caller acts: the signed-in person, or a token's issuer as stored now. For the
     * rules that are about a person (one cannot suspend oneself), never for permission checks.
     */
    mx.quest.runway.security.RunwayUserDetails actingPerson();

    /** A person signed in to the console of {@code user}'s realm, acting for {@code siteId} in the site realm. */
    static Person person(RunwayUserDetails user, String siteId) {
        return new Person(user, siteId);
    }

    /** An API token calling from {@code address}. */
    static Token token(TokenPrincipal token, String address) {
        return new Token(token, address);
    }

    /**
     * A signed-in person.
     *
     * @param user   the person as loaded for this request
     * @param siteId the site the person acts for in the site realm (from the request's host); {@code null} for the
     *               platform realm
     */
    record Person(RunwayUserDetails user, String siteId) implements Caller {

        public Person {
            Objects.requireNonNull(user, "user");
            if (user.realm() == Realm.APPLICATION) {
                siteId = null;
            }
        }

        @Override
        public Realm realm() {
            return user.realm();
        }

        @Override
        public String auditActor() {
            return user.getUsername();
        }

        @Override
        public RunwayUserDetails actingPerson() {
            return user;
        }

        @Override
        public String auditDetail() {
            return "";
        }
    }

    /**
     * An API token.
     *
     * @param principal the token, with its issuer as stored now
     * @param address   the client address the call came from, as resolved by the trusted-proxy rules
     */
    record Token(TokenPrincipal principal, String address) implements Caller {

        public Token {
            Objects.requireNonNull(principal, "principal");
            address = address == null ? "" : address;
        }

        @Override
        public Realm realm() {
            return principal.realm();
        }

        @Override
        public String siteId() {
            return principal.siteId();
        }

        @Override
        public String auditActor() {
            return principal.auditActor();
        }

        @Override
        public RunwayUserDetails actingPerson() {
            return principal.issuer();
        }

        @Override
        public String auditDetail() {
            return "via=api token=" + principal.name() + " issuer=" + principal.issuer().principalId()
                    + " ip=" + (address.isEmpty() ? "-" : address);
        }
    }
}
