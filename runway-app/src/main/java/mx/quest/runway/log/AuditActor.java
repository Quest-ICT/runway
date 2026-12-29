package mx.quest.runway.log;

import java.util.Objects;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Who an audit line names, and what it adds about them. A service that writes its own audit lines takes one of these
 * from its caller, so a line written for an API token says which token, whose and from where, like every other line
 * of the admin API.
 *
 * @param name   the actor: a username, {@code api:<token-id>}, or {@code system}
 * @param suffix appended to the line's detail after a space; empty for a person, never {@code null}
 */
public record AuditActor(String name, String suffix) {

    public AuditActor {
        Objects.requireNonNull(name, "name");
        suffix = suffix == null ? "" : suffix;
    }

    /** The person signed in on this request, or {@code system} when nobody is. */
    public static AuditActor current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return new AuditActor(authentication != null ? authentication.getName() : "system", "");
    }

    /** {@code detail} with the suffix appended. */
    public String detail(String detail) {
        return suffix.isEmpty() ? detail : detail + " " + suffix;
    }
}
