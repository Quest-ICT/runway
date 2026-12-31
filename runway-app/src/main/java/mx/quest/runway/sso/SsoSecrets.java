package mx.quest.runway.sso;

import java.util.Objects;
import java.util.Optional;

import org.springframework.stereotype.Component;

import mx.quest.runway.crypto.SecretCipher;

/**
 * Encrypts what single sign-on keeps out of sight, each text for its own purpose ({@link SecretCipher#seal}): one moved to
 * another provider's entry or another plugin, or encrypted as a setting, is not accepted.
 */
@Component
public class SsoSecrets {

    private final SecretCipher cipher;

    public SsoSecrets(SecretCipher cipher) {
        this.cipher = Objects.requireNonNull(cipher, "cipher");
    }

    /** Whether secrets can be stored at all: {@code runway.security.secret-key} is configured. */
    public boolean available() {
        return cipher.isAvailable();
    }

    public String sealClientSecret(String providerId, String secret) {
        return cipher.seal(clientSecret(providerId), secret);
    }

    /** The provider's client secret; empty when this server cannot read it, or it is another provider's. */
    public Optional<String> clientSecret(SsoSettings.Provider provider) {
        return cipher.open(clientSecret(provider.id()), provider.clientSecret());
    }

    private static String clientSecret(String providerId) {
        return "sso client secret|" + providerId;
    }

    /** {@code text} for a plugin to carry around in a browser. */
    String sealFor(String pluginId, String text) {
        return cipher.seal("sso state of plugin|" + pluginId, text);
    }

    Optional<String> openFor(String pluginId, String sealed) {
        return cipher.open("sso state of plugin|" + pluginId, sealed);
    }
}
