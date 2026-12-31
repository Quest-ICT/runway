package mx.quest.runway.ops.signin;

import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

import io.swagger.v3.oas.annotations.media.Schema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import mx.quest.runway.authz.AuthorizationAdminService;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.net.OutboundHttp;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.users.PlatformUserAuthorityRules;
import mx.quest.runway.security.SsoAccounts;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.OidcClient;
import mx.quest.runway.sso.OidcException;
import mx.quest.runway.sso.SsoSecrets;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettings.Creation;
import mx.quest.runway.sso.SsoSettings.Provider;
import mx.quest.runway.sso.SsoSettings.Use;
import mx.quest.runway.sso.SsoSettingsStore;

/**
 * The sign-in providers, and what each console does with them. Only the platform decides both.
 *
 * <p><b>Who may.</b> Reading needs {@code READ_SETTINGS} or {@code CONFIGURE_PLATFORM}; every change needs
 * {@code CONFIGURE_PLATFORM}, and for a token {@code SET_CREDENTIALS} as well, since a provider is a way in.
 *
 * <p><b>A rule that makes accounts</b> is as good as making them, so whoever writes one, or changes the provider behind it,
 * must be able to make such an account by hand: {@code MANAGE_APP_USERS} and the role for the platform console,
 * {@code MANAGE_TENANT_MASTERS} for a site's. Without this, {@code CONFIGURE_PLATFORM} alone would make administrators.
 */
@Service
public class SsoOperations {

    private static final Logger log = LoggerFactory.getLogger(SsoOperations.class);
    private static final String ID = "[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?";
    private static final int MAX_PROVIDERS = 20;
    private static final int MAX_NAME = 80;
    private static final int MAX_TEXT = 500;

    private final OperationGuard guard;
    private final PlatformUserAuthorityRules rules;
    private final AuthorizationAdminService admin;
    private final SsoSettingsStore settings;
    private final SsoSecrets secrets;
    private final OidcClient client;
    private final SiteStore sites;
    private final AppActivityLog activity;

    public SsoOperations(OperationGuard guard, PlatformUserAuthorityRules rules, AuthorizationAdminService admin,
                         SsoSettingsStore settings, SsoSecrets secrets, OidcClient client, SiteStore sites,
                         AppActivityLog activity) {
        this.guard = guard;
        this.rules = rules;
        this.admin = admin;
        this.settings = settings;
        this.secrets = secrets;
        this.client = client;
        this.sites = sites;
        this.activity = activity;
    }

    @Schema(name = "SsoCreationView", description = "Who gets an account at the first sign-in.")
    public record CreationView(
            @Schema(description = "The claim of the provider's token that is looked at, such as `groups` or `roles`.")
            String claim,
            @Schema(description = "The value it must have, or hold when it is a list; compared exactly.") String value,
            @Schema(description = "The access tier of the new account.") String role) {
    }

    @Schema(name = "SsoUseView", description = "What one console does with a provider.")
    public record UseView(
            @Schema(description = "The site's id; `null` for the platform console.", nullable = true) String siteId,
            @Schema(description = "Whether people sign in to this console through the provider.") boolean signIn,
            @Schema(description = "Whether this console refuses passwords, all but the pinned superadmin's.")
            boolean required,
            @Schema(description = "Who gets an account at the first sign-in; `null` for nobody.", nullable = true)
            CreationView create,
            @Schema(description = "Whether the site's plugins may use the provider for accounts of their own.")
            boolean plugins) {
    }

    @Schema(name = "SsoProviderView", description = "A sign-in provider (OpenID Connect).")
    public record ProviderView(
            @Schema(description = "The provider's id here.") String id,
            @Schema(description = "What its button says after \"Continue with\".") String name,
            @Schema(description = "The issuer, exactly as the provider's tokens spell it.") String issuer,
            @Schema(description = "The client id the provider gave Runway.") String clientId,
            @Schema(description = "Whether a client secret is stored that this server can read. It is never shown.")
            boolean clientSecretSet,
            @Schema(description = "Whether anybody can sign in through it.") boolean enabled,
            @Schema(description = "Whether the provider asks for a second factor itself, which is then enough on a "
                    + "console that requires one.") boolean checksSecondFactor,
            @Schema(description = "The consoles that use it. Without `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`, only the "
                    + "platform console's: `siteCount` always tells how many sites use it.") List<UseView> uses,
            @Schema(description = "How many sites use it, for sign-in or for their plugins.") int siteCount) {
    }

    /** What {@link #check} found wrong, by who can do something about it. */
    public enum Fault {
        /** The provider did not answer; the check may be repeated. */
        UNAVAILABLE,
        /** The provider refused the request. */
        REFUSED,
        /** The provider answered something Runway cannot use, such as another issuer or no usable key. */
        INVALID,
        /** This server has no client secret of the provider that it can read. */
        NO_SECRET
    }

