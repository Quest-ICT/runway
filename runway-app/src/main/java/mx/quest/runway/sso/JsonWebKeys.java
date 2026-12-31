package mx.quest.runway.sso;

import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import tools.jackson.databind.JsonNode;

/**
 * The public keys a provider signs with (RFC 7517), those Runway can use: RSA of at least {@value #MIN_RSA_BITS} bits and
 * P-256. Any other entry is skipped, so a provider that adds a new kind of key breaks nothing.
 */
record JsonWebKeys(List<Key> keys) {

    static final int MIN_RSA_BITS = 2048;
    private static final int MAX_KEYS = 100;

    /** @param algorithm the one signature algorithm this key is for: {@code RS256} or {@code ES256} */
    record Key(String id, String algorithm, PublicKey key) {
    }

    JsonWebKeys {
        keys = List.copyOf(keys);
    }

    static JsonWebKeys parse(JsonNode document) {
        List<Key> usable = new ArrayList<>();
        JsonNode entries = document == null ? null : document.get("keys");
        if (entries != null && entries.isArray()) {
            for (JsonNode entry : entries) {
                if (usable.size() < MAX_KEYS) {
                    Key key = key(entry);
                    if (key != null) {
                        usable.add(key);
                    }
                }
            }
        }
        return new JsonWebKeys(usable);
    }

    /** The keys a token may be signed with: the one it names, or every key of the algorithm when it names none. */
    List<Key> candidates(String id, String algorithm) {
        return keys.stream().filter(key -> key.algorithm().equals(algorithm) && (id == null || id.equals(key.id())))
                .toList();
    }

    private static Key key(JsonNode entry) {
        String use = Json.text(entry, "use");
        String algorithm = Json.text(entry, "alg");
        if (use != null && !use.equals("sig")) {
            return null;
        }
        try {
            String type = Json.text(entry, "kty");
            if ("RSA".equals(type) && (algorithm == null || algorithm.equals("RS256"))) {
                RSAPublicKey key = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                        new RSAPublicKeySpec(number(entry, "n"), number(entry, "e")));
                return key.getModulus().bitLength() < MIN_RSA_BITS ? null : new Key(Json.text(entry, "kid"), "RS256", key);
            }
            if ("EC".equals(type) && "P-256".equals(Json.text(entry, "crv"))
                    && (algorithm == null || algorithm.equals("ES256"))) {
                AlgorithmParameters curve = AlgorithmParameters.getInstance("EC");
                curve.init(new ECGenParameterSpec("secp256r1"));
                return new Key(Json.text(entry, "kid"), "ES256", KeyFactory.getInstance("EC").generatePublic(
                        new ECPublicKeySpec(new ECPoint(number(entry, "x"), number(entry, "y")),
                                curve.getParameterSpec(ECParameterSpec.class))));
            }
            return null;
        } catch (GeneralSecurityException | IllegalArgumentException unusable) {
            return null;
        }
    }

    private static BigInteger number(JsonNode entry, String field) {
        String text = Json.text(entry, field);
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException(field + " is missing");
        }
        return new BigInteger(1, Base64.getUrlDecoder().decode(text));
    }
}
