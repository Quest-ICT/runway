package mx.quest.runway.sso;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.ObjectMapper;

/** An OpenID Connect provider for tests, on this machine's loopback address. A test can make it lie in every way. */
public final class FakeProvider implements AutoCloseable {

    public static final String CLIENT = "runway-client";
    public static final String SECRET = "s3cret & more";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();

    public final KeyPair rsa = pair("RSA");
    public final KeyPair ec = pair("EC");
    /** The key ids published; change it to publish other keys. */
    public volatile Map<String, KeyPair> published = Map.of("rsa-1", rsa, "ec-1", ec);
    /** What becomes of the configuration, the claims, and the finished token. */
    public volatile UnaryOperator<Map<String, Object>> configuration = about -> about;
    public volatile UnaryOperator<Map<String, Object>> claims = claims -> claims;
    public volatile UnaryOperator<String> token = token -> token;
    public volatile int tokenStatus = 200;
    public volatile long delayMillis;
    /** When set, the token endpoint sends its headers and half of its answer, and the rest only when this opens. */
    public volatile CountDownLatch halfway;
    /** What Runway sent to the token endpoint last. */
    public volatile Map<String, String> asked = Map.of();
    public volatile String authorization;
    public final AtomicInteger keyRequests = new AtomicInteger();
    public final AtomicInteger tokenRequests = new AtomicInteger();
    /** Token requests being answered now. */
    public final AtomicInteger underWay = new AtomicInteger();
    /** The nonce of the sign-in under way, as a real provider keeps it with the code. */
    public volatile String nonce = "";

    /** The challenge and return address of the sign-in under way; when set, a code is redeemed only with what fits them. */
    public volatile String challenge;
    public volatile String returnAddress;

    private final HttpServer server;

    public FakeProvider() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/.well-known/openid-configuration", exchange -> send(exchange, 200, configuration.apply(about())));
        server.createContext("/keys", exchange -> {
            keyRequests.incrementAndGet();
            send(exchange, 200, Map.of("keys", published.entrySet().stream().map(k -> jwk(k.getKey(), k.getValue())).toList()));
        });
        server.createContext("/token", exchange -> {
            tokenRequests.incrementAndGet();
            asked = form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            underWay.incrementAndGet();
            pause();
            int status = challenge != null && !challenge.equals(OidcClient.challenge(asked.getOrDefault("code_verifier", "")))
                    || returnAddress != null && !returnAddress.equals(asked.get("redirect_uri")) ? 400 : tokenStatus;
            send(exchange, status, status == 200
                    ? Map.of("token_type", "Bearer", "access_token", "unused", "id_token", token.apply(signed("RS256", "rsa-1", claims.apply(standard()))))
                    : Map.of("error", "invalid_client", "error_description", "wrong\nsecret"), halfway);
            underWay.decrementAndGet();
        });
        server.start();
    }

    public String issuer() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public OidcClient.Registration registration() {
        return new OidcClient.Registration(issuer(), CLIENT, SECRET);
    }

    private Map<String, Object> about() {
        Map<String, Object> about = new LinkedHashMap<>();
        about.put("issuer", issuer());
        about.put("authorization_endpoint", issuer() + "/authorize");
        about.put("token_endpoint", issuer() + "/token");
        about.put("jwks_uri", issuer() + "/keys");
        return about;
    }

    /** The claims of a right token for the sign-in under way. */
    public Map<String, Object> standard() {
        long now = System.currentTimeMillis() / 1000;
        Map<String, Object> all = new LinkedHashMap<>(Map.of("iss", issuer(), "aud", CLIENT, "sub", "person-1",
                "nonce", nonce, "iat", now, "exp", now + 300));
        all.putAll(Map.of("name", "Ana Example", "preferred_username", "ana", "email", "ana@example.test",
                "groups", List.of("staff", "editors")));
        return all;
    }

    /** A token signed with this provider's own key of the algorithm. */
    public String signed(String algorithm, String keyId, Map<String, Object> claims) {
        return signed(algorithm, keyId, claims, (algorithm.equals("ES256") ? ec : rsa).getPrivate());
    }

    public static String signed(String algorithm, String keyId, Map<String, Object> claims, PrivateKey key) {
        Map<String, Object> header = new LinkedHashMap<>(Map.of("alg", algorithm));
        if (keyId != null) {
            header.put("kid", keyId);
        }
        String text = part(header) + "." + part(claims);
        try {
            Signature signature = Signature.getInstance(algorithm.equals("ES256") ? "SHA256withECDSAinP1363Format" : "SHA256withRSA");
            signature.initSign(key);
            signature.update(text.getBytes(StandardCharsets.US_ASCII));
            return text + "." + URL.encodeToString(signature.sign());
        } catch (GeneralSecurityException failed) {
            throw new IllegalStateException(failed);
        }
    }

    public static String part(Map<String, Object> json) {
        return URL.encodeToString(JSON.writeValueAsBytes(json));
    }

    public static KeyPair pair(String type) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(type);
            if (type.equals("EC")) {
                generator.initialize(new ECGenParameterSpec("secp256r1"));
            } else {
                generator.initialize(2048);
            }
            return generator.generateKeyPair();
        } catch (GeneralSecurityException failed) {
            throw new IllegalStateException(failed);
        }
    }

    public static Map<String, Object> jwk(String id, KeyPair pair) {
        if (pair.getPublic() instanceof RSAPublicKey key) {
            return Map.of("kty", "RSA", "kid", id, "use", "sig", "n", number(key.getModulus()), "e",
                    number(key.getPublicExponent()));
        }
        ECPublicKey key = (ECPublicKey) pair.getPublic();
        return Map.of("kty", "EC", "kid", id, "crv", "P-256", "x", number(key.getW().getAffineX()), "y",
                number(key.getW().getAffineY()));
    }

    private static String number(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return URL.encodeToString(bytes[0] == 0 ? java.util.Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    static Map<String, String> form(String text) {
        Map<String, String> fields = new HashMap<>();
        for (String field : text.split("&")) {
            String[] pair = field.split("=", 2);
            fields.put(pair[0], pair.length < 2 ? "" : URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return fields;
    }

    private void pause() {
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        }
    }

    private static void send(HttpExchange exchange, int status, Object body) throws IOException {
        send(exchange, status, body, null);
    }

    private static void send(HttpExchange exchange, int status, Object body, CountDownLatch halfway) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (exchange) {
            int first = halfway == null ? bytes.length : bytes.length / 2;
            exchange.getResponseBody().write(bytes, 0, first);
            if (halfway != null) {
                exchange.getResponseBody().flush();
                halfway.await(30, TimeUnit.SECONDS); // on its own, should Runway wait for it
                exchange.getResponseBody().write(bytes, first, bytes.length - first);
            }
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        } catch (IOException gaveUp) {
            if (halfway == null) {
                throw gaveUp;
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
