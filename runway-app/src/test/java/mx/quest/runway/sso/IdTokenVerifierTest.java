package mx.quest.runway.sso;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A token that is not plainly this sign-in's, by this provider, for this application, proves nothing. */
class IdTokenVerifierTest {

    private static final FakeProvider PROVIDER = new FakeProvider();
    private static final Instant NOW = Instant.now();
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();

    static {
        PROVIDER.nonce = "the-nonce";
    }

    @AfterAll
    static void stop() {
        PROVIDER.close();
    }

    private static JsonWebKeys keys(Map<String, KeyPair> pairs) {
        return JsonWebKeys.parse(new ObjectMapper().valueToTree(Map.of("keys",
                pairs.entrySet().stream().map(k -> FakeProvider.jwk(k.getKey(), k.getValue())).toList())));
    }

    private static ProvenIdentity verify(String token) throws OidcException {
        JsonWebKeys keys = keys(PROVIDER.published);
        return IdTokenVerifier.verify(token, new IdTokenVerifier.Expected(PROVIDER.issuer(), FakeProvider.CLIENT, "the-nonce"),
                (id, algorithm, again) -> keys.candidates(id, algorithm), NOW);
    }

    private static String token(Consumer<Map<String, Object>> change) {
        Map<String, Object> claims = PROVIDER.standard();
        change.accept(claims);
        return PROVIDER.signed("RS256", "rsa-1", claims);
    }

    @Test
    void aRightTokenSaysWhoSignedInWithEitherAlgorithm() throws Exception {
        for (String token : List.of(PROVIDER.signed("RS256", "rsa-1", PROVIDER.standard()),
                PROVIDER.signed("ES256", "ec-1", PROVIDER.standard()), PROVIDER.signed("RS256", null, PROVIDER.standard()),
                token(c -> c.put("aud", List.of(FakeProvider.CLIENT))),
                token(c -> c.putAll(Map.of("aud", List.of("other", FakeProvider.CLIENT), "azp", FakeProvider.CLIENT))))) {
            ProvenIdentity person = verify(token);
            assertThat(person.issuer()).isEqualTo(PROVIDER.issuer());
            assertThat(person.subject()).isEqualTo("person-1");
            assertThat(person.username()).isEqualTo("ana");
            assertThat(person.emailVerified()).isFalse();
            assertThat(person.has("groups", "staff")).isTrue();
            assertThat(person.has("groups", "Staff")).isFalse();
            assertThat(person.has("groups", "sta")).isFalse();
            assertThat(person.has("missing", "staff")).isFalse();
        }
    }

