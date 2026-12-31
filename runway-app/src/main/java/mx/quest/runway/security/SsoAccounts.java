package mx.quest.runway.security;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.ProvenIdentity;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoLinkStore.Link;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.ClusterGuard;

/**
 * Which account a person proven by a provider has on a console: the one linked to them, or a new one when the console's rule
 * says so. An account that merely has the same name or e-mail address is never theirs.
 */
@Component
public class SsoAccounts {

    /** The roles a rule may give, by console; a superadmin's is not among them. */
    public static final Map<Realm, Set<String>> ROLES = Map.of(
            Realm.APPLICATION, Set.of(Roles.SYSTEM_ADMIN, Roles.SYSTEM_OPERATOR),
            Realm.TENANT, Set.of(Roles.ADMIN, Roles.OPERATOR));

    private static final Logger log = LoggerFactory.getLogger(SsoAccounts.class);
    private static final int MAX_NAME = 128;

    /**
     * An account and its link, or why there is none; neither when the rule admits the person and an account may be made.
     *
     * @param user with a problem, the account it is about, if there is one
     */
    record Result(User user, Link link, SsoSignIn.Problem problem) {
        static Result none(SsoSignIn.Problem problem) {
            return new Result(null, null, problem);
        }

        Result but(SsoSignIn.Problem refused) {
            return new Result(user, link, refused);
        }

        boolean mayBeMade() {
            return user == null && problem == null;
        }
    }

    private final SsoLinkStore links;
    private final AppUserStore appUsers;
    private final SiteUserStore siteUsers;
    private final TenantMasterStore masters;
    private final AppActivityLog activity;
    private final SiteLogService siteLog;
    private final ClusterGuard cluster;
    private final SiteStore sites;

    public SsoAccounts(SsoLinkStore links, AppUserStore appUsers, SiteUserStore siteUsers, TenantMasterStore masters,
                       AppActivityLog activity, SiteLogService siteLog, SiteStore sites,
                       org.springframework.beans.factory.ObjectProvider<ClusterGuard> cluster) {
        this.links = links;
        this.sites = sites;
        this.appUsers = appUsers;
        this.siteUsers = siteUsers;
        this.masters = masters;
        this.activity = activity;
        this.siteLog = siteLog;
        this.cluster = cluster.getIfAvailable(ClusterGuard::singleNode);
    }

    Result accountOf(String console, SsoSettings.Provider provider, ProvenIdentity person) {
        SsoSettings.Creation rule = provider.use(console).map(SsoSettings.Use::create).orElse(null);
        Result found = linked(console, person.issuer(), person.subject());
        if (found == null) {
            if (rule == null) {
                return Result.none(SsoSignIn.Problem.UNKNOWN);
            }
            if (!rule.admits(person)) {
                return Result.none(SsoSignIn.Problem.NOT_ADMITTED);
            }
            String name = person.accountName();
            if (!acceptable(name) || User.reservedUsername(name)) {
                log.warn("provider '{}' gives no name an account could have, or a reserved one ({})", provider.id(), person);
                return Result.none(SsoSignIn.Problem.MISCONFIGURED);
            }
            return nameTaken(console, name) ? Result.none(SsoSignIn.Problem.NAME_TAKEN) : new Result(null, null, null);
        }
        if (!found.user().enabled()) {
            return found.but(SsoSignIn.Problem.SUSPENDED);
        }
        if (found.link().created() && (rule == null || !rule.admits(person))) {
            return found.but(SsoSignIn.Problem.NOT_ADMITTED);
        }
        return found;
    }

    private boolean nameTaken(String console, String name) {
        return console.equals(SsoSettings.PLATFORM) ? appUsers.findByUsername(name).isPresent()
                : siteUsers.findByUsername(console, name).isPresent()
                || masters.assignedTo(console).stream().anyMatch(master -> master.username().equalsIgnoreCase(name));
    }

    /** Links {@code self}, who is signed in on {@code console}; answers why not, or {@code null} when it is done. */
    SsoSignIn.Problem link(String console, User self, ProvenIdentity person) {
        Result other = linked(console, person.issuer(), person.subject());
        if (other != null && !other.user().principalId().equals(self.principalId())) {
            return SsoSignIn.Problem.LINKED_ELSEWHERE;
        }
        return links.add(new AccountRef(fileOf(console, self), self.principalId()), self.realm(), person, false,
                System.currentTimeMillis()).isPresent() ? null : SsoSignIn.Problem.ALREADY_LINKED;
    }

