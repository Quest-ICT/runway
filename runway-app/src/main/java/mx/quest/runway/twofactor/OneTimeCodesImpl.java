package mx.quest.runway.twofactor;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import mx.quest.runway.crypto.SecretCipher;
import mx.quest.runway.spi.model.CodeSetup;
import mx.quest.runway.spi.service.OneTimeCodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One plugin's {@link OneTimeCodes}. The plugin's id is sealed in with the secret, so a value taken from another plugin's
 * files, or from the platform's own accounts, is refused.
 */
public final class OneTimeCodesImpl implements OneTimeCodes {

    private static final Logger log = LoggerFactory.getLogger(OneTimeCodesImpl.class);

    private final String purpose;
    private final SecretCipher cipher;
    private final Clock clock;

    public OneTimeCodesImpl(String pluginId, SecretCipher cipher) {
        this(pluginId, cipher, Clock.systemUTC());
    }

    OneTimeCodesImpl(String pluginId, SecretCipher cipher, Clock clock) {
        this.purpose = "one-time codes of plugin|" + Objects.requireNonNull(pluginId, "pluginId");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public boolean available() {
        return cipher.isAvailable();
    }

    @Override
    public CodeSetup begin(String issuer, String account) {
        String secret = Totp.newSecret();
        return setup(cipher.seal(purpose, secret), secret, issuer, account);
    }

    @Override
    public CodeSetup again(String sealedSecret, String issuer, String account) {
        return setup(sealedSecret, unseal(sealedSecret).orElseThrow(() -> new IllegalStateException(
                "the sealed secret is not this plugin's, or cannot be read on this server")), issuer, account);
    }

    private static CodeSetup setup(String sealed, String secret, String issuer, String account) {
        String uri = Totp.setupUri(Objects.requireNonNull(issuer, "issuer"), Objects.requireNonNull(account, "account"),
                secret);
        return new CodeSetup(sealed, secret, uri, QrSvg.draw(uri));
    }

    @Override
    public boolean readable(String sealedSecret) {
        return unseal(sealedSecret).isPresent();
    }

    @Override
    public OptionalLong verify(String sealedSecret, String code, long lastStep) {
        Optional<String> secret = unseal(sealedSecret);
        return secret.isEmpty() ? OptionalLong.empty() : Totp.accept(secret.get(), code, clock.millis(), lastStep);
    }

    @Override
    public List<String> newRecoveryCodes() {
        return RecoveryCodes.generate();
    }

    @Override
    public Optional<String> recoveryHash(String typed) {
        return Optional.ofNullable(RecoveryCodes.hash(typed));
    }

    private Optional<String> unseal(String sealed) {
        Optional<String> secret = cipher.open(purpose, sealed);
        if (secret.isEmpty() && sealed != null && cipher.isAvailable()) {
            log.warn("{}: a secret cannot be read with this server's runway.security.secret-key, or is another plugin's",
                    purpose);
        }
        return secret;
    }
}