    static Stream<Arguments> wrongClaims() {
        long now = NOW.getEpochSecond();
        return Stream.<Map.Entry<String, Consumer<Map<String, Object>>>>of(
                Map.entry("another issuer", c -> c.put("iss", "https://evil.example")),
                Map.entry("issuer with a slash more", c -> c.put("iss", PROVIDER.issuer() + "/")),
                Map.entry("no issuer", c -> c.remove("iss")),
                Map.entry("another audience", c -> c.put("aud", "other")),
                Map.entry("no audience", c -> c.remove("aud")),
                Map.entry("several audiences without azp", c -> c.put("aud", List.of(FakeProvider.CLIENT, "other"))),
                Map.entry("presented by another", c -> c.put("azp", "other")),
                Map.entry("azp that is no text", c -> c.put("azp", 7)),
                Map.entry("another nonce", c -> c.put("nonce", "old")),
                Map.entry("no nonce", c -> c.remove("nonce")),
                Map.entry("expired", c -> c.put("exp", now - 121)),
                Map.entry("no expiry", c -> c.remove("exp")),
                Map.entry("expiry as text", c -> c.put("exp", String.valueOf(now + 300))),
                Map.entry("endless", c -> c.put("exp", 1e300)),
                Map.entry("issued in the future", c -> c.put("iat", now + 200)),
                Map.entry("not valid yet", c -> c.put("nbf", now + 200)),
                Map.entry("no subject", c -> c.remove("sub")),
                Map.entry("blank subject", c -> c.put("sub", " ")),
                Map.entry("subject with a line break", c -> c.put("sub", "a\nb")),
                Map.entry("subject that is a number", c -> c.put("sub", 12)),
                Map.entry("endless subject", c -> c.put("sub", "x".repeat(256))))
                .map(entry -> Arguments.of(entry.getKey(), entry.getValue()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("wrongClaims")
    void aWellSignedTokenWithAWrongClaimIsRefused(String what, Consumer<Map<String, Object>> change) {
        refused(token(change));
    }

    @Test
    void aTokenNobodyOrSomebodyElseSignedIsRefused() throws Exception {
        String right = PROVIDER.signed("RS256", "rsa-1", PROVIDER.standard());
        String[] parts = right.split("\\.");
        refused(FakeProvider.part(Map.of("alg", "none")) + "." + parts[1] + ".");
        refused(FakeProvider.part(Map.of("alg", "RS256", "kid", "rsa-1")) + "." + parts[1] + ".");
        refused(parts[0] + "." + parts[1] + "." + URL.encodeToString(new byte[256]));
        refused(FakeProvider.signed("RS256", "rsa-1", PROVIDER.standard(), FakeProvider.pair("RSA").getPrivate()));
        refused(PROVIDER.signed("RS256", "unknown", PROVIDER.standard()));
        refused(PROVIDER.signed("RS256", "ec-1", PROVIDER.standard()));
        Map<String, Object> changed = PROVIDER.standard();
        changed.put("sub", "somebody-else");
        refused(parts[0] + "." + FakeProvider.part(changed) + "." + parts[2]);
        refused(FakeProvider.part(Map.of("alg", "ES256", "kid", "ec-1")) + "." + parts[1] + "." + URL.encodeToString(new byte[64]));
    }

    /** The oldest trick: the provider's public key, which everybody has, used as a shared secret. */
    @Test
    void thePublicKeyIsNeverASharedSecret() throws Exception {
        String text = FakeProvider.part(Map.of("alg", "HS256", "kid", "rsa-1")) + "." + FakeProvider.part(PROVIDER.standard());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(PROVIDER.rsa.getPublic().getEncoded(), "HmacSHA256"));
        refused(text + "." + URL.encodeToString(mac.doFinal(text.getBytes(StandardCharsets.US_ASCII))));
    }

    @Test
    void whatIsNotATokenIsRefused() {
        refused(null);
        for (String text : List.of("", "a.b.c", "..", "a.b", "a.b.c.d.e", "x".repeat(IdTokenVerifier.MAX_TOKEN_CHARS + 1))) {
            refused(text);
        }
        String twice = URL.encodeToString("{\"alg\":\"RS256\",\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        refused(twice + "." + FakeProvider.part(PROVIDER.standard()) + ".AA");
        refused(FakeProvider.part(Map.of("alg", "RS256", "crit", List.of("b64"))) + "." + FakeProvider.part(PROVIDER.standard()) + ".AA");
    }

    @Test
    void weakAndUnknownKeysAreLeftOut() throws Exception {
        java.security.KeyPairGenerator small = java.security.KeyPairGenerator.getInstance("RSA");
        small.initialize(1024);
        Map<String, Object> encryption = new java.util.HashMap<>(FakeProvider.jwk("enc", PROVIDER.rsa));
        encryption.put("use", "enc");
        JsonWebKeys keys = JsonWebKeys.parse(new ObjectMapper().valueToTree(Map.of("keys", List.of(
                FakeProvider.jwk("small", small.generateKeyPair()), encryption, Map.of("kty", "OKP", "crv", "Ed25519", "x", "AA"),
                Map.of("kty", "RSA"), "text", FakeProvider.jwk("good", PROVIDER.rsa)))));
        assertThat(keys.keys()).extracting(JsonWebKeys.Key::id).containsExactly("good");
    }

    private static void refused(String token) {
        assertThatThrownBy(() -> verify(token)).isInstanceOfSatisfying(OidcException.class,
                refusal -> assertThat(refusal.kind()).isEqualTo(OidcException.Kind.INVALID));
    }
}