    /** The link {@code id} of {@code user}'s own. */
    Optional<Link> link(String console, User user, String id) {
        return links.find(fileOf(console, user), id).filter(link -> link.realm() == user.realm()
                && link.principalId().equals(user.principalId()));
    }

    /** The account linked to {@code person} on {@code console}; a superadmin's comes first, as with two equal names. */
    private Result linked(String console, String issuer, String subject) {
        if (console.equals(SsoSettings.PLATFORM)) {
            return first(links.of(null, Realm.APPLICATION, issuer, subject), appUsers::findByPrincipalId);
        }
        Result superadmin = first(links.of(null, Realm.TENANT, issuer, subject), id -> masters.findByPrincipalId(id)
                .filter(master -> master.assignedTo(console)));
        return superadmin != null ? superadmin
                : first(links.of(console, Realm.TENANT, issuer, subject), id -> siteUsers.findByPrincipalId(console, id));
    }

    /** Skips the links of accounts that are gone: a person whose account was deleted may get a new one. */
    private static Result first(List<Link> candidates, java.util.function.Function<String, Optional<User>> account) {
        for (Link link : candidates) {
            Optional<User> user = account.apply(link.principalId()).filter(found -> found.realm() == link.realm());
            if (user.isPresent()) {
                return new Result(user.get(), link, null);
            }
        }
        return null;
    }

    /**
     * Makes the account {@code asked} agreed to. One at a time, on every node: two first sign-ins at once must not make two.
     * The link is written first: without its account it leads nowhere, while an account without its link would hold the name.
     */
    synchronized Result create(String console, SsoSettings.Provider provider, SsoNewAccount asked) {
        Realm realm = console.equals(SsoSettings.PLATFORM) ? Realm.APPLICATION : Realm.TENANT;
        String role = provider.use(console).map(SsoSettings.Use::create).map(SsoSettings.Creation::role).orElse("");
        if (!ROLES.get(realm).contains(role)) {
            log.error("provider '{}' would give new accounts on {} the role '{}', which a rule may not give", provider.id(),
                    console, role);
            return Result.none(SsoSignIn.Problem.MISCONFIGURED);
        }
        String name = asked.username();
        if (!acceptable(name) || User.reservedUsername(name)) {
            log.warn("provider '{}' gives no name an account could have, or a reserved one", provider.id());
            return Result.none(SsoSignIn.Problem.MISCONFIGURED);
        }
        try (ClusterGuard.Held held = cluster.hold("sso-create|" + console)) {
            Result already = linked(console, asked.issuer(), asked.subject());
            if (already != null) {
                return already.user().enabled() ? already : already.but(SsoSignIn.Problem.SUSPENDED);
            }
            if (realm == Realm.TENANT && sites.find(console).isEmpty()) {
                return Result.none(SsoSignIn.Problem.EXPIRED); // deleted meanwhile: its folder must not come back
            }
            User user = new User(UUID.randomUUID().toString(), name, "", acceptable(asked.name()) ? asked.name() : name, "",
                    true, false, realm, Set.of(role), List.of());
            AccountRef account = new AccountRef(fileOf(console, user), user.principalId());
            Link link = links.add(account, realm, asked.issuer(), asked.subject(), asked.shownAs(), true,
                    System.currentTimeMillis()).orElseThrow();
            try {
                if (realm == Realm.APPLICATION) {
                    appUsers.save(user);
                } else {
                    siteUsers.save(console, user);
                }
            } catch (UsernameTakenException taken) {
                links.forget(account, realm);
                return Result.none(SsoSignIn.Problem.NAME_TAKEN);
            }
            String detail = "user=" + name + " id=" + user.principalId() + " role=" + role + " provider=" + provider.id();
            if (realm == Realm.APPLICATION) {
                activity.record(name, "appuser.created", detail);
            } else {
                siteLog.audit(console, name, "user.created", detail);
            }
            return new Result(user, link, null);
        }
    }

    /** Nothing invisible: a name is read in lists and in the audit log. */
    private static boolean acceptable(String name) {
        return !name.isBlank() && name.length() <= MAX_NAME && name.codePoints().noneMatch(c -> switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE, Character.UNASSIGNED,
                 Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
            default -> false;
        });
    }

    /** Whose file the links of {@code user} are in: the platform's for its own accounts and the site superadmins. */
    private static String fileOf(String console, User user) {
        return user.realm() == Realm.APPLICATION || user.master() ? null : console;
    }
}
