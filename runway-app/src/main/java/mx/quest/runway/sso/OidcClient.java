package mx.quest.runway.sso;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import mx.quest.runway.net.OutboundHttp;
import mx.quest.runway.sso.OidcException.Kind;

/**
 * Talks to OpenID Connect providers: where to send the browser, and what the code it comes back with proves.
 *
 * <p><b>Where it calls.</b> Only the configured issuer is asked for the provider's addresses, and its answer must name that
 * same issuer; every address must be https ({@link OutboundHttp#secure}). No redirect is followed.
 *
 * <p><b>Bounds.</b> A provider that does not answer must not hold the server. Every call has one deadline for the whole
 * exchange and a size cap; at most {@value #MAX_AT_ONCE} run at a time, {@value #MAX_PER_ISSUER} of them for one provider;
 * whoever finds no place waits a second at most. Addresses and keys are kept for an hour, and that they could not be read
 * for half a minute.
 *
 * <p>Neither the client secret nor a code or token is logged or put in a message.
 */
@Component
public class OidcClient {

    static final int MAX_RESPONSE_BYTES = 256 * 1024;
    static final int MAX_AT_ONCE = 16;
    static final int MAX_PER_ISSUER = 4;
    static final Duration WAIT_FOR_A_PLACE = Duration.ofSeconds(1);
    /** For how long a provider whose addresses or keys could not be read is not asked for them again. */
    static final Duration FAILURE_KEPT = Duration.ofSeconds(30);
    static final Duration KEPT = Duration.ofHours(1);
    /** How often a token that names an unknown key may make Runway ask for the keys again. */
    static final Duration KEYS_AGAIN = Duration.ofMinutes(1);
    private static final Duration DEADLINE = Duration.ofSeconds(10);

    /** One application registered at a provider. */
    public record Registration(String issuer, String clientId, String clientSecret, boolean forPlugin) {

        /** For a console; calls for the plugins of sites have places of their own, so that their visitors take none of these. */
        public Registration(String issuer, String clientId, String clientSecret) {
            this(issuer, clientId, clientSecret, false);
        }

        private String places() {
            return forPlugin ? "plugins|" + issuer : issuer;
        }

        @Override
        public String toString() {
            return "Registration[issuer=" + issuer + ", clientId=" + clientId + "]";
        }
    }

    /** What a sign-in is started with; all of it stays on the server but {@code state}, {@code nonce} and the challenge. */
    public record Attempt(String state, String nonce, String verifier, String returnAddress) {
        @Override
        public String toString() {
            return "Attempt[returnAddress=" + returnAddress + "]";
        }
    }

    /** What a provider publishes about itself. */
    private record Provider(URI authorization, URI token, URI keys, boolean secretInBody, boolean namesItself) {
    }

    private record Kept<T>(T value, Instant at) {
    }

    private final HttpClient http;
    private final Clock clock;
    private final Duration deadline;
    private final Semaphore calls = new Semaphore(MAX_AT_ONCE);
    private final Map<String, Semaphore> callsByIssuer = new ConcurrentHashMap<>();
    private final Map<String, Kept<OidcException>> failures = new ConcurrentHashMap<>();
    private final Map<String, Kept<Provider>> providers = new ConcurrentHashMap<>();
    private final Map<String, Kept<JsonWebKeys>> keys = new ConcurrentHashMap<>();

    @Autowired
    public OidcClient() {
        this(OutboundHttp.client(), Clock.systemUTC(), DEADLINE);
    }

    OidcClient(HttpClient http, Clock clock, Duration deadline) {
        this.http = http;
        this.clock = clock;
        this.deadline = deadline;
    }

    /** The provider's page to send the browser to. */
    public URI signInPage(Registration app, Attempt attempt) throws OidcException {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("response_type", "code");
        query.put("client_id", app.clientId());
        query.put("redirect_uri", attempt.returnAddress());
        query.put("scope", "openid profile email");
        query.put("state", attempt.state());
        query.put("nonce", attempt.nonce());
        query.put("code_challenge", challenge(attempt.verifier()));
        query.put("code_challenge_method", "S256");
        URI page = provider(app.issuer()).authorization();
        return URI.create(page + (page.getRawQuery() == null ? "?" : "&") + form(query));
    }

