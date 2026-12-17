package mx.quest.runway.api.token;

import java.util.List;
import mx.quest.runway.authz.TokenPrincipal;
import org.springframework.security.authentication.AbstractAuthenticationToken;

/**
 * The security context's authentication for an admin API call made with a token. It grants no authorities: what the
 * call may do is decided per operation by {@code AuthorizationService.tokenMayAccess}, never by a role.
 * Its name is the audit actor, {@code api:<token-id>}.
 */
public final class ApiTokenAuthentication extends AbstractAuthenticationToken {

    private final TokenPrincipal principal;
    private final String clientAddress;

    public ApiTokenAuthentication(TokenPrincipal principal, String clientAddress) {
        super(List.of());
        this.principal = principal;
        this.clientAddress = clientAddress;
        setAuthenticated(true);
    }

    @Override
    public TokenPrincipal getPrincipal() {
        return principal;
    }

    /** A token authentication carries no credential after verification. */
    @Override
    public Object getCredentials() {
        return null;
    }

    @Override
    public String getName() {
        return principal.auditActor();
    }

    /** The client address the call came from, for audit details. */
    public String clientAddress() {
        return clientAddress;
    }
}
