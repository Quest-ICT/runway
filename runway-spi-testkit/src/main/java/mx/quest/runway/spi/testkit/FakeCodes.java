package mx.quest.runway.spi.testkit;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.IntStream;
import mx.quest.runway.spi.model.CodeSetup;
import mx.quest.runway.spi.service.OneTimeCodes;
import mx.quest.runway.spi.service.SecondFactor;

/**
 * A fake of {@link SecondFactor} and {@link OneTimeCodes} for a plugin's tests: {@value #RIGHT} is the right code, and any
 * other is wrong. As with the host, spaces in a code are ignored and a code works once per step: {@link #nextStep()} is half
 * a minute later. Thread-safe.
 */
public final class FakeCodes implements SecondFactor, OneTimeCodes {

    /** The only right code. */
    public static final String RIGHT = "123456";
    private static final String SEAL = "sealed:";
    private static final String SECRET = "AAAABBBBCCCCDDDDEEEEFFFFGGGGHHHH";
    /** What fits in the QR code the host draws. */
    private static final int MAX_QR_CHARS = 2329;

    private volatile boolean active;
    private volatile boolean refusing;
    private volatile boolean unavailable;
    private volatile long step = 1;
    private long confirmedStep;

    /** The signed-in person has two-factor sign-in. */
    public FakeCodes activated() {
        active = true;
        return this;
    }

    /** Codes are refused from now on, as after too many wrong ones. */
    public FakeCodes refusing() {
        refusing = true;
        return this;
    }

    /**
     * The server has no secret key, or another one than when the secrets were sealed: {@link #begin} throws, and what was
     * sealed cannot be read. The signed-in person's codes ({@link SecondFactor}) are not affected.
     */
    public FakeCodes unavailable() {
        unavailable = true;
        return this;
    }

    /** Half a minute later: a used code works again. */
    public FakeCodes nextStep() {
        step++;
        return this;
    }

    @Override
    public boolean active() {
        return active;
    }

    @Override
    public synchronized Result confirm(String code) {
        if (!active) {
            return Result.NOT_ACTIVE;
        }
        if (refusing) {
            return Result.REFUSED;
        }
        if (!right(code) || step <= confirmedStep) {
            return Result.WRONG;
        }
        confirmedStep = step;
        return Result.OK;
    }

    @Override
    public boolean available() {
        return !unavailable;
    }

    @Override
    public CodeSetup begin(String issuer, String account) {
        if (unavailable) {
            throw new IllegalStateException("this server has no secret key");
        }
        return again(SEAL + issuer + ":" + account, issuer, account);
    }

    @Override
    public CodeSetup again(String sealedSecret, String issuer, String account) {
        if (!readable(sealedSecret)) {
            throw new IllegalStateException("the sealed secret cannot be read");
        }
        String who = encoded(Objects.requireNonNull(issuer, "issuer"));
        String uri = "otpauth://totp/" + who + ":" + encoded(Objects.requireNonNull(account, "account")) + "?secret=" + SECRET
                + "&issuer=" + who + "&algorithm=SHA1&digits=6&period=30";
        if (uri.length() > MAX_QR_CHARS) {
            throw new IllegalArgumentException("the text does not fit in a QR code");
        }
        return new CodeSetup(sealedSecret, SECRET, uri, "<svg></svg>");
    }

    @Override
    public boolean readable(String sealedSecret) {
        return !unavailable && sealedSecret != null && sealedSecret.startsWith(SEAL);
    }

    @Override
    public OptionalLong verify(String sealedSecret, String code, long lastStep) {
        return readable(sealedSecret) && right(code) && step > lastStep ? OptionalLong.of(step) : OptionalLong.empty();
    }

    private static boolean right(String code) {
        return code != null && RIGHT.equals(code.replaceAll("\\s", ""));
    }

    private static String encoded(String text) {
        return URLEncoder.encode(text.replace(":", " "), StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override
    public List<String> newRecoveryCodes() {
        return IntStream.range(0, 10).mapToObj(i -> "AAAA-BBBB-CCCC-DDD" + (char) ('A' + i)).toList();
    }

    @Override
    public Optional<String> recoveryHash(String typed) {
        String code = typed == null ? "" : typed.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        return code.length() == 16 ? Optional.of("hash-of-" + code) : Optional.empty();
    }
}
