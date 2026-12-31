package mx.quest.runway.sso;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import mx.quest.runway.storage.PathSafety;

/**
 * The identity providers people may sign in through, and where each may be used ({@code external/sso.yml}). Only the
 * platform sets this: whoever controls a provider decides who it says is signing in.
 */
public record SsoSettings(List<Provider> providers) {

    public static final SsoSettings NONE = new SsoSettings(List.of());

    /** How the platform console is named in a {@link Use}; no site can have this id. */
    public static final String PLATFORM = "*platform";

    /**
     * An application registered at a provider.
     *
     * @param id                 this entry's id, in addresses and in what is sealed with it
     * @param name               what the sign-in button says
     * @param issuer             the provider's issuer, exactly as its tokens spell it
     * @param clientSecret       encrypted, see {@link SsoSecrets}
     * @param enabled            whether anyone can sign in through it
     * @param checksSecondFactor whether the provider asks for a second factor itself, which then satisfies a console that
     *                           requires one; an account that has Runway's own is asked for it all the same
     */
    public record Provider(String id, String name, String issuer, String clientId, String clientSecret, boolean enabled,
                           boolean checksSecondFactor, List<Use> uses) {

        public Provider {
            id = PathSafety.requireSafeId(id);
            name = name == null || name.isBlank() ? id : name.strip();
            issuer = issuer == null ? "" : issuer.strip();
            clientId = clientId == null ? "" : clientId.strip();
            clientSecret = clientSecret == null ? "" : clientSecret;
            uses = uses == null ? List.of() : List.copyOf(uses);
            if (uses.stream().map(Use::console).distinct().count() != uses.size()) {
                throw new IllegalArgumentException("provider " + id + " names a console twice");
            }
        }

        public Optional<Use> use(String console) {
            return uses.stream().filter(use -> use.console().equals(console)).findFirst();
        }

        @Override
        public String toString() {
            return "Provider[id=" + id + ", issuer=" + issuer + ", enabled=" + enabled + "]";
        }
    }

    /**
     * What one console, or one site's plugins, may do with a provider.
     *
     * @param console  {@link #PLATFORM} or a site's id
     * @param signIn   whether people sign in to that console through it
     * @param required whether that console then refuses the passwords of everyone but the pinned superadmin
     * @param create   whom to make an account for at the first sign-in; {@code null} for nobody
     * @param plugins  whether the site's plugins may use it for accounts of their own
     */
    public record Use(String console, boolean signIn, boolean required, Creation create, boolean plugins) {
        public Use {
            Objects.requireNonNull(console, "console");
            if (!console.equals(PLATFORM)) {
                PathSafety.requireSafeId(console);
            }
        }
    }

    /**
     * Whoever has {@code value} in the claim {@code claim} gets an account with {@code role}.
     *
     * @param role a tier's name; never a superadmin's
     */
    public record Creation(String claim, String value, String role) {
        public Creation {
            if (claim == null || claim.isBlank() || value == null || value.isBlank() || role == null || role.isBlank()) {
                throw new IllegalArgumentException("a rule to create accounts needs a claim, a value and a role");
            }
            claim = claim.strip();
            value = value.strip();
            role = role.strip();
        }

        /** An address nobody checked is only what the person typed at the provider, so it admits nobody. */
        public boolean admits(ProvenIdentity person) {
            return person.has(claim, value) && (!claim.equals("email") || person.emailVerified());
        }
    }

    public SsoSettings {
        if (providers == null) { // a file without the list, or with it misspelled, is damaged: never "no providers"
            throw new IllegalArgumentException("the list of providers is missing");
        }
        providers = List.copyOf(providers);
        if (providers.stream().map(Provider::id).distinct().count() != providers.size()) {
            throw new IllegalArgumentException("two providers have the same id");
        }
    }

    public Optional<Provider> provider(String id) {
        return providers.stream().filter(provider -> provider.id().equals(id)).findFirst();
    }

    /** The providers with a button on {@code console}'s sign-in page. */
    public List<Provider> signInOn(String console) {
        return providers.stream().filter(provider -> provider.enabled()
                && provider.use(console).filter(Use::signIn).isPresent()).toList();
    }

    /**
     * Whether {@code console} refuses passwords. Only while a provider that says so can be used there: switching the
     * provider off gives the passwords back.
     */
    public boolean requiredOn(String console) {
        return signInOn(console).stream().anyMatch(provider -> provider.use(console).filter(Use::required).isPresent());
    }
}
