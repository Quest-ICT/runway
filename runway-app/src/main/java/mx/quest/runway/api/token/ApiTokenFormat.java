package mx.quest.runway.api.token;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The API token string and its hashing.
 *
 * <p>A token is {@code rwt_<id>_<secret>}: the id is 12 characters {@code [A-Za-z0-9]} and public, the secret 64
 * lower-case hex characters (256 random bits). The published pattern {@link #PATTERN} lets secret scanners find a
 * leaked token. Only the SHA-256 of the secret is stored: a 256-bit random secret needs no stretching, and a
 * deliberately slow hash on every call would compete with sign-ins for the password-hashing capacity.
 */
public final class ApiTokenFormat {

    /** The published pattern of a whole token, for secret scanners. */
    public static final String PATTERN = "^rwt_[A-Za-z0-9]{12}_[0-9a-f]{64}$";

    /** The prefix of a token's principal id; reserved, so no user, grant or role can use it. */
    public static final String PRINCIPAL_PREFIX = "api-";

    /** The prefix of every token string. */
    public static final String TOKEN_PREFIX = "rwt_";

    private static final Pattern TOKEN = Pattern.compile("rwt_([A-Za-z0-9]{12})_([0-9a-f]{64})");
    private static final String ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private ApiTokenFormat() {
    }

    /** A token string split into its public id and its secret. */
    public record Parsed(String id, String secret) {
        @Override
        public String toString() {
            return "Parsed[id=" + id + ", secret=<hidden>]"; // never log a secret by accident
        }
    }

    /** A freshly generated token: the whole string (shown once) and its parts. */
    public record Generated(String token, String id, String secret) {
        @Override
        public String toString() {
            return "Generated[id=" + id + ", token=<hidden>]";
        }
    }

    /** Parses a token string; empty unless it matches {@link #PATTERN} exactly. */
    public static Optional<Parsed> parse(String token) {
        if (token == null || token.length() != 4 + 12 + 1 + 64) {
            return Optional.empty();
        }
        Matcher matcher = TOKEN.matcher(token);
        return matcher.matches() ? Optional.of(new Parsed(matcher.group(1), matcher.group(2))) : Optional.empty();
    }

    /** A new random id. */
    public static String newId() {
        StringBuilder id = new StringBuilder(12);
        for (int i = 0; i < 12; i++) {
            id.append(ID_ALPHABET.charAt(RANDOM.nextInt(ID_ALPHABET.length())));
        }
        return id.toString();
    }

    /** A new random secret: 32 bytes as 64 lower-case hex characters. */
    public static String newSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** A new token for {@code id}. */
    public static Generated generate(String id) {
        String secret = newSecret();
        return new Generated(TOKEN_PREFIX + id + "_" + secret, id, secret);
    }

    /** The stored form of a secret: lower-case hex SHA-256 of its ASCII bytes. */
    public static String hash(String secret) {
        return HexFormat.of().formatHex(sha256(secret.getBytes(StandardCharsets.US_ASCII)));
    }

    /** Whether {@code secret} hashes to {@code storedHash}, compared in constant time. */
    public static boolean matches(String secret, String storedHash) {
        if (secret == null || storedHash == null) {
            return false;
        }
        byte[] expected;
        try {
            expected = HexFormat.of().parseHex(storedHash);
        } catch (IllegalArgumentException malformed) {
            return false;
        }
        return MessageDigest.isEqual(sha256(secret.getBytes(StandardCharsets.US_ASCII)), expected);
    }

    /**
     * A fingerprint of a person's stored password hash: the first 16 bytes of its SHA-256, in hex. Stored on a token
     * at issue; when the person's password changes by any route the stored hash changes, the fingerprint no longer
     * matches, and the token is suspended. It reveals nothing usable about the password hash.
     */
    public static String credentialFingerprint(String passwordHash) {
        byte[] digest = sha256((passwordHash == null ? "" : passwordHash).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest, 0, 16);
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }
}
