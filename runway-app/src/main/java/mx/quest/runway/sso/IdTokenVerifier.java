package mx.quest.runway.sso;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

import mx.quest.runway.sso.OidcException.Kind;

/**
 * Decides whether an ID token proves who is signing in (OpenID Connect Core 3.1.3.7). Everything is refused that is not
 * plainly right: the algorithm must be one of two named here, never what the token would like (no {@code none}, no shared
 * secret), and a key is used only with the algorithm it is for.
 */
final class IdTokenVerifier {

    /** How far the provider's clock may be from this server's. */
    static final Duration TOLERANCE = Duration.ofMinutes(2);
    static final int MAX_TOKEN_CHARS = 48 * 1024;
    private static final int MAX_SUBJECT_CHARS = 255;

    /** The JWT names of the algorithms accepted, and the JDK's. */
    private static final Map<String, String> ALGORITHMS =
            Map.of("RS256", "SHA256withRSA", "ES256", "SHA256withECDSAinP1363Format");

    /**
     * Gives the provider's keys for a key id; it may ask the provider again when it does not know the id.
     * {@code again}: none of those given before fits.
     */
    @FunctionalInterface
    interface Keys {
        List<JsonWebKeys.Key> candidates(String keyId, String algorithm, boolean again) throws OidcException;
    }

    /** @param nonce the one this sign-in was started with */
    record Expected(String issuer, String clientId, String nonce) {
    }

    private IdTokenVerifier() {
    }

    static ProvenIdentity verify(String token, Expected expected, Keys keys, Instant now) throws OidcException {
        if (token == null || token.length() > MAX_TOKEN_CHARS) {
            throw invalid("the provider sent no ID token, or one that is too long");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) {
            throw invalid("the ID token is not a signed token");
        }
        JsonNode header = part(parts[0]);
        String algorithm = Json.text(header, "alg");
        if (algorithm == null || !ALGORITHMS.containsKey(algorithm)) {
            throw invalid("the ID token's algorithm is not RS256 or ES256");
        }
        if (header.has("crit")) {
            throw invalid("the ID token asks for an extension Runway does not know");
        }
        byte[] signature = bytes(parts[2]);
        byte[] signed = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
        String keyId = Json.text(header, "kid");
        if (keys.candidates(keyId, algorithm, false).stream().noneMatch(key -> verifies(key, signed, signature))
                && keys.candidates(keyId, algorithm, true).stream().noneMatch(key -> verifies(key, signed, signature))) {
            throw invalid("the ID token is not signed by the provider");
        }
        return claims(part(parts[1]), expected, now);
    }

    private static ProvenIdentity claims(JsonNode claims, Expected expected, Instant now) throws OidcException {
        if (!expected.issuer().equals(Json.text(claims, "iss"))) {
            throw invalid("the ID token is another issuer's");
        }
        List<String> audience = Json.texts(claims, "aud");
        String presenter = Json.text(claims, "azp");
        if (!audience.contains(expected.clientId()) || claims.has("azp") && !expected.clientId().equals(presenter)
                || audience.size() > 1 && presenter == null) {
            throw invalid("the ID token is for another application");
        }
        String nonce = Json.text(claims, "nonce");
        if (nonce == null || !MessageDigest.isEqual(nonce.getBytes(StandardCharsets.UTF_8),
                expected.nonce().getBytes(StandardCharsets.UTF_8))) {
            throw invalid("the ID token belongs to another sign-in");
        }
        long at = now.getEpochSecond();
        long tolerance = TOLERANCE.toSeconds();
        if (seconds(claims, "exp") <= at - tolerance) {
            throw invalid("the ID token has expired; check the server's clock");
        }
        if (seconds(claims, "iat") > at + tolerance || claims.has("nbf") && seconds(claims, "nbf") > at + tolerance) {
            throw invalid("the ID token is from the future; check the server's clock");
        }
        String subject = Json.text(claims, "sub");
        if (subject == null || subject.isBlank() || subject.length() > MAX_SUBJECT_CHARS
                || !subject.equals(OidcException.oneLine(subject))) {
            throw invalid("the ID token does not say who signed in");
        }
        return new ProvenIdentity(expected.issuer(), subject, claims);
    }

    private static boolean verifies(JsonWebKeys.Key key, byte[] signed, byte[] signature) {
        try {
            Signature check = Signature.getInstance(ALGORITHMS.get(key.algorithm()));
            check.initVerify(key.key());
            check.update(signed);
            return check.verify(signature);
        } catch (GeneralSecurityException malformed) {
            return false;
        }
    }

    /** A time in seconds; a fraction is allowed by the standard. */
    private static long seconds(JsonNode claims, String name) throws OidcException {
        JsonNode value = claims.get(name);
        if (value == null || !value.isNumber()) {
            throw invalid("the ID token has no '" + name + "'");
        }
        double seconds = value.doubleValue();
        if (!(seconds > 0 && seconds < 1e11)) {
            throw invalid("the ID token's '" + name + "' is not a time");
        }
        return (long) seconds;
    }

    private static JsonNode part(String encoded) throws OidcException {
        JsonNode object = Json.object(bytes(encoded));
        if (object == null) {
            throw invalid("the ID token cannot be read");
        }
        return object;
    }

    private static byte[] bytes(String encoded) throws OidcException {
        try {
            return Base64.getUrlDecoder().decode(encoded);
        } catch (IllegalArgumentException notEncoded) {
            throw invalid("the ID token cannot be read");
        }
    }

    private static OidcException invalid(String why) {
        return new OidcException(Kind.INVALID, why);
    }
}
