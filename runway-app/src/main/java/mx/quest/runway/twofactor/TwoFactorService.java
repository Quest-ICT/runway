package mx.quest.runway.twofactor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import mx.quest.runway.crypto.SecretCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Turns a second factor on and off and checks codes, for every console account. It decides nothing about sessions: the
 * sign-in step and the screens ask it and act on the answer.
 *
 * <h2>Limits on wrong codes</h2>
 * The count is kept with the account and changed under the store's lock before the answer goes out, so guesses sent at
 * the same moment are all counted, and neither a restart nor another node ({@link ClusterGuard}) starts it afresh. After every
 * {@link #WRONG_BEFORE_REFUSAL} wrong codes with no right one between them, codes are refused for
 * {@link #FIRST_REFUSAL}, doubling up to {@link #LONGEST_REFUSAL}. Whoever gets that far knows the password, so a
 * stranger cannot lock a person out.
 *
 * <p>Recovery codes are never refused for that reason: they are too long to guess, and they are the owner's way in while
 * somebody else is guessing.
 *
 * <h2>Fail closed</h2>
 * A secret that cannot be decrypted (the platform key was lost or changed) means {@link Result#UNREADABLE}, never "no
 * second factor"; an unreadable file throws. Recovery codes still work then, because they are hashed, not encrypted.
 */
@Service
public class TwoFactorService {

    static final int WRONG_BEFORE_REFUSAL = 10;
    static final Duration FIRST_REFUSAL = Duration.ofMinutes(15);
    static final Duration LONGEST_REFUSAL = Duration.ofHours(24);

    /** The purposes secrets are sealed for ({@link SecretCipher#seal}); an account's has its id added. */
    private static final String SEALED_ACCOUNT = "two-factor secret of account|";
    private static final String SESSION = "two-factor text in a session";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Logger log = LoggerFactory.getLogger(TwoFactorService.class);

    /** What became of a typed code. */
    public enum Result {
        /** The app's code was right. */
        ACCEPTED,
        /** A recovery code was right; it is used up. */
        RECOVERY_USED,
        /** Not a right code, or one already used. */
        WRONG,
        /** Too many wrong codes: none is accepted for now, a right one included. Recovery codes are. */
        REFUSED,
        /** The stored secret cannot be read with this server's key. */
        UNREADABLE,
        /** The account has no second factor. */
        NOT_ENROLLED;

        /** Whether the person proved to be the owner. */
        public boolean ok() {
            return this == ACCEPTED || this == RECOVERY_USED;
        }
    }

    /**
     * @param result        what became of the code
     * @param counted       whether it counts as a wrong guess, for the address too: a right code used a second time, and text
     *                      that is no code at all, do not
     * @param refusalBegan  this very code started a refusal: the moment to write it down and tell the owner
     * @param recoveryLeft  recovery codes still unused
     */
    public record Outcome(Result result, boolean counted, boolean refusalBegan, int recoveryLeft) {
    }

    /**
     * An account's second factor as screens show it.
     *
     * @param enrolmentId  changes when it is set up again
     * @param enabledAt    when it was turned on (epoch milliseconds)
     * @param recoveryLeft recovery codes still unused
     * @param browsers     browsers remembered, those whose days are over included
     */
    public record Status(String enrolmentId, long enabledAt, int recoveryLeft, int browsers) {
    }

    /**
     * What a person needs to set up their app. Not stored: nothing changes until {@link #enable}.
     *
     * @param secret the secret in Base32, for typing it in
     * @param uri    the text of the QR code
     * @param qrSvg  the QR code as an SVG element
     */
    public record Setup(String secret, String uri, String qrSvg) {
        /** Without the secret. */
        @Override
        public String toString() {
            return "Setup[…]";
        }
    }

    private final TwoFactorStore store;
    private final SecretCipher cipher;
    private final ClusterGuard cluster;
    private final Clock clock;

    @Autowired
    public TwoFactorService(TwoFactorStore store, SecretCipher cipher, ObjectProvider<ClusterGuard> cluster) {
        this(store, cipher, cluster.getIfAvailable(ClusterGuard::singleNode), Clock.systemUTC());
    }

    TwoFactorService(TwoFactorStore store, SecretCipher cipher, ClusterGuard cluster, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
        this.cluster = Objects.requireNonNull(cluster, "cluster");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Whether a second factor can be set up here: the platform key, which encrypts the secrets, is configured. */
    public boolean available() {
        return cipher.isAvailable();
    }

    /** The id of the account's enrolment, empty when it has none ({@link TwoFactorStore#enrolmentId}). */
    public String enrolmentId(AccountRef account) {
        return store.enrolmentId(account);
    }

    /** The account's second factor; empty when it has none. Throws when that cannot be known. */
    public Optional<Status> status(AccountRef account) {
        return store.find(account).map(e -> new Status(e.id(), e.enabledAt(), e.recovery().size(),
                e.browsers().size()));
    }

    /** A new secret in its stored, encrypted form, to keep in a session while the person sets up the app. */
    public String newSealedSecret() {
        return sealForSession(Totp.newSecret());
    }

    /** Encrypts {@code text} for the person's own session, which on a cluster leaves this server's memory. */
    public String sealForSession(String text) {
        return cipher.seal(SESSION, text);
    }

    /** {@link #sealForSession} in clear. */
    public String unseal(String sealed) {
        String text = readable(sealed, SESSION);
        if (text == null) {
            throw new IllegalStateException("the text cannot be read with this server's key");
        }
        return text;
    }

    /** A new secret for {@code account} at {@code issuer}, to show once. */
    public Setup begin(String issuer, String account) {
        return setup(issuer, account, Totp.newSecret());
    }

    /** The same setup again, for a page shown a second time (a wrong first code). */
    public Setup setup(String issuer, String account, String secret) {
        String uri = Totp.setupUri(issuer, account, secret);
        return new Setup(secret, uri, QrSvg.draw(uri));
    }

    /**
     * Turns the second factor on, once {@code code} shows that the app has the secret and that the clocks agree.
     *
     * @return the recovery codes, to show once; empty when the code is wrong, and nothing is stored then
     * @throws IllegalStateException if the account already has a second factor, or no platform key is configured
     */
    public Optional<List<String>> enable(AccountRef account, String secret, String code) {
        return store(account, secret, code, false);
    }

    /**
     * Moves the second factor to another phone: the new app's first {@code code} puts its secret in the old one's place, with
     * new recovery codes. The caller has made sure that the person is the owner. Remembered browsers are forgotten.
     *
     * @return as {@link #enable}; it throws when there is nothing to replace
     */
    public Optional<List<String>> replace(AccountRef account, String secret, String code) {
        return store(account, secret, code, true);
    }

    private Optional<List<String>> store(AccountRef account, String secret, String code, boolean replacing) {
        long now = clock.millis();
        OptionalLong step = Totp.accept(secret, code, now, Long.MIN_VALUE);
        if (step.isEmpty()) {
            return Optional.empty();
        }
        List<String> codes = RecoveryCodes.generate();
        Enrolment enrolment = new Enrolment(account.principalId(), UUID.randomUUID().toString(), sealed(account, secret),
                codes.stream().map(RecoveryCodes::hash).toList(), now, step.getAsLong(), 0, 0,
                List.of());
        store.update(account, stored -> {
            if ((stored != null) != replacing) {
                throw new IllegalStateException(replacing ? "the account has no second factor to replace"
                        : "the account already has a second factor");
            }
            return enrolment;
        });
        return Optional.of(codes);
    }

    /** Checks what the person typed: the app's code or a recovery code. A right one is used up. */
    public Outcome verify(AccountRef account, String typed) {
        AtomicReference<Outcome> outcome = new AtomicReference<>();
        store.update(account, stored -> {
            if (stored == null) {
                outcome.set(new Outcome(Result.NOT_ENROLLED, false, false, 0));
                return null;
            }
            return check(stored, typed, outcome);
        });
        return outcome.get();
    }

    private Enrolment check(Enrolment stored, String typed, AtomicReference<Outcome> outcome) {
        long now = clock.millis();
        int left = stored.recovery().size();
        String hash = RecoveryCodes.hash(typed);
        if (hash != null && stored.recovery().contains(hash) && cluster.claim(stored.id() + "|" + hash)) {
            outcome.set(new Outcome(Result.RECOVERY_USED, false, false, left - 1));
            return stored.withoutRecovery(hash);
        }
        if (Totp.digits(typed) == null) {
            outcome.set(new Outcome(Result.WRONG, false, false, left)); // not a code at all, so not a guess at one
            return stored;
        }
        if (now < stored.refusedUntil()) {
            outcome.set(new Outcome(Result.REFUSED, false, false, left));
            return stored;
        }
        String secret = readable(stored.secret(), SEALED_ACCOUNT + stored.principalId());
        if (secret == null) {
            outcome.set(new Outcome(Result.UNREADABLE, false, false, left));
            return stored;
        }
        OptionalLong step = Totp.accept(secret, typed, now, stored.lastStep());
        if (step.isPresent() && cluster.claim(stored.id() + "|" + step.getAsLong())) {
            outcome.set(new Outcome(Result.ACCEPTED, false, false, left));
            return stored.accepted(step.getAsLong());
        }
        if (Totp.accept(secret, typed, now, Long.MIN_VALUE).isPresent()) {
            outcome.set(new Outcome(Result.WRONG, false, false, left)); // right, but used: a double click, not a guess
            return stored;
        }
        int wrong = stored.wrong() + 1;
        boolean refuse = wrong % WRONG_BEFORE_REFUSAL == 0;
        outcome.set(new Outcome(Result.WRONG, true, refuse, left));
        return stored.refused(wrong, refuse ? now + refusal(wrong / WRONG_BEFORE_REFUSAL).toMillis() : 0);
    }

    /** How long the {@code n}-th refusal in a row lasts. */
    static Duration refusal(int n) {
        Duration length = FIRST_REFUSAL;
        for (int i = 1; i < n && length.compareTo(LONGEST_REFUSAL) < 0; i++) {
            length = length.multipliedBy(2);
        }
        return length.compareTo(LONGEST_REFUSAL) > 0 ? LONGEST_REFUSAL : length;
    }

    /** Replaces the recovery codes, used and unused. Empty when the account has no second factor. */
    public Optional<List<String>> newRecoveryCodes(AccountRef account) {
        List<String> codes = RecoveryCodes.generate();
        AtomicReference<List<String>> given = new AtomicReference<>();
        store.update(account, stored -> {
            if (stored == null) {
                return null;
            }
            given.set(codes);
            return stored.withRecovery(codes.stream().map(RecoveryCodes::hash).toList());
        });
        return Optional.ofNullable(given.get());
    }

    /**
     * Remembers a browser that just gave a code.
     *
     * @param console      which console: a remembered browser counts on no other
     * @param passwordHash the account's password hash as stored now
     * @return the token to keep in the browser; only a hash of it is stored
     */
    public Optional<String> remember(AccountRef account, String console, String passwordHash) {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = Base32.encode(random);
        AtomicReference<String> given = new AtomicReference<>();
        store.update(account, stored -> {
            if (stored == null) {
                return null;
            }
            given.set(token);
            return stored.withBrowser(new Enrolment.Browser(browserHash(token, console, passwordHash), clock.millis()));
        });
        return Optional.ofNullable(given.get());
    }

    /** Whether {@code token} is a browser's that gave a code on this console within {@code days} days. */
    public boolean remembered(AccountRef account, String console, String passwordHash, String token, int days) {
        if (token == null || token.isBlank() || token.length() > 128 || days <= 0) {
            return false;
        }
        String hash = browserHash(token, console, passwordHash);
        long now = clock.millis();
        return store.find(account).stream().flatMap(e -> e.browsers().stream())
                .anyMatch(b -> b.hash().equals(hash) && b.at() <= now && now - b.at() < Duration.ofDays(days).toMillis());
    }

    /** Asks every browser for a code again. */
    public void forgetBrowsers(AccountRef account) {
        store.update(account, stored -> stored == null ? null : stored.withoutBrowsers());
    }

    private static String browserHash(String token, String console, String passwordHash) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((token + "\n" + console + "\n" + passwordHash).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is not available", impossible);
        }
    }

    /** Turns the second factor off. Returns whether there was one. */
    public boolean remove(AccountRef account) {
        AtomicReference<Boolean> had = new AtomicReference<>(false);
        store.update(account, stored -> {
            had.set(stored != null);
            return null;
        });
        return had.get();
    }

    private String sealed(AccountRef account, String secret) {
        return cipher.seal(SEALED_ACCOUNT + account.principalId(), secret);
    }

    /** The text sealed for {@code purpose}; {@code null} when this server cannot read it or it was sealed for another. */
    private String readable(String stored, String purpose) {
        Optional<String> text = cipher.open(purpose, stored);
        if (text.isEmpty() && cipher.isAvailable()) {
            log.warn("a two-factor secret cannot be read: it was stored with another runway.security.secret-key, or for "
                    + "another account. The account can sign in with a recovery code, or after its second factor is removed");
        }
        return text.orElse(null);
    }
}
