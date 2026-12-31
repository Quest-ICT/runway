package mx.quest.runway.sso;

import java.util.List;
import java.util.Objects;

import tools.jackson.databind.JsonNode;

/**
 * Who a provider proved is signing in: the claims of an ID token that passed {@link IdTokenVerifier}, and nothing else.
 * Only {@link #issuer} and {@link #subject} identify the person; the rest is what the provider says about them.
 */
public final class ProvenIdentity {

    private final String issuer;
    private final String subject;
    private final JsonNode claims;

    ProvenIdentity(String issuer, String subject, JsonNode claims) {
        this.issuer = Objects.requireNonNull(issuer, "issuer");
        this.subject = Objects.requireNonNull(subject, "subject");
        this.claims = Objects.requireNonNull(claims, "claims");
    }

    public String issuer() {
        return issuer;
    }

    public String subject() {
        return subject;
    }

    /** The person's name, or empty. */
    public String name() {
        return claim("name");
    }

    /** The name the person signs in with at the provider, or empty. */
    public String username() {
        return claim("preferred_username");
    }

    /** The name an account made for the person gets; empty when the provider gives none. */
    public String accountName() {
        return username().isEmpty() ? email() : username();
    }

    /** What to call the person where people read it, or empty. */
    public String shownAs() {
        String name = OidcException.oneLine(!username().isEmpty() ? username() : !email().isEmpty() ? email() : name());
        return name.strip();
    }

    /** The e-mail address the provider gives, or empty. Never a proof of who the person is. */
    public String email() {
        return claim("email");
    }

    /** Whether the provider says that the address is the person's. Some send this as text. */
    public boolean emailVerified() {
        JsonNode value = claims.get("email_verified");
        return value != null && (value.isBoolean() && value.booleanValue()
                || value.isString() && value.stringValue().equals("true"));
    }

    /** Whether claim {@code name} is {@code value}, or a list that holds it. Compared exactly. */
    public boolean has(String name, String value) {
        List<String> values = Json.texts(claims, name);
        return value != null && !value.isEmpty() && values.contains(value);
    }

    private String claim(String name) {
        String text = Json.text(claims, name);
        return text == null ? "" : text.strip();
    }

    @Override
    public String toString() {
        return "ProvenIdentity[issuer=" + issuer + ", subject=" + subject + "]";
    }
}
