package mx.quest.runway.api;

import java.util.Arrays;
import java.util.stream.Collectors;
import mx.quest.runway.authz.AuthorizationService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.api.token.ApiTokenAuthentication;
import mx.quest.runway.authz.TokenPrincipal;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.spi.model.Realm;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/**
 * The permission checks API adapters make before calling an operation, in one place: who is calling, and whether
 * they hold one of the keys the call needs, right now, bounded by their issuer
 * ({@link AuthorizationService#tokenMayAccess}). Refusals are {@code 403 auth.forbidden} naming the keys, so an
 * agent knows which token to ask for.
 */
@Component
public class ApiAccess {

    private final AuthorizationService authorization;

    public ApiAccess(AuthorizationService authorization) {
        this.authorization = authorization;
    }

    /** The calling token. The chain admits no other caller on {@code /__api}, so absence is a fault. */
    public static TokenPrincipal caller(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof TokenPrincipal principal) {
            return principal;
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "auth.required", "This call needs an API token.");
    }

    /**
     * The calling token as an operation's {@link Caller}, with the client address its audit lines name. The chain
     * admits no other caller on {@code /__api}, so absence is a fault.
     */
    public static Caller.Token operationCaller(Authentication authentication) {
        if (authentication instanceof ApiTokenAuthentication token) {
            return Caller.token(token.getPrincipal(), token.clientAddress());
        }
        return Caller.token(caller(authentication), null);
    }

    /** Whether the caller holds {@code permission} for its own site (or the platform). */
    public boolean may(TokenPrincipal caller, Permission permission) {
        String tenancy = caller.realm() == Realm.TENANT ? caller.siteId() : null;
        return authorization.tokenMayAccess(caller, permission, tenancy);
    }

    /** Refuses unless the caller holds at least one of {@code anyOf}. */
    public void requireAny(TokenPrincipal caller, Permission... anyOf) {
        for (Permission permission : anyOf) {
            if (may(caller, permission)) {
                return;
            }
        }
        String keys = Arrays.stream(anyOf).map(Permission::key).collect(Collectors.joining(" or "));
        throw new ApiException(HttpStatus.FORBIDDEN, "auth.forbidden", "This call needs the permission " + keys
                + ", held by the token and, at the moment of the call, by the person who issued it.");
    }
}
