package mx.quest.runway.twofactor;

import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.OptionalLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Time-based one-time codes (RFC 6238 over RFC 4226): HMAC-SHA-1, six digits, a new code every 30 seconds. These are the
 * parameters every authenticator app supports; several apps ignore any others in the setup text and would then show codes
 * that never match. SHA-1's weakness is in finding collisions, which HMAC does not depend on.
 *
 * <p>Stateless. Accepting each code once and counting the wrong ones is the caller's job.
 */
final class Totp {

    static final int DIGITS = 6;
    static final int STEP_SECONDS = 30;
    /** Codes accepted before and after the current one, for a phone whose clock is a little off. */
    static final int TOLERANCE_STEPS = 1;
    /** 160 bits, the length RFC 4226 recommends. */
    static final int SECRET_BYTES = 20;

    private static final SecureRandom RANDOM = new SecureRandom();

    private Totp() {
    }

    /** A new random secret, in Base32. */
    static String newSecret() {
        byte[] secret = new byte[SECRET_BYTES];
        RANDOM.nextBytes(secret);
        return Base32.encode(secret);
    }

    static long stepAt(long epochMillis) {
        return Math.floorDiv(epochMillis, STEP_SECONDS * 1000L);
    }

    /** The code of {@code step}. */
    static String code(String secret, long step) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(Base32.decode(secret), "HmacSHA1"));
            byte[] hash = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(step).array());
            int offset = hash[hash.length - 1] & 0x0f;
            int number = ByteBuffer.wrap(hash, offset, Integer.BYTES).getInt() & 0x7fffffff;
            return String.format(Locale.ROOT, "%06d", number % 1_000_000);
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("HMAC-SHA-1 is not available", unavailable);
        }
    }

    /**
     * The step whose code {@code typed} is, among the current one and its {@link #TOLERANCE_STEPS} neighbours.
     *
     * @param typed    what the person typed; spaces are ignored, since apps show the code in two groups
     * @param lastStep the last step already accepted: it and every earlier one are refused, so a code works once
     * @return the step to store as the last accepted one, or empty when the code is wrong or was used
     */
    static OptionalLong accept(String secret, String typed, long epochMillis, long lastStep) {
        String code = digits(typed);
        if (code == null) {
            return OptionalLong.empty();
        }
        long now = stepAt(epochMillis);
        OptionalLong accepted = OptionalLong.empty();
        for (long step = now - TOLERANCE_STEPS; step <= now + TOLERANCE_STEPS; step++) {
            boolean same = MessageDigest.isEqual(code.getBytes(StandardCharsets.US_ASCII),
                    code(secret, step).getBytes(StandardCharsets.US_ASCII));
            if (same && step > lastStep && accepted.isEmpty()) {
                accepted = OptionalLong.of(step);
            }
        }
        return accepted;
    }

    /** {@code typed} without spaces when that leaves exactly six ASCII digits, else {@code null}. */
    static String digits(String typed) {
        if (typed == null || typed.length() > 32) {
            return null;
        }
        String code = typed.replaceAll("\\s", "");
        return code.matches("[0-9]{" + DIGITS + "}") ? code : null;
    }

    /**
     * The {@code otpauth://} text an authenticator app reads from the QR code.
     *
     * @param issuer  whose account it is, shown first in the app
     * @param account the account's name within the issuer
     */
    static String setupUri(String issuer, String account, String secret) {
        String who = encode(issuer.replace(":", " "));
        return "otpauth://totp/" + who + ":" + encode(account.replace(":", " ")) + "?secret=" + secret + "&issuer=" + who
                + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + STEP_SECONDS;
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
