package mx.quest.runway.spi.model;

import java.util.Objects;

/**
 * Who an identity provider proved is signing in. <b>Recognize a person by {@link #issuer} and {@link #subject} together, and
 * by nothing else</b>: names and addresses change hands, and a provider may pass on an address nobody checked. Every text is
 * the provider's, often typed by the person: escape it wherever it is shown.
 *
 * @param issuer        the provider's own name for itself
 * @param subject       the person's id there, never given to somebody else. It stays the same for one application at the
 *                      provider; some providers (Microsoft Entra) give another one per client id, so that a new client id
 *                      makes everybody unknown
 * @param name          the person's name, or empty
 * @param username      the name they sign in with at the provider, or empty
 * @param email         their e-mail address as the provider has it, or empty
 * @param emailVerified whether the provider says that the address is theirs
 * @since SPI 1.3.0
 */
public record ExternalIdentity(String issuer, String subject, String name, String username, String email,
                               boolean emailVerified) {
    public ExternalIdentity {
        Objects.requireNonNull(issuer, "issuer");
        Objects.requireNonNull(subject, "subject");
        name = name == null ? "" : name;
        username = username == null ? "" : username;
        email = email == null ? "" : email;
    }
}