    /** @param detail the technical reason, in English */
    public record Finding(Fault fault, String detail) {
    }

    /** @throws OperationException {@code sso.not-stored} while the stored settings cannot be read ({@link #readable}) */
    public List<ProviderView> list(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM);
        return stored().providers().stream().map(provider -> view(caller, provider)).toList();
    }

    public ProviderView get(Caller caller, String id) {
        return list(caller).stream().filter(provider -> provider.id().equals(id)).findFirst()
                .orElseThrow(SsoOperations::notFound);
    }

    /** Whether the stored settings can be read, and secrets can be stored. */
    public boolean readable() {
        return settings.readable();
    }

    public boolean available() {
        return secrets.available();
    }

    /**
     * Adds a provider, and refuses an id that is taken: the one that has it would become another provider and keep its
     * consoles and their rules.
     */
    public ProviderView add(Caller caller, String id, String name, String issuer, String clientId, String clientSecret,
                            boolean checksSecondFactor, Mode mode) {
        return save(caller, id, Patch.of(name), Patch.of(issuer), Patch.of(clientId), Patch.of(clientSecret),
                Patch.of(true), Patch.of(checksSecondFactor), true, mode);
    }

    /**
     * Adds a provider or changes one. A new issuer needs its secret typed again: the stored one would otherwise be sent to
     * an address of the editor's choice. The server's secret key is needed only to store a secret, so a provider that
     * stopped working with a lost key can still be switched off.
     */
    public ProviderView save(Caller caller, String id, Patch<String> name, Patch<String> issuer, Patch<String> clientId,
                             Patch<String> clientSecret, Patch<Boolean> enabled, Patch<Boolean> checksSecondFactor,
                             Mode mode) {
        return save(caller, id, name, issuer, clientId, clientSecret, enabled, checksSecondFactor, false, mode);
    }

    private ProviderView save(Caller caller, String id, Patch<String> name, Patch<String> issuer, Patch<String> clientId,
                              Patch<String> clientSecret, Patch<Boolean> enabled, Patch<Boolean> checksSecondFactor,
                              boolean adding, Mode mode) {
        requireWriter(caller);
        if (id == null || !id.matches(ID)) {
            throw invalid("id", "An id has lowercase letters, digits and dashes, up to 40.");
        }
        return change(caller, id, null, mode, "platform.sso-provider-saved", before -> {
            Provider old = before.provider(id).orElse(null);
            if (adding && old != null) {
                throw new OperationException(Kind.CONFLICT, "sso.id-taken", "There is a provider with the id '" + id
                        + "' already.", "id", Map.of()).withConsoleMessage("op.sso.error.idTaken", id);
            }
            if (old == null && before.providers().size() >= MAX_PROVIDERS) {
                throw new OperationException(Kind.CONFLICT, "sso.too-many", "There can be " + MAX_PROVIDERS
                        + " providers.", null, Map.of()).withConsoleMessage("op.sso.error.tooMany");
            }
            String newIssuer = issuer(issuer.or(old == null ? null : old.issuer()));
            String newClient = text(clientId.or(old == null ? null : old.clientId()), "clientId", MAX_TEXT);
            String secret;
            boolean typed = clientSecret.set() && clientSecret.value() != null && !clientSecret.value().isBlank();
            boolean needed = old == null || !old.issuer().equals(newIssuer) || !old.clientId().equals(newClient);
            if ((typed || needed) && !secrets.available()) {
                throw new OperationException(Kind.CONFLICT, "sso.no-key", "Single sign-on needs the server's secret key "
                        + "(runway.security.secret-key), which is not set.", null, Map.of())
                        .withConsoleMessage("op.sso.error.noKey");
            }
            if (typed) {
                secret = secrets.sealClientSecret(id, text(clientSecret.value(), "clientSecret", MAX_TEXT));
            } else if (needed) {
                throw invalid("clientSecret", "Type the client secret: it belongs to this issuer and client id.");
            } else {
                secret = old.clientSecret();
            }
            return new Provider(id, text(name.or(old == null ? id : old.name()), "name", MAX_NAME), newIssuer, newClient,
                    secret, enabled.or(old == null || old.enabled()),
                    checksSecondFactor.or(old != null && old.checksSecondFactor()), old == null ? List.of() : old.uses());
        });
    }

    /** Sets what the platform console ({@code siteId} null) or one site does with the provider. */
    public ProviderView use(Caller caller, String id, String siteId, boolean signIn, boolean required, CreationView create,
                            boolean plugins, Mode mode) {
        requireWriter(caller);
        if (siteId != null && sites.find(siteId).isEmpty()) {
            throw new OperationException(Kind.NOT_FOUND, "site.not-found", "There is no such site.", null, Map.of())
                    .withConsoleMessage("op.sso.error.noSite");
        }
        if (required && !signIn) {
            throw invalid("required", "A console can require the provider only where people sign in through it.");
        }
        if (create != null && !signIn) {
            throw invalid("create", "Accounts are made only where people sign in through the provider.");
        }
        if (plugins && siteId == null) {
            throw invalid("plugins", "Only a site's plugins can use a provider.");
        }
        String console = siteId == null ? SsoSettings.PLATFORM : siteId;
        Creation rule = create == null ? null : creation(create, siteId);
        return change(caller, id, console, mode, "platform.sso-use-changed", before -> {
            Provider old = before.provider(id).orElseThrow(SsoOperations::notFound);
            List<Use> uses = new ArrayList<>(old.uses());
            int at = uses.stream().map(Use::console).toList().indexOf(console);
            if (at >= 0) {
                uses.remove(at);
            }
            if (signIn || plugins) { // in its old place, so that the same values are the same settings
                uses.add(at >= 0 ? at : uses.size(), new Use(console, signIn, required, rule, plugins));
            }
            return new Provider(old.id(), old.name(), old.issuer(), old.clientId(), old.clientSecret(), old.enabled(),
                    old.checksSecondFactor(), uses);
        });
    }

    /** Removes a provider. Sessions made through it end on their next request; the links stay, for the same issuer later. */
    public ProviderView remove(Caller caller, String id, Mode mode) {
        requireWriter(caller);
        ProviderView gone = view(caller, stored().provider(id).orElseThrow(SsoOperations::notFound));
        if (mode.applies()) {
            store(now -> new SsoSettings(now.providers().stream().filter(p -> !p.id().equals(id)).toList()));
            activity.record(caller.auditActor(), "platform.sso-provider-removed", caller.withAuditDetail("provider=" + id));
        }
        return gone;
    }

    /** Asks the provider for its configuration now: empty when Runway can use it, otherwise what is wrong. */
    public Optional<Finding> check(Caller caller, String id) {
        requireWriter(caller);
        Provider provider = stored().provider(id).orElseThrow(SsoOperations::notFound);
        try {
            client.check(provider.issuer());
        } catch (OidcException problem) {
            log.info("the check of provider '{}' failed: {}", id, problem.getMessage());
            return Optional.of(new Finding(switch (problem.kind()) {
                case UNAVAILABLE, BUSY -> Fault.UNAVAILABLE;
                case REFUSED -> Fault.REFUSED;
                case INVALID -> Fault.INVALID;
            }, problem.getMessage()));
        }
        return secrets.clientSecret(provider).isPresent() ? Optional.empty() : Optional.of(new Finding(Fault.NO_SECRET,
                "the client secret is missing, or was stored with another secret key"));
    }

    // ---- shared -----------------------------------------------------------------------------------------------

    /** Asked before a call's body is read, so that who may not change it learns nothing from it. */
    public void requireWriter(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        if (caller instanceof Caller.Token) {
            guard.requireAny(caller, Permissions.SET_CREDENTIALS);
        }
    }

    @FunctionalInterface
    private interface Edit {
        Provider of(SsoSettings before);
    }

    /** @param edited the console whose use is being changed; {@code null} when it is the provider itself */
    private ProviderView change(Caller caller, String id, String edited, Mode mode, String action, Edit edit) {
        Provider[] result = new Provider[2];
        UnaryOperator<SsoSettings> change = before -> {
            Provider after = edit.of(before);
            result[0] = before.provider(id).orElse(null);
            result[1] = after;
            if (after.equals(result[0])) {
                return before;
            }
            requireMayCreate(caller, after, edited);
            List<Provider> all = new ArrayList<>(before.providers());
            int at = all.indexOf(result[0]);
            if (at < 0) {
                all.add(after);
            } else {
                all.set(at, after);
            }
            return new SsoSettings(all);
        };
        if (!mode.applies()) {
            change.apply(stored());
        } else {
            store(change);
            if (!result[1].equals(result[0])) {
                client.forget(result[1].issuer());
                activity.record(caller.auditActor(), action, caller.withAuditDetail(described(result[1])));
            }
        }
        return view(caller, result[1]);
    }

    /** Every rule that will be in force, not only the one being edited: another issuer behind an old rule makes accounts. */
    private void requireMayCreate(Caller caller, Provider provider, String edited) {
        for (Use use : provider.uses()) {
            if (use.create() == null) {
                continue;
            }
            boolean platform = use.console().equals(SsoSettings.PLATFORM);
            guard.requireAny(caller, platform ? Permissions.MANAGE_APP_USERS : Permissions.MANAGE_TENANT_MASTERS);
            if (platform && (!admin.mayGrantRole(caller.actingPerson(), use.create().role(), null)
                    || !rules.coversRole(caller, use.create().role()))) {
                throw new OperationException(Kind.FORBIDDEN, "user.tier-not-allowed", "The platform console's rule gives "
                        + "accounts the tier '" + use.create().role() + "', which you may not give.",
                        use.console().equals(edited) ? "create.role" : null, Map.of()).withConsoleMessage("op.sso.error.role");
            }
        }
    }

    private void store(UnaryOperator<SsoSettings> change) {
        try {
            settings.change(change);
        } catch (UncheckedIOException failed) {
            log.error("the settings of single sign-on could not be changed", failed);
            throw notStored();
        }
    }

    /** The settings as stored: a file that cannot be read is said, not shown as "no providers". */
    private SsoSettings stored() {
        if (!settings.readable()) {
            throw notStored();
        }
        return settings.current();
    }

    private static OperationException notStored() {
        return new OperationException(Kind.CONFLICT, "sso.not-stored", "The settings could not be read or saved; the "
                + "server's log says why.", null, Map.of()).withConsoleMessage("op.sso.error.notStored");
    }

    private static Creation creation(CreationView create, String siteId) {
        String role = ruleText(create.role(), "create.role", MAX_NAME);
        if (!SsoAccounts.ROLES.get(siteId == null ? Realm.APPLICATION : Realm.TENANT).contains(role)) {
            throw invalid("create.role", "create", "That is not a tier a new account can have.");
        }
        return new Creation(ruleText(create.claim(), "create.claim", MAX_TEXT),
                ruleText(create.value(), "create.value", MAX_TEXT), role);
    }

    /** A field of the rule; the console has one sentence for the three. */
    private static String ruleText(String value, String field, int longest) {
        return text(value, field, "create", longest);
    }

    private static String issuer(String issuer) {
        String text = text(issuer, "issuer", MAX_TEXT);
        try {
            URI uri = OutboundHttp.secure(text);
            if (uri.getRawQuery() != null) {
                throw new IllegalArgumentException("must have no query");
            }
            return text;
        } catch (IllegalArgumentException refused) {
            throw invalid("issuer", "The issuer " + refused.getMessage() + ".");
        }
    }

    private static String text(String value, String field, int longest) {
        return text(value, field, field, longest);
    }

    private static String text(String value, String field, String messageKey, int longest) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty() || text.length() > longest || text.chars().anyMatch(Character::isISOControl)) {
            throw invalid(field, messageKey, "'" + field + "' needs a text of up to " + longest + " characters.");
        }
        return text;
    }

    private static OperationException invalid(String field, String why) {
        return invalid(field, field, why);
    }

    private static OperationException invalid(String field, String messageKey, String why) {
        return new OperationException(Kind.INVALID, "sso.invalid", why, field, Map.of())
                .withConsoleMessage("op.sso.error.invalid." + messageKey);
    }

    private static OperationException notFound() {
        return new OperationException(Kind.NOT_FOUND, "sso.not-found", "There is no such provider.", null, Map.of())
                .withConsoleMessage("op.sso.error.notFound");
    }

    private static String described(Provider provider) {
        StringBuilder text = new StringBuilder("provider=" + provider.id() + " issuer=" + provider.issuer() + " client="
                + provider.clientId() + " enabled=" + provider.enabled() + " ownSecondFactor="
                + provider.checksSecondFactor());
        for (Use use : provider.uses()) {
            text.append(" [").append(use.console().equals(SsoSettings.PLATFORM) ? "platform" : "site " + use.console())
                    .append(use.signIn() ? " sign-in" : "").append(use.required() ? " required" : "")
                    .append(use.create() == null ? "" : " creates " + use.create().role() + " for " + use.create().claim()
                            + "=" + use.create().value()).append(use.plugins() ? " plugins" : "").append(']');
        }
        return text.toString();
    }

    /** Which sites use it goes only to who may list sites; the others get their number. */
    private ProviderView view(Caller caller, Provider p) {
        boolean named = guard.mayListSites(caller);
        List<Use> sitesUses = p.uses().stream().filter(use -> !use.console().equals(SsoSettings.PLATFORM)).toList();
        return new ProviderView(p.id(), p.name(), p.issuer(), p.clientId(), secrets.clientSecret(p).isPresent(),
                p.enabled(), p.checksSecondFactor(), p.uses().stream().filter(use -> named
                        || use.console().equals(SsoSettings.PLATFORM)).map(use -> new UseView(
                        use.console().equals(SsoSettings.PLATFORM) ? null : use.console(), use.signIn(), use.required(),
                        Optional.ofNullable(use.create()).map(c -> new CreationView(c.claim(), c.value(), c.role()))
                                .orElse(null), use.plugins())).toList(), sitesUses.size());
    }
}