    /**
     * Exchanges the code the browser came back with, and checks the token.
     *
     * @param answeringIssuer the {@code iss} parameter that came with the code (RFC 9207), or {@code null}: a code of
     *                        another provider must not be sent to this one
     */
    public ProvenIdentity identify(Registration app, Attempt attempt, String code, String answeringIssuer)
            throws OidcException {
        Provider provider = provider(app.issuer());
        if (answeringIssuer == null ? provider.namesItself() : !answeringIssuer.equals(app.issuer())) {
            throw new OidcException(Kind.INVALID, "the answer came from another provider");
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", attempt.returnAddress());
        form.put("code_verifier", attempt.verifier());
        HttpRequest.Builder request = HttpRequest.newBuilder(provider.token())
                .header("Content-Type", "application/x-www-form-urlencoded");
        if (provider.secretInBody()) {
            form.put("client_id", app.clientId());
            form.put("client_secret", app.clientSecret());
        } else { // both are form-encoded first (RFC 6749 2.3.1)
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    (encode(app.clientId()) + ":" + encode(app.clientSecret())).getBytes(StandardCharsets.UTF_8)));
        }
        HttpResponse<byte[]> answer = call(app.places(), request.POST(HttpRequest.BodyPublishers.ofString(form(form))),
                provider.token());
        JsonNode body = Json.object(answer.body());
        if (answer.statusCode() != 200) {
            throw new OidcException(answer.statusCode() >= 500 ? Kind.UNAVAILABLE : Kind.REFUSED, "the provider refused "
                    + "the sign-in (HTTP " + answer.statusCode() + ")" + providersReason(body));
        }
        return IdTokenVerifier.verify(Json.text(body, "id_token"),
                new IdTokenVerifier.Expected(app.issuer(), app.clientId(), attempt.nonce()),
                (id, algorithm, again) -> candidates(app.issuer(), provider, id, algorithm, again), clock.instant());
    }

    /** Asks the provider for its addresses and keys anew, for the settings screen's check. */
    public void check(String issuer) throws OidcException {
        forget(issuer);
        if (keys(issuer, provider(issuer)).keys().isEmpty()) {
            throw new OidcException(Kind.INVALID, "the provider has no RS256 or ES256 key that Runway can use");
        }
    }

    /** Drops what is kept about {@code issuer}. */
    public void forget(String issuer) {
        failures.remove(issuer);
        providers.remove(issuer);
        keys.remove(issuer);
    }

    private List<JsonWebKeys.Key> candidates(String issuer, Provider provider, String id, String algorithm,
                                             boolean again) throws OidcException {
        List<JsonWebKeys.Key> known = keys(issuer, provider).candidates(id, algorithm);
        if (known.isEmpty() || again) { // a key made since; asked once a minute at most, whatever tokens arrive
            Kept<JsonWebKeys> kept = keys.get(issuer);
            if (kept == null || !kept.at().plus(KEYS_AGAIN).isAfter(clock.instant())) {
                known = readKeys(issuer, provider).candidates(id, algorithm);
            }
        }
        return known;
    }

    private JsonWebKeys keys(String issuer, Provider provider) throws OidcException {
        Kept<JsonWebKeys> kept = keys.get(issuer);
        if (fresh(kept)) {
            return kept.value();
        }
        return readKeys(issuer, provider);
    }

    /** Asks for the keys; those kept stay until there are new ones. */
    private JsonWebKeys readKeys(String issuer, Provider provider) throws OidcException {
        JsonWebKeys read = JsonWebKeys.parse(document(issuer, provider.keys(), "keys"));
        keys.put(issuer, new Kept<>(read, clock.instant()));
        return read;
    }

    private Provider provider(String issuer) throws OidcException {
        Kept<Provider> kept = providers.get(issuer);
        if (fresh(kept)) {
            return kept.value();
        }
        String base = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
        URI configuration = address(base + "/.well-known/openid-configuration", "issuer", true);
        JsonNode about = document(issuer, configuration, "configuration");
        if (!issuer.equals(Json.text(about, "issuer"))) {
            throw new OidcException(Kind.INVALID, "the provider calls itself by another issuer than the one configured");
        }
        boolean here = OutboundHttp.isLoopback(configuration.getHost());
        List<String> methods = Json.texts(about, "token_endpoint_auth_methods_supported");
        JsonNode named = about.get("authorization_response_iss_parameter_supported");
        Provider read = new Provider(address(Json.text(about, "authorization_endpoint"), "authorization_endpoint", here),
                address(Json.text(about, "token_endpoint"), "token_endpoint", here),
                address(Json.text(about, "jwks_uri"), "jwks_uri", here),
                !methods.contains("client_secret_basic") && methods.contains("client_secret_post"),
                named != null && named.isBoolean() && named.booleanValue());
        providers.put(issuer, new Kept<>(read, clock.instant()));
        return read;
    }

    private boolean fresh(Kept<?> kept) {
        return kept != null && kept.at().plus(KEPT).isAfter(clock.instant());
    }

    /** @param here whether the provider runs on this machine; only then may it name plain addresses, which are this machine's */
    private static URI address(String address, String what, boolean here) throws OidcException {
        try {
            URI secure = OutboundHttp.secure(address);
            if (!here && secure.getScheme().equalsIgnoreCase("http")) {
                throw new IllegalArgumentException("must use https");
            }
            return secure;
        } catch (IllegalArgumentException refused) {
            throw new OidcException(Kind.INVALID, "the provider's " + what + " " + refused.getMessage());
        }
    }

    private JsonNode document(String issuer, URI address, String what) throws OidcException {
        Kept<OidcException> failed = failures.get(issuer);
        if (failed != null && failed.at().plus(FAILURE_KEPT).isAfter(clock.instant())) {
            throw failed.value();
        }
        try {
            JsonNode read = read(issuer, address, what);
            failures.remove(issuer);
            return read;
        } catch (OidcException unread) {
            if (unread.kind() != Kind.BUSY) {
                failures.put(issuer, new Kept<>(unread, clock.instant()));
            }
            throw unread;
        }
    }

    private JsonNode read(String issuer, URI address, String what) throws OidcException {
        HttpResponse<byte[]> answer = call(issuer, HttpRequest.newBuilder(address).GET(), address);
        JsonNode document = answer.statusCode() == 200 ? Json.object(answer.body()) : null;
        if (document == null) {
            throw new OidcException(Kind.UNAVAILABLE, "the provider's " + what + " could not be read from "
                    + address.getHost() + " (HTTP " + answer.statusCode() + ")");
        }
        return document;
    }

    private HttpResponse<byte[]> call(String places, HttpRequest.Builder request, URI address) throws OidcException {
        Semaphore own = callsByIssuer.computeIfAbsent(places, one -> new Semaphore(MAX_PER_ISSUER));
        takePlace(own);
        try {
            takePlace(calls);
            try {
                return exchange(request, address);
            } finally {
                calls.release();
            }
        } finally {
            own.release();
        }
    }

    private static void takePlace(Semaphore places) throws OidcException {
        try {
            if (!places.tryAcquire(WAIT_FOR_A_PLACE.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new OidcException(Kind.BUSY, "too many sign-ins are waiting for the provider");
            }
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            throw new OidcException(Kind.UNAVAILABLE, "interrupted", stopping);
        }
    }

    private HttpResponse<byte[]> exchange(HttpRequest.Builder request, URI address) throws OidcException {
        long until = System.nanoTime() + deadline.toNanos();
        // The client's own timeout ends with the response's headers; the deadline here covers the body too.
        CompletableFuture<HttpResponse<byte[]>> exchange = null;
        try {
            exchange = http.sendAsync(request.header("Accept", "application/json").timeout(deadline).build(),
                    HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_RESPONSE_BYTES));
            return exchange.get(Math.max(0, until - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException late) {
            throw new OidcException(Kind.UNAVAILABLE, address.getHost() + " did not answer in time");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause() instanceof IOException io ? io : failed;
            throw new OidcException(Kind.UNAVAILABLE, "the call to " + address.getHost() + " failed: "
                    + cause.getClass().getSimpleName(), cause);
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            throw new OidcException(Kind.UNAVAILABLE, "interrupted", stopping);
        } finally {
            if (exchange != null) {
                exchange.cancel(true);
            }
        }
    }

    /** The provider's own error, for the log: it says what to fix. */
    private static String providersReason(JsonNode body) {
        String error = Json.text(body, "error");
        String description = Json.text(body, "error_description");
        String reason = OidcException.oneLine((error == null ? "" : error)
                + (description == null ? "" : ": " + description));
        return reason.isBlank() ? "" : ": " + reason;
    }

    static String challenge(String verifier) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }

    private static String form(Map<String, String> fields) {
        return fields.entrySet().stream().map(field -> field.getKey() + "=" + encode(field.getValue()))
                .collect(Collectors.joining("&"));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
