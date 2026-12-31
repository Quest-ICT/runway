package mx.quest.runway.spi.model;

import java.util.Objects;

/**
 * What {@link mx.quest.runway.spi.service.OneTimeCodes} hands a plugin to set up an authenticator app.
 *
 * @param sealedSecret the secret as the plugin stores it: encrypted, and of use to this plugin only
 * @param secret       the secret for typing it in where the QR code cannot be scanned; show it once, never store or log it
 * @param setupUri     the {@code otpauth://} text of the QR code, for a link on the phone itself; it holds the secret
 * @param qrSvg        the QR code as an {@code <svg>} element to put into the page as it is; it holds the secret
 * @since SPI 1.3.0
 */
public record CodeSetup(String sealedSecret, String secret, String setupUri, String qrSvg) {

    public CodeSetup {
        Objects.requireNonNull(sealedSecret, "sealedSecret");
        Objects.requireNonNull(secret, "secret");
        Objects.requireNonNull(setupUri, "setupUri");
        Objects.requireNonNull(qrSvg, "qrSvg");
    }

    /** Without the secret, so that a log line cannot give it away. */
    @Override
    public String toString() {
        return "CodeSetup[…]";
    }
}
