package mx.quest.runway.sso;

import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteHosts;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.ExternalIdentity;
import mx.quest.runway.spi.model.SignInProvider;
import mx.quest.runway.spi.model.SignInResult;
import mx.quest.runway.spi.model.SignInResult.Outcome;
import mx.quest.runway.spi.model.SignInStart;
import mx.quest.runway.spi.service.ExternalSignIn;

/**
 * One plugin's {@link ExternalSignIn}. A plugin's routes have no session of the host's, so what the consoles keep in theirs
 * travels encrypted in the browser: sealed for the plugin, and naming the site, so that neither another plugin nor another
 * site accepts it.
 */
public final class ExternalSignInImpl implements ExternalSignIn {

    private static final Logger log = LoggerFactory.getLogger(ExternalSignInImpl.class);
    private static final Duration LIFETIME = Duration.ofMinutes(10);
    /**
     * In every return address: a provider that sends the browser on to another one, to have that one's code brought to itself,
     * is found out by it (not all providers name themselves in their answers).
     */
    static final String PROVIDER_PARAM = "sso";
    private static final int MAX_STATE_CHARS = 8 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String pluginId;
    private final SsoSettingsStore settings;
    private final SsoSecrets secrets;
    private final OidcClient client;
    private final SiteStore sites;
    private final Set<String> reported = ConcurrentHashMap.newKeySet();

    public ExternalSignInImpl(String pluginId, SsoSettingsStore settings, SsoSecrets secrets, OidcClient client,
                              SiteStore sites) {
        this.pluginId = pluginId;
        this.settings = settings;
        this.secrets = secrets;
        this.client = client;
        this.sites = sites;
    }

    @Override
    public List<SignInProvider> providers(String siteId) {
        return usable(siteId).map(provider -> new SignInProvider(provider.id(), provider.name())).toList();
    }

    @Override
    public SignInStart begin(String siteId, String providerId, String returnUrl) {
        requireOwnAddress(siteId, returnUrl);
        SsoSettings.Provider provider = usable(siteId).filter(p -> p.id().equals(providerId)).findFirst()
                .orElseThrow(() -> new IllegalStateException("the provider is not offered to this site's plugins"));
        OidcClient.Attempt attempt = new OidcClient.Attempt(random(), random(), random(),
                returnUrl + "?" + PROVIDER_PARAM + "=" + provider.id());
        try {
            String address = client.signInPage(registration(provider), attempt).toString();
            return new SignInStart(address, secrets.sealFor(pluginId, Stream.of(siteId, provider.id(), provider.issuer(),
                            provider.clientId(), attempt.state(), attempt.nonce(), attempt.verifier(), attempt.returnAddress(),
                            Long.toString(System.currentTimeMillis()))
                    .map(part -> URLEncoder.encode(part, StandardCharsets.UTF_8)).collect(Collectors.joining("|"))));
        } catch (OidcException problem) {
            throw new IllegalStateException("the provider cannot be used: " + problem.getMessage(), problem);
        }
    }

    @Override
    public SignInResult finish(String siteId, String sealedState, Map<String, List<String>> query) {
        List<String> kept = sealedState == null || sealedState.length() > MAX_STATE_CHARS ? List.of()
                : secrets.openFor(pluginId, sealedState).map(text -> Arrays.stream(text.split("\\|", -1))
                        .map(part -> URLDecoder.decode(part, StandardCharsets.UTF_8)).toList()).orElse(List.of());
        if (kept.size() != 9 || !kept.get(0).equals(siteId) || query == null || !same(kept.get(4), one(query, "state"))
                || !kept.get(1).equals(one(query, PROVIDER_PARAM))
                || Math.abs(System.currentTimeMillis() - Long.parseLong(kept.get(8))) > LIFETIME.toMillis()) {
            return SignInResult.failed(Outcome.EXPIRED);
        }
        Optional<SsoSettings.Provider> provider = usable(siteId).filter(p -> p.id().equals(kept.get(1))
                && p.issuer().equals(kept.get(2)) && p.clientId().equals(kept.get(3))).findFirst();
        if (provider.isEmpty()) {
            return SignInResult.failed(Outcome.EXPIRED);
        }
        String code = one(query, "code");
        if (code == null) {
            return SignInResult.failed(Outcome.DENIED);
        }
        try {
            ProvenIdentity person = client.identify(registration(provider.get()),
                    new OidcClient.Attempt(kept.get(4), kept.get(5), kept.get(6), kept.get(7)), code, one(query, "iss"));
            return SignInResult.of(new ExternalIdentity(person.issuer(), person.subject(), person.name(),
                    person.username(), person.email(), person.emailVerified()));
        } catch (OidcException problem) {
            log.warn("plugin '{}', site '{}': the sign-in through provider '{}' failed: {}", pluginId, siteId,
                    provider.get().id(), problem.getMessage());
            return SignInResult.failed(problem.temporary() ? Outcome.UNAVAILABLE
                    : Outcome.FAILED);
        }
    }

    private Stream<SsoSettings.Provider> usable(String siteId) {
        return siteId == null || siteId.equals(SsoSettings.PLATFORM) ? Stream.empty()
                : settings.current().providers().stream().filter(provider -> provider.enabled()
                        && provider.use(siteId).filter(SsoSettings.Use::plugins).isPresent());
    }

    private OidcClient.Registration registration(SsoSettings.Provider provider) throws OidcException {
        return new OidcClient.Registration(provider.issuer(), provider.clientId(), secrets.clientSecret(provider)
                .orElseThrow(() -> new OidcException(OidcException.Kind.REFUSED, "its client secret is missing, or was "
                        + "stored with another secret key")), true);
    }

    /** The provider sends the code there: never to another site, whatever a request told the plugin its host was. */
    private void requireOwnAddress(String siteId, String returnUrl) {
        URI uri;
        try {
            uri = URI.create(returnUrl == null ? "" : returnUrl);
        } catch (IllegalArgumentException notAnAddress) {
            throw new IllegalArgumentException("returnUrl is not an address");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("https") || scheme.equals("http")) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("returnUrl must be an absolute address without a query or fragment");
        }
        Site site;
        try {
            site = sites.find(siteId).orElseThrow(() -> new IllegalArgumentException("there is no such site"));
        } catch (UncheckedIOException unreadable) { // the contract knows two exceptions
            throw new IllegalStateException("the site cannot be read", unreadable);
        }
        String host = SiteHosts.key(uri.getHost());
        if (site.hosts().stream().noneMatch(own -> SiteHosts.key(own).equals(host)) && !host.equals(baseHost(site))) {
            if (reported.add(siteId)) { // said once: the address comes from a visitor's request
                log.warn("plugin '{}': the sign-in of its own accounts does not work on site '{}' at an address that is none of "
                        + "the site's hosts. Add the host people use to the site, or give the site a base URL on it", pluginId,
                        siteId);
            }
            throw new IllegalArgumentException("returnUrl is not on one of the site's hosts");
        }
    }

    private static String baseHost(Site site) {
        try {
            String host = site.baseUrl() == null ? null : URI.create(site.baseUrl().strip()).getHost();
            return host == null ? "" : SiteHosts.key(host);
        } catch (IllegalArgumentException notAnAddress) {
            return "";
        }
    }

    private static String one(Map<String, List<String>> query, String name) {
        List<String> values = query.get(name);
        return values == null || values.size() != 1 ? null : values.getFirst();
    }

    private static boolean same(String kept, String sent) {
        return sent != null && MessageDigest.isEqual(kept.getBytes(StandardCharsets.UTF_8),
                sent.getBytes(StandardCharsets.UTF_8));
    }

    private static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
