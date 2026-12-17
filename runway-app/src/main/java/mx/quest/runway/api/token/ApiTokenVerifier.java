package mx.quest.runway.api.token;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.authz.TokenPrincipal;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.web.CidrSet;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Checks the token of one admin API call, in this order:
 * <ol>
 *   <li>the token string has the published shape;</li>
 *   <li>the id exists, and the token is active and not expired;</li>
 *   <li><b>the source rule, before any secret comparison:</b> on the loopback listener any token passes; on the
 *       public listener the token must list source CIDRs containing the client address, and the request must be
 *       secure ({@code 403 auth.tls-required});</li>
 *   <li>the failure throttle for (token id, client address);</li>
 *   <li>the constant-time comparison of the secret's hash;</li>
 *   <li>the issuer as stored now: present, enabled, same password (by fingerprint), still holding every key on the
 *       token. A failure here suspends the token, audited once;</li>
 *   <li>for a site token, the site still exists in the incarnation the token was issued in.</li>
 * </ol>
 * Steps 1, 2, 3 (except TLS) and 5 answer one and the same {@code 401 auth.invalid-token}, so a caller learns nothing
 * about which ids exist. A source refusal is not counted as a bad secret, so nobody can lock a token by sending it
 * from the wrong place; failures only slow down the (id, address) pair that makes them, and a burst raises one audit
 * line a minute, never a lock on the token.
 */
@Component
public class ApiTokenVerifier {

    /** Failures allowed per (token id, address) within {@link #WINDOW} before further attempts are refused. */
    static final int MAX_FAILURES = 10;
    static final Duration WINDOW = Duration.ofMinutes(5);

    /** At most one {@code api.auth-failed} audit line per (token id, address) per this interval. */
    static final Duration AUDIT_INTERVAL = Duration.ofMinutes(1);

    private final ApiTokenStore store;
    private final ApiTokenService tokens;
    private final ApiTokenUsage usage;
    private final SiteIncarnations incarnations;
    private final Map<String, Deque<Instant>> failures = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastAudit = new ConcurrentHashMap<>();

    public ApiTokenVerifier(ApiTokenStore store, ApiTokenService tokens, ApiTokenUsage usage,
                            SiteIncarnations incarnations) {
        this.store = store;
        this.tokens = tokens;
        this.usage = usage;
        this.incarnations = incarnations;
    }

    /**
     * The facts of one call the verifier needs, gathered by the filter from the server's side of the request.
     *
     * @param token          the bearer token string
     * @param clientAddress  the client's address as the trusted-proxy gate settled it
     * @param onApiListener  whether the request arrived on the loopback API listener
     * @param secure         whether the request arrived over TLS (directly or from a trusted proxy)
     */
    public record Call(String token, String clientAddress, boolean onApiListener, boolean secure) {
        @Override
        public String toString() {
            return "Call[client=" + clientAddress + ", listener=" + onApiListener + ", token=<hidden>]";
        }
    }

    /**
     * Verifies {@code call} and returns the principal it authenticates.
     *
     * @throws ApiException {@code 401 auth.invalid-token} or {@code 403 auth.tls-required}
     */
    public TokenPrincipal verify(Call call) {
        ApiTokenFormat.Parsed parsed = ApiTokenFormat.parse(call.token()).orElseThrow(ApiTokenVerifier::invalid);
        ApiToken token = store.find(parsed.id()).orElseThrow(ApiTokenVerifier::invalid);
        if (token.state() != ApiTokenState.ACTIVE || token.expiredAt(OffsetDateTime.now())) {
            throw invalid();
        }
        checkSource(token, call);
        String pair = token.id() + "|" + call.clientAddress();
        if (throttled(pair)) {
            throw invalid();
        }
        if (!ApiTokenFormat.matches(parsed.secret(), token.hash())) {
            fail(token, pair, call.clientAddress());
            throw invalid();
        }
        RunwayUserDetails issuer = checkIssuer(token);
        checkIncarnation(token);
        usage.record(token.id(), call.clientAddress());
        return new TokenPrincipal(token.id(), token.name(), token.realm(), token.site(),
                java.util.Set.copyOf(token.permissions()), issuer);
    }

