package mx.quest.runway.spi.model;

import java.util.Objects;

/**
 * An identity provider that {@link mx.quest.runway.spi.service.ExternalSignIn} offers a site's plugins.
 *
 * @param id   the id to pass back; it stays the same when the operator renames the provider
 * @param name the name for a button, plain text to be escaped
 * @since SPI 1.3.0
 */
public record SignInProvider(String id, String name) {
    public SignInProvider {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
    }
}
