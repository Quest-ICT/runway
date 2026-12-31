package mx.quest.runway.sso;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import mx.quest.runway.net.OutboundHttp;
import mx.quest.runway.sso.OidcException.Kind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What Runway asks a provider, and which answers it takes. */
class OidcClientTest {

    private static final OidcClient.Attempt ATTEMPT =
            new OidcClient.Attempt("the-state", "the-nonce", "the-verifier", "https://console.example.test/login");

    private final FakeProvider provider = new FakeProvider();
    private volatile Instant now = Instant.now();
    private final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };
    private final OidcClient client = new OidcClient(OutboundHttp.client(), clock, Duration.ofSeconds(5));

    @BeforeEach
    void start() {
        provider.nonce = "the-nonce";
    }

    @AfterEach
    void stop() {
        provider.close();
    }

    @Test
    void theBrowserIsSentWithEverythingButTheSecrets() throws Exception {
        URI page = client.signInPage(provider.registration(), ATTEMPT);
        assertThat(page.toString()).startsWith(provider.issuer() + "/authorize?");
        assertThat(FakeProvider.form(page.getRawQuery())).containsOnly(Map.entry("response_type", "code"),
                Map.entry("client_id", FakeProvider.CLIENT), Map.entry("redirect_uri", ATTEMPT.returnAddress()),
                Map.entry("scope", "openid profile email"), Map.entry("state", "the-state"), Map.entry("nonce", "the-nonce"),
                Map.entry("code_challenge", OidcClient.challenge("the-verifier")), Map.entry("code_challenge_method", "S256"));
        // RFC 7636, appendix B
        assertThat(OidcClient.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
                .isEqualTo("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM");
    }

    @Test
    void aCodeIsExchangedWithTheSecretAndTheVerifier() throws Exception {
        assertThat(identify().subject()).isEqualTo("person-1");
        assertThat(provider.asked).containsOnly(Map.entry("grant_type", "authorization_code"), Map.entry("code", "a&code"),
                Map.entry("redirect_uri", ATTEMPT.returnAddress()), Map.entry("code_verifier", "the-verifier"));
        assertThat(new String(Base64.getDecoder().decode(provider.authorization.substring("Basic ".length())),
                StandardCharsets.UTF_8)).isEqualTo("runway-client:s3cret+%26+more");
    }

    @Test
    void theSecretGoesInTheBodyWhereTheProviderWantsItThere() throws Exception {
        provider.configuration = about -> {
            about.put("token_endpoint_auth_methods_supported", List.of("client_secret_post", "private_key_jwt"));
            return about;
        };
        identify();
        assertThat(provider.asked).contains(Map.entry("client_id", FakeProvider.CLIENT),
                Map.entry("client_secret", FakeProvider.SECRET));
        assertThat(provider.authorization).isNull();
    }

    @Test
    void aProviderThatNamesAnotherIssuerOrAnUnsafeAddressIsRefused() {
        for (Map.Entry<String, String> lie : Map.of("issuer", "https://login.example.test", "token_endpoint",
                "http://login.example.test/token", "authorization_endpoint", "javascript:alert(1)", "jwks_uri", "").entrySet()) {
            provider.configuration = about -> {
                about.put(lie.getKey(), lie.getValue());
                return about;
            };
            client.forget(provider.issuer());
            fails(Kind.INVALID);
        }
        assertThat(provider.tokenRequests).hasValue(0);
        assertThatThrownBy(() -> client.check("http://login.example.test")).hasMessageContaining("https");
    }

    @Test
    void aCodeOfAnotherProviderIsNotSentToThisOne() throws Exception {
        assertThatThrownBy(() -> client.identify(provider.registration(), ATTEMPT, "code", "https://other.example.test"))
                .isInstanceOf(OidcException.class);
        provider.configuration = about -> {
            about.put("authorization_response_iss_parameter_supported", true);
            return about;
        };
        client.forget(provider.issuer());
        fails(Kind.INVALID);
        assertThat(provider.tokenRequests).hasValue(0);
        assertThat(client.identify(provider.registration(), ATTEMPT, "code", provider.issuer()).subject()).isEqualTo("person-1");
    }

    @Test
    void theProvidersRefusalIsSaidInOneLine() {
        provider.tokenStatus = 401;
        assertThatThrownBy(this::identify).isInstanceOfSatisfying(OidcException.class, refusal -> {
            assertThat(refusal.kind()).isEqualTo(Kind.REFUSED);
            assertThat(refusal.getMessage()).contains("invalid_client: wrong secret").doesNotContain("\n", FakeProvider.SECRET);
        });
    }

    @Test
    void aNewKeyIsFetchedOnceAMinuteAtMost() throws Exception {
        identify();
        assertThat(provider.keyRequests).hasValue(1);
        provider.token = token -> provider.signed("RS256", "rsa-2", provider.standard());
        for (int i = 0; i < 5; i++) {
            fails(Kind.INVALID);
        }
        assertThat(provider.keyRequests).hasValue(1);
        provider.published = Map.of("rsa-2", provider.rsa);
        now = now.plusSeconds(61);
        assertThat(identify().subject()).isEqualTo("person-1");
        assertThat(provider.keyRequests).hasValue(2);
    }

    @Test
    void aProviderThatDoesNotAnswerHoldsNobodyForLong() {
        OidcClient hurried = new OidcClient(OutboundHttp.client(), clock, Duration.ofSeconds(1));
        provider.delayMillis = 6_000;
        long before = System.nanoTime();
        assertThatThrownBy(() -> hurried.identify(provider.registration(), ATTEMPT, "code", null))
                .isInstanceOfSatisfying(OidcException.class, late -> assertThat(late.kind()).isEqualTo(Kind.UNAVAILABLE));
        assertThat(Duration.ofNanos(System.nanoTime() - before)).isLessThan(Duration.ofMillis(5_900));
        assertThat(provider.tokenRequests).as("it was the slow call that was given up").hasValue(1);
    }

    /** The HTTP client's own timeout ends with the headers: a body that stops halfway is this class's to give up. */
    @Test
    void anAnswerThatStopsHalfwayHoldsNobodyForLong() {
        OidcClient hurried = new OidcClient(OutboundHttp.client(), clock, Duration.ofSeconds(1));
        provider.halfway = new java.util.concurrent.CountDownLatch(1);
        long before = System.nanoTime();
        try {
            assertThatThrownBy(() -> hurried.identify(provider.registration(), ATTEMPT, "code", null))
                    .isInstanceOfSatisfying(OidcException.class, late -> assertThat(late.kind()).isEqualTo(Kind.UNAVAILABLE));
        } finally {
            provider.halfway.countDown();
        }
        assertThat(Duration.ofNanos(System.nanoTime() - before)).isLessThan(Duration.ofSeconds(10));
        assertThat(provider.tokenRequests).hasValue(1);
    }

    @Test
    void anAnswerWithoutEndIsNotReadToTheEnd() throws Exception {
        for (int size : new int[] {OidcClient.MAX_RESPONSE_BYTES, 1_000}) {
            provider.configuration = about -> {
                about.put("padding", "x".repeat(size));
                return about;
            };
            client.forget(provider.issuer());
            if (size == 1_000) {
                assertThat(identify().subject()).isEqualTo("person-1");
            } else {
                fails(Kind.UNAVAILABLE);
            }
        }
    }

    /** However many people sign in at once, slow providers hold a few threads each, and no more than a fixed number together. */
    @Test
    void onlySoManyCallsRunAtOnce() throws Exception {
        List<FakeProvider> slow = new java.util.ArrayList<>();
        java.util.concurrent.CountDownLatch answer = new java.util.concurrent.CountDownLatch(1);
        OidcClient patient = new OidcClient(OutboundHttp.newClient(), clock, Duration.ofSeconds(30));
        try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i <= OidcClient.MAX_AT_ONCE / OidcClient.MAX_PER_ISSUER; i++) {
                FakeProvider one = new FakeProvider();
                one.nonce = "the-nonce";
                one.halfway = answer;
                slow.add(one);
                patient.check(one.issuer());
            }
            var done = new java.util.concurrent.ExecutorCompletionService<Kind>(threads);
            int sent = 0;
            for (FakeProvider one : slow) {
                for (int i = 0; i <= OidcClient.MAX_PER_ISSUER; i++, sent++) {
                    done.submit(() -> {
                        try {
                            patient.identify(one.registration(), ATTEMPT, "code", null);
                            return null;
                        } catch (OidcException refused) {
                            return refused.kind();
                        }
                    });
                }
            }
            for (int i = OidcClient.MAX_AT_ONCE; i < sent; i++) { // those who find no place are told so, and wait for nobody
                var told = done.poll(20, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(told).as("answer %d of those without a place", i).isNotNull();
                assertThat(told.get()).isEqualTo(Kind.BUSY);
            }
            assertThat(slow).allSatisfy(one -> assertThat(one.underWay.get()).isLessThanOrEqualTo(OidcClient.MAX_PER_ISSUER));
            org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(slow.stream().mapToInt(one -> one.underWay.get())
                    .sum()).isEqualTo(OidcClient.MAX_AT_ONCE));
            answer.countDown();
            for (int i = 0; i < OidcClient.MAX_AT_ONCE; i++) {
                assertThat(done.take().get()).as("those with a place are answered").isNull();
            }
        } finally {
            answer.countDown();
            slow.forEach(FakeProvider::close);
        }
    }

    /** A provider that takes connections and never answers must hold few threads, and only for its own sign-ins. */
    @Test
    void aSilentProviderIsAskedOnceInAWhileAndLeavesTheOthersAlone() throws Exception {
        try (java.net.ServerSocket silent = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
             var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            OidcClient hurried = new OidcClient(OutboundHttp.newClient(), clock, Duration.ofSeconds(3));
            OidcClient.Registration dead = new OidcClient.Registration("http://127.0.0.1:" + silent.getLocalPort(), "c", "s");
            List<java.util.concurrent.Future<Long>> waits = new java.util.ArrayList<>();
            for (int i = 0; i < 40; i++) {
                waits.add(threads.submit(() -> {
                    long from = System.nanoTime();
                    assertThatThrownBy(() -> hurried.signInPage(dead, ATTEMPT)).isInstanceOfSatisfying(OidcException.class,
                            late -> assertThat(late.temporary()).isTrue());
                    return Duration.ofNanos(System.nanoTime() - from).toMillis();
                }));
            }
            Thread.sleep(300);
            assertThat(hurried.signInPage(provider.registration(), ATTEMPT).toString()).startsWith(provider.issuer());
            int long_ = 0;
            for (var wait : waits) {
                long_ += wait.get() > 2_500 ? 1 : 0;
            }
            assertThat(long_).as("requests held for the whole deadline").isLessThanOrEqualTo(OidcClient.MAX_PER_ISSUER);
            long from = System.nanoTime();
            assertThatThrownBy(() -> hurried.signInPage(dead, ATTEMPT)).isInstanceOf(OidcException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - from)).as("answered from memory").isLessThan(Duration.ofMillis(500));
        }
    }

    /** Plain http is for a provider on this machine; one elsewhere must not point the server at itself. */
    @Test
    void onlyAProviderHereMayNamePlainAddresses() throws Exception {
        java.lang.reflect.Method address = OidcClient.class.getDeclaredMethod("address", String.class, String.class, boolean.class);
        address.setAccessible(true);
        assertThat(address.invoke(null, "http://127.0.0.1:1/token", "token_endpoint", true)).isNotNull();
        assertThatThrownBy(() -> address.invoke(null, "http://127.0.0.1:1/token", "token_endpoint", false))
                .hasCauseInstanceOf(OidcException.class);
        assertThat(address.invoke(null, "https://login.example.test/token", "token_endpoint", false)).isNotNull();
    }

    private ProvenIdentity identify() throws OidcException {
        return client.identify(provider.registration(), ATTEMPT, "a&code", null);
    }

    private void fails(Kind kind) {
        assertThatThrownBy(this::identify).isInstanceOfSatisfying(OidcException.class,
                refusal -> assertThat(refusal.kind()).isEqualTo(kind));
    }
}
