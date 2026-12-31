package mx.quest.runway.crypto;

import java.util.Optional;

/**
 * Symmetric encryption of stored secrets (AES-256-GCM) in the tagged {@code ENC(<base64>)} form — the kernel
 * service the settings code uses to encrypt {@code secret}-typed settings on save and to decrypt them on read.
 * It is <b>kernel-internal</b>: a plugin cannot inject it (host linkage is blocked). A plugin reads its secrets in
 * clear through the SPI instead — {@code PluginSettings.secret(siteId, key)} for per-site settings and
 * {@code PluginSettings.appSecret(key)} (SPI 1.1.0) for app-level ones, which otherwise bind only in their
 * {@code ENC(...)} form.
 *
 * <p>Encryption is <b>non-deterministic</b> (a fresh GCM nonce each call), so the same plaintext yields a
 * different ciphertext every time — never compare secrets by their stored form. The cipher is unavailable
 * until the installation's master key ({@code runway.security.secret-key}) is configured; callers must check
 * {@link #isAvailable()} (or be ready for {@link IllegalStateException}) before encrypting.
 */
public interface SecretCipher {

    /** Whether a master key is configured, so {@link #encrypt(String)} can run. */
    boolean isAvailable();

    /**
     * Encrypts {@code plaintext} and returns the tagged {@code ENC(...)} form for storage.
     *
     * @throws IllegalStateException if no master key is configured ({@link #isAvailable()} is false)
     */
    String encrypt(String plaintext);

    /**
     * Returns the plaintext of a value: decrypts a tagged {@code ENC(...)} value, or returns a non-tagged
     * value unchanged (so a hand-written plaintext secret still works). Throws only on a tagged value that
     * fails to decrypt (wrong key / corrupt ciphertext).
     */
    String decrypt(String value);

    /**
     * Encrypts {@code text} for one purpose: only {@link #open} with the same purpose reads it. For what the kernel itself
     * writes and must be able to trust, such as a second factor's secret or a sign-in under way. {@link #encrypt} is for
     * settings, whose text somebody types: without the purpose, a site administrator could have any text encrypted there
     * and use the result in another place.
     *
     * @throws IllegalStateException if no master key is configured
     */
    default String seal(String purpose, String text) {
        throw new UnsupportedOperationException("this cipher does not seal");
    }

    /**
     * What {@link #seal} was given; empty when {@code sealed} was not sealed with this key for this purpose. That includes
     * every value of {@link #encrypt}, and {@link #decrypt} in turn refuses a sealed one.
     */
    default Optional<String> open(String purpose, String sealed) {
        throw new UnsupportedOperationException("this cipher does not seal");
    }

    /** Whether {@code value} is in the tagged {@code ENC(...)} form (so it is an encrypted secret). */
    boolean isEncrypted(String value);
}
