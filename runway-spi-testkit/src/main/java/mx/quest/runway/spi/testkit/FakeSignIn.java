package mx.quest.runway.spi.testkit;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import mx.quest.runway.spi.model.ExternalIdentity;
import mx.quest.runway.spi.model.SignInProvider;
import mx.quest.runway.spi.model.SignInResult;
import mx.quest.runway.spi.model.SignInStart;
import mx.quest.runway.spi.service.ExternalSignIn;

/**
 * A fake of {@link ExternalSignIn} for a plugin's tests. {@link #begin} answers with an address under
 * {@code https://provider.test/}, and {@link #answer} is the query the provider would come back with, the {@code sso} the
 * host adds to the return address included. As with the host, only the sealed state of the same start, provider and site is
 * accepted, and it looks like the host's: about 1 KB, with characters to encode in a cookie. Thread-safe.
 *
 * <p>The host always checks that {@code returnUrl} is on one of the site's own hosts. The fake does not know them, and checks
 * it only after {@link #onHosts}: use that in the test of the code that builds the address.
 */
public final class FakeSignIn implements ExternalSignIn {

    private final List<SignInProvider> providers = new ArrayList<>();
    private final AtomicInteger starts = new AtomicInteger();
    private volatile SignInResult next = SignInResult.failed(SignInResult.Outcome.DENIED);
    private volatile List<String> hosts;
    private volatile boolean unreachable;

    /** Offers a provider on every site. */
    public synchronized FakeSignIn offering(String id, String name) {
        providers.add(new SignInProvider(id, name));
        return this;
    }

    /** The person who signs in at the provider from now on. */
    public FakeSignIn as(ExternalIdentity person) {
        return answering(SignInResult.of(person));
    }

    /** What becomes of the sign-ins from now on; they can begin. */
    public FakeSignIn failing(SignInResult.Outcome outcome) {
        return answering(SignInResult.failed(outcome));
    }

    /**
     * The hosts the sites have: {@link #begin} refuses a return address on any other from now on, as the host does. None at
     * all is a site without a host or a base URL, where no sign-in can begin.
     */
    public FakeSignIn onHosts(String... names) {
        hosts = List.of(names);
        return this;
    }

    /**
     * No provider answers from now on, though each is still offered: {@link #begin} throws {@link IllegalStateException}, and
     * {@link #finish} answers {@code UNAVAILABLE}. {@link #as} and {@link #failing} end it.
     */
    public FakeSignIn unreachable() {
        unreachable = true;
        return this;
    }

    private FakeSignIn answering(SignInResult result) {
        next = result;
        unreachable = false;
        return this;
    }

    /** The query the browser brings back from {@code start}. */
    public static Map<String, List<String>> answer(SignInStart start) {
        return Map.of("sso", List.of(providerOf(start)), "code", List.of("a-code"), "state",
                List.of(parameter(start.address(), "state")));
    }

    /** The query the browser brings back when the person says no at the provider. */
    public static Map<String, List<String>> refusal(SignInStart start) {
        return Map.of("sso", List.of(providerOf(start)), "error", List.of("access_denied"), "state",
                List.of(parameter(start.address(), "state")));
    }

    @Override
    public synchronized List<SignInProvider> providers(String siteId) {
        return List.copyOf(providers);
    }

    @Override
    public SignInStart begin(String siteId, String providerId, String returnUrl) {
        requireAddress(returnUrl);
        if (providers(siteId).stream().noneMatch(provider -> provider.id().equals(providerId))) {
            throw new IllegalStateException("the provider is not offered");
        }
        if (unreachable) {
            throw new IllegalStateException("the provider cannot be used: it does not answer");
        }
        String state = "state-" + starts.incrementAndGet();
        String back = returnUrl + "?sso=" + encoded(providerId);
        return new SignInStart("https://provider.test/authorize?redirect_uri=" + encoded(back) + "&state=" + state,
                sealed(siteId, providerId, state));
    }

    @Override
    public SignInResult finish(String siteId, String sealedState, Map<String, List<String>> query) {
        String provider = one(query, "sso");
        String state = one(query, "state");
        if (provider == null || state == null || !sealed(siteId, provider, state).equals(sealedState)
                || providers(siteId).stream().noneMatch(offered -> offered.id().equals(provider))) {
            return SignInResult.failed(SignInResult.Outcome.EXPIRED);
        }
        if (one(query, "code") == null) {
            return SignInResult.failed(SignInResult.Outcome.DENIED);
        }
        return unreachable ? SignInResult.failed(SignInResult.Outcome.UNAVAILABLE) : next;
    }

    private void requireAddress(String returnUrl) {
        URI uri;
        try {
            uri = URI.create(returnUrl == null ? "" : returnUrl);
        } catch (IllegalArgumentException notAnAddress) {
            throw new IllegalArgumentException("returnUrl is not an address");
        }
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("returnUrl must be an absolute address without a query or fragment");
        }
        List<String> own = hosts;
        if (own != null && own.stream().noneMatch(host -> host.equalsIgnoreCase(uri.getHost()))) {
            throw new IllegalArgumentException("returnUrl is not on one of the site's hosts");
        }
    }

    /** The host's form: {@code ENC(} padded Base64 {@code )}, here with a {@code +} and a {@code /} in every one. */
    private static String sealed(String siteId, String providerId, String state) {
        byte[] text = (siteId + "|" + providerId + "|" + state + "|").getBytes(StandardCharsets.UTF_8);
        byte[] bytes = Arrays.copyOf(new byte[] {(byte) 0xfb, (byte) 0xff, (byte) 0xfe},
                Math.max(700, 3 + text.length + 2) / 3 * 3 + 1);
        System.arraycopy(text, 0, bytes, 3, text.length);
        return "ENC(" + Base64.getEncoder().encodeToString(bytes) + ")";
    }

    private static String providerOf(SignInStart start) {
        return parameter(parameter(start.address(), "redirect_uri"), "sso");
    }

    private static String parameter(String address, String name) {
        for (String pair : address.substring(address.indexOf('?') + 1).split("&")) {
            if (pair.startsWith(name + "=")) {
                return URLDecoder.decode(pair.substring(name.length() + 1), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalArgumentException("not a start of this fake");
    }

    private static String one(Map<String, List<String>> query, String name) {
        List<String> values = query == null ? null : query.get(name);
        return values == null || values.size() != 1 ? null : values.getFirst();
    }

    private static String encoded(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
