package mx.quest.runway.site;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import java.util.function.BiFunction;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.web.RequestPaths;
import mx.quest.runway.web.SiteScripts;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Resolves the request's host to a site and binds it for the duration of the request, then clears
 * the binding. Runs early — in the TENANT band, before any security chain — so every downstream
 * decision can read {@link SiteResolver#current()}. A request whose host matches no site (an
 * application-realm host, or an unconfigured server) simply proceeds with no site bound.
 *
 * <p>Admin API requests ({@code /__api/**}) are the exception: their site comes from the path, never the Host.
 */
public class SiteContextFilter extends OncePerRequestFilter {

    private final SiteResolver resolver;
    private final BiFunction<Site, String, SiteScripts> scripts;

    /** The request attribute holding the id of the site that answered the request. */
    public static final String SITE_ID_ATTRIBUTE = "runway.siteId";

    /** Set on a request that came in on a site's console address ({@link SiteResolver#isConsoleHost}). */
    public static final String CONSOLE_HOST_ATTRIBUTE = "runway.consoleHost";

    /** Binds the site only: no script hosts. */
    public SiteContextFilter(SiteResolver resolver) {
        this(resolver, (site, serverName) -> SiteScripts.NONE);
    }

    /** @param scripts the third-party scripts that apply to a site on a host name ({@link SiteScriptHosts#on}) */
    public SiteContextFilter(SiteResolver resolver, BiFunction<Site, String, SiteScripts> scripts) {
        this.resolver = resolver;
        this.scripts = scripts;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Optional<Site> site;
        // Before the API is told apart: the mark says which host this is, whatever the path turns out to be, and an
        // error page asks it.
        if (resolver.isConsoleHost(request.getServerName())) {
            request.setAttribute(CONSOLE_HOST_ATTRIBUTE, Boolean.TRUE);
        }
        if (RequestPaths.eitherMatches(request, ApiPaths::isApi)) {
            // The admin API names its site in the path (/__api/v1/sites/{id}/…) and never takes it from the Host:
            // a platform call binds no site, so the default site cannot leak into platform code, and a site call
            // binds exactly the named one or none (the API then answers 404 site.not-found). Bound from the decoded
            // path, the one Spring routes on; "either spelling is the API" withholds the Host binding.
            site = ApiPaths.siteId(RequestPaths.normalized(request)).flatMap(resolver::byId);
        } else {
            site = resolver.resolve(request.getServerName());
            SiteScripts applying = site.map(s -> scripts.apply(s, request.getServerName())).orElse(SiteScripts.NONE);
            if (!applying.isEmpty()) {
                request.setAttribute(SiteScripts.ATTRIBUTE, applying);
            }
        }
        site.ifPresent(found -> {
            resolver.bind(found);
            // Kept on the request too: the thread binding ends with the chain, but an egress filter that stamps a
            // header at the very end (the CSP filter, on a 304) still needs to know which site answered.
            request.setAttribute(SITE_ID_ATTRIBUTE, found.id());
        });
        try {
            chain.doFilter(request, response);
        } finally {
            resolver.clear();
        }
    }
}
