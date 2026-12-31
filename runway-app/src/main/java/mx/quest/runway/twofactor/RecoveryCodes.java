package mx.quest.runway.twofactor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * The codes a person keeps for the day the phone is gone: ten, each valid once, 80 random bits each, written as
 * {@code ABCD-EFGH-JKLM-NPQR} in the Base32 alphabet. Only their SHA-256 is stored. A plain hash is enough for a value
 * that long and random; a password needs a slow one because people choose it.
 */
final class RecoveryCodes {

    static final int COUNT = 10;
    private static final int BYTES = 10;
    private static final int LENGTH = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private RecoveryCodes() {
    }

    /** A fresh set, as shown to the person. */
    static List<String> generate() {
        List<String> codes = new ArrayList<>(COUNT);
        for (int i = 0; i < COUNT; i++) {
            byte[] random = new byte[BYTES];
            RANDOM.nextBytes(random);
            codes.add(Base32.encode(random).replaceAll("(.{4})(?!$)", "$1-"));
        }
        return List.copyOf(codes);
    }

    /**
     * {@code typed} as it is hashed: upper case, without spaces and dashes, with the digits people read for letters put
     * right (the alphabet has no 0, 1 or 8). {@code null} when it cannot be a recovery code.
     */
    static String normalise(String typed) {
        if (typed == null || typed.length() > 64) {
            return null;
        }
        String code = typed.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT)
                .replace('0', 'O').replace('1', 'I').replace('8', 'B');
        return code.length() == LENGTH && code.matches("[A-Z2-7]+") ? code : null;
    }

    /** The stored form of a code, or {@code null} when {@code typed} cannot be one. */
    static String hash(String typed) {
        String code = normalise(typed);
        if (code == null) {
            return null;
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(code.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is not available", impossible);
        }
    }
}
