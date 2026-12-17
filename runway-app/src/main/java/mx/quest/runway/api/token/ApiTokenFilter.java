package mx.quest.runway.api.token;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.function.Predicate;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.ApiProblems;
import mx.quest.runway.authz.AuthzStoreIntegrity;
import mx.quest.runway.authz.TokenPrincipal;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.web.ClientIp;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates admin API calls by their bearer token. Runs inside the API chain,
 * before authorization.
 *
 * <ol>
 *   <li><b>Host rule.</b> A platform call ({@code /__api/v1/app/…}) on the public listener is answered only on a host
 *       the operator console answers on; elsewhere it is {@code 404 not-found}, before any token is looked at, so the
 *       platform API is not advertised on a site's host. The loopback listener has no host rule.</li>
 *   <li><b>No header, no context.</b> Without an {@code Authorization} header the chain's entry point answers
 *       {@code 401 auth.required}. Any other scheme than {@code Bearer} is {@code 401 auth.invalid-token}.</li>
 *   <li><b>The token.</b> {@link ApiTokenVerifier} checks it; its refusals are written as problem documents.</li>
 *   <li><b>Realm and site.</b> A platform token works only on platform paths, a site token only under its own site's
 *       path: {@code 403 auth.wrong-realm} otherwise.</li>
 *   <li><b>The site's state.</b> A site token is refused while its site is suspended or quarantined
 *       ({@code 503 site.suspended}, {@code 503 site.quarantined}); repair is a platform call, as in the console.</li>
 * </ol>
 * On success the security context holds an {@link ApiTokenAuthentication}. No Spring Security authentication event
 * is published, so API traffic never touches the console's login lockout or its login audit lines.
 */
public final class ApiTokenFilter extends OncePerRequestFilter {

    private final ApiTokenVerifier verifier;
    private final SiteResolver sites;
    private final AuthzStoreIntegrity integrity;
    private final Predicate<String> consoleHost;

    /**
     * @param consoleHost whether the operator console may answer on a host (the request's server name), the rule
     *                    platform calls on the public listener follow
     */
    public ApiTokenFilter(ApiTokenVerifier verifier, SiteResolver sites, AuthzStoreIntegrity integrity,
                          Predicate<String> consoleHost) {
        this.verifier = verifier;
        this.sites = sites;
        this.integrity = integrity;
        this.consoleHost = consoleHost;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = RequestPaths.normalized(request);
        boolean onListener = ApiListener.arrivedOn(request);
        if (!onListener && ApiPaths.isPlatform(path) && !consoleHost.test(request.getServerName())) {
            ApiProblems.write(response, ApiProblem.of(HttpStatus.NOT_FOUND, "not-found",
                    "Nothing is served at this path on this host.", path));
            return;
        }
        String header = request.getHeader("Authorization");
        if (header == null || header.isBlank()) {
            chain.doFilter(request, response);
            return;
        }
        try {
            if (!header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "auth.invalid-token",
                        "Send the API token as 'Authorization: Bearer rwt_…'.");
            }
            TokenPrincipal principal = verifier.verify(new ApiTokenVerifier.Call(header.substring(7).trim(),
                    ClientIp.of(request), onListener, request.isSecure()));
            checkRealmAndSite(principal, path);
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new ApiTokenAuthentication(principal, ClientIp.of(request)));
            SecurityContextHolder.setContext(context);
        } catch (ApiException refused) {
            if (refused.status() == HttpStatus.UNAUTHORIZED) {
                response.setHeader("WWW-Authenticate", "Bearer realm=\"runway\", error=\"invalid_token\"");
            }
            ApiProblems.write(response, refused.toProblem(path));
            return;
        }
        chain.doFilter(request, response);
    }

    private void checkRealmAndSite(TokenPrincipal principal, String path) {
        if (principal.realm() == Realm.APPLICATION) {
            if (!ApiPaths.isPlatform(path)) {
                throw new ApiException(HttpStatus.FORBIDDEN, "auth.wrong-realm",
                        "This is a platform token; it works only under " + ApiPaths.APP + ".");
            }
            return;
        }
        String own = principal.siteId();
        if (!ApiPaths.siteId(path).map(own::equals).orElse(false)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "auth.wrong-realm", "This is a token of the site '" + own
                    + "'; it works only under " + ApiPaths.SITES + "/" + own + ".");
        }
        Site site = sites.current().orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "site.not-found",
                "The site '" + own + "' no longer exists."));
        if (site.suspended()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "site.suspended",
                    "The site '" + own + "' is suspended. A platform administrator can resume it.");
        }
        if (integrity.isQuarantined(site.id())) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "site.quarantined",
                    "The site '" + own + "' is quarantined: its role or grant files failed the integrity check. "
                            + "A platform administrator must repair them.");
        }
    }
}