    /**
     * The token as it stands now, for work that runs after the call that started it (a queued job): active, not
     * expired, its issuer still enabled, with the same password and every key on the token, and its site the same
     * incarnation. The secret and the source address were checked by that call and are not checked again.
     *
     * @throws ApiException {@code 401 auth.invalid-token} when the token may no longer act
     */
    public TokenPrincipal recheck(String tokenId) {
        ApiToken token = store.find(tokenId).orElseThrow(ApiTokenVerifier::invalid);
        if (token.state() != ApiTokenState.ACTIVE || token.expiredAt(OffsetDateTime.now())) {
            throw invalid();
        }
        RunwayUserDetails issuer = checkIssuer(token);
        checkIncarnation(token);
        return new TokenPrincipal(token.id(), token.name(), token.realm(), token.site(),
                java.util.Set.copyOf(token.permissions()), issuer);
    }

    private void checkIncarnation(ApiToken token) {
        if (token.realm() == Realm.TENANT) {
            Optional<String> current = incarnations.current(token.site());
            if (current.isEmpty() || !current.get().equals(token.siteIncarnation())) {
                throw invalid();
            }
        }
    }

    private static void checkSource(ApiToken token, Call call) {
        if (call.onApiListener()) {
            return;
        }
        if (token.cidrs().isEmpty() || !CidrSet.of(token.cidrs()).contains(call.clientAddress())) {
            throw invalid();
        }
        if (!call.secure()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "auth.tls-required",
                    "This token may be used from this address only over HTTPS. Call the server with https://.");
        }
    }

    private RunwayUserDetails checkIssuer(ApiToken token) {
        Optional<RunwayUserDetails> found = tokens.issuerOf(token);
        if (found.isEmpty()) {
            tokens.suspend(token, "issuer.deleted");
            throw invalid();
        }
        RunwayUserDetails issuer = found.get();
        if (!issuer.isEnabled()) {
            tokens.suspend(token, "issuer.disabled");
            throw invalid();
        }
        if (!ApiTokenFormat.credentialFingerprint(issuer.getPassword()).equals(token.issuerCredential())) {
            tokens.suspend(token, "issuer.password-changed");
            throw invalid();
        }
        if (!tokens.issuerHoldsAll(token, issuer)) {
            tokens.suspend(token, "issuer.lost-permission");
            throw invalid();
        }
        return issuer;
    }

    private boolean throttled(String pair) {
        Deque<Instant> recent = failures.get(pair);
        if (recent == null) {
            return false;
        }
        synchronized (recent) {
            prune(recent, Instant.now());
            return recent.size() >= MAX_FAILURES;
        }
    }

    private void fail(ApiToken token, String pair, String address) {
        Instant now = Instant.now();
        Deque<Instant> recent = failures.computeIfAbsent(pair, key -> new ArrayDeque<>());
        synchronized (recent) {
            prune(recent, now);
            recent.addLast(now);
        }
        Instant previous = lastAudit.get(pair);
        if (previous == null || Duration.between(previous, now).compareTo(AUDIT_INTERVAL) >= 0) {
            lastAudit.put(pair, now);
            tokens.audit(token, "api:" + token.id(), "api.auth-failed", "token=" + token.name() + " id="
                    + token.id() + " ip=" + address + " reason=bad-secret");
        }
        if (failures.size() > 10_000) {
            failures.clear(); // bound the memory a flood of distinct pairs can take; the cost is a reset throttle
            lastAudit.clear();
        }
    }

    private static void prune(Deque<Instant> recent, Instant now) {
        while (!recent.isEmpty() && Duration.between(recent.peekFirst(), now).compareTo(WINDOW) > 0) {
            recent.removeFirst();
        }
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "auth.invalid-token",
                "The API token is not valid here: it may be mistyped, expired, suspended or revoked, or not "
                        + "allowed from this address. Check it in the console under Settings → API tokens.");
    }
}
