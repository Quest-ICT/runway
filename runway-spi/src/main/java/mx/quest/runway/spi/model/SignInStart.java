package mx.quest.runway.spi.model;

import java.util.Objects;

/**
 * How to begin a sign-in through a provider ({@link mx.quest.runway.spi.service.ExternalSignIn#begin}).
 *
 * @param address     where to send the browser, as a redirect from a {@code GET}
 * @param sealedState what to keep in that same browser until it comes back: encrypted, for this plugin and site, of use for
 *                    ten minutes. Over https in a cookie named {@code __Host-…}, encoded; see
 *                    {@link mx.quest.runway.spi.service.ExternalSignIn}
 * @since SPI 1.3.0
 */
public record SignInStart(String address, String sealedState) {
    public SignInStart {
        Objects.requireNonNull(address, "address");
        Objects.requireNonNull(sealedState, "sealedState");
    }
}
