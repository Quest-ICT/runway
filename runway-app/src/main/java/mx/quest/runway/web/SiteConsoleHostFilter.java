package mx.quest.runway.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.icon.SiteIcon;
import mx.quest.runway.site.SearchEnginesFilter;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteBaseUrl;
import mx.quest.runway.site.SiteContextFilter;
import mx.quest.runway.site.SiteHosts;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.site.SiteViews;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Keeps a site's consoles and its public pages on different origins: for a site that has a console address
 * ({@link Site#consoleUrl}), and for the default site while it has script hosts, on the names nobody lists. Any other
 * request is untouched.
 *
 * <h2>Why</h2>
 * A script on a public page shares the origin of {@code /__admin} and can act as any site manager signed in there in
 * the same browser. Only a different origin prevents it, so once a console address is set, neither side may answer on
 * the other's: the console not on a public host, and no page of the site on the console host. The platform console has
 * the same problem on a name no site lists (the server's address), which shows the default site's pages: once the
 * operator gives that site third-party scripts, only the consoles answer there ({@code SiteScriptHosts.keepsPagesOff}).
 *
 * <h2>The rule</h2>
 * <ul>
 *   <li><b>Any host but the console's</b> (a public host, or a name that reaches the site only because it is the
 *       default one): the console's pages ({@link TenantConsolePaths#isConsolePage}) get the 404 an unknown page
 *       gets there, as {@link ConsoleHostFilter} refuses the platform console.</li>
 *   <li><b>The console host</b>: the console and the kernel's own paths work; so do the plugin routes a console screen
 *       posts to (a write that needs the console's CSRF token, such as "rebuild the index"); {@code /} leads to the
 *       console; the site's {@code /static/} files and icons are served for the page preview and the Icons screen, but
 *       sandboxed, so an uploaded HTML file opened there cannot run as the console. Nothing on it is for search
 *       engines.</li>
 *   <li><b>A name with only the consoles</b>: as the console host, with nothing at {@code /}.</li>
 *   <li><b>Anything else on those two</b> is a 404, except when a person's browser is going there: a console screen may
 *       link to a public address without naming the host, as published plugins do ({@code /sitemap.xml}), so a
 *       navigation is sent to the same path on the site's public address. That address comes from the site's record,
 *       never from the request, so nobody can choose where it leads. A script's or an image's request gets the 404: an
 *       answer from another origin would be no use to it.</li>
 * </ul>
 * The admin API is exempt: it names its site in the path and carries a token, never a session.
 *
 * <h2>Placement</h2>
 * {@link FilterOrder#CORE_SITE_CONSOLE_HOST}: inner of the site binding it reads, outer of the security chains, so a
 * refused sign-in page never touches a session.
 */
public class SiteConsoleHostFilter extends OncePerRequestFilter {

    /** Set on a request to a name where only the consoles answer ({@code SiteScriptHosts.keepsPagesOff}). */
    public static final String NO_PAGES_ATTRIBUTE = "runway.noPagesHost";

    private static final String STATIC_PREFIX = "/static";
    private static final String HOME = "/";

    private final SiteResolver resolver;
    private final BiPredicate<String, String> operatorRoute;
    private final BiPredicate<String, String> publicRoute;
    private final Predicate<String> noPages;

    /** Without a plugin's public routes under {@code /__}, and with the pages answering on every name. */
    public SiteConsoleHostFilter(SiteResolver resolver, BiPredicate<String, String> operatorRoute) {
        this(resolver, operatorRoute, (method, path) -> false, serverName -> false);
    }

    /**
     * @param resolver      the bound site
     * @param operatorRoute whether a method and path are a plugin route its console screens post to
     * @param publicRoute   whether a method and path are any other plugin route: never the kernel's, even under
     *                      {@code /__}
     * @param noPages       whether only the consoles answer on a host name
     */
    public SiteConsoleHostFilter(SiteResolver resolver, BiPredicate<String, String> operatorRoute,
                                 BiPredicate<String, String> publicRoute, Predicate<String> noPages) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.operatorRoute = Objects.requireNonNull(operatorRoute, "operatorRoute");
        this.publicRoute = Objects.requireNonNull(publicRoute, "publicRoute");
        this.noPages = Objects.requireNonNull(noPages, "noPages");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Site site = resolver.current().orElse(null);
        // The path the dispatcher uses decides the API's exemption; the other spelling alone would exempt a page.
        if (site == null || ApiPaths.isApi(RequestPaths.normalized(request))) {
            chain.doFilter(request, response);
            return;
        }
        boolean consoleHost = request.getAttribute(SiteContextFilter.CONSOLE_HOST_ATTRIBUTE) != null;
        boolean onlyConsoles = consoleHost || noPages.test(request.getServerName());
        if (onlyConsoles && !consoleHost) {
            request.setAttribute(NO_PAGES_ATTRIBUTE, Boolean.TRUE);
        }
        // Protective, so any spelling of a console path counts (the same three ConsoleHostFilter looks at).
        if (site.separateConsole() && !consoleHost && anySpelling(request, TenantConsolePaths::isConsolePage)) {
            request.setAttribute(ConsoleHostFilter.REFUSED_ATTRIBUTE, Boolean.TRUE);
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        if (!onlyConsoles) {
            chain.doFilter(request, response);
            return;
        }
        Predicate<String> kernel = path -> kernelPath(path) && !publicRoute.test(request.getMethod(), path);
        response.setHeader(SearchEnginesFilter.HEADER, SearchEnginesFilter.VALUE);
        if (consoleHost && everySpelling(request, HOME::equals)) {
            response.setHeader("Cache-Control", "no-store");
            response.sendRedirect(request.getContextPath() + TenantConsolePaths.ADMIN_PREFIX);
        } else if (everySpelling(request, "/robots.txt"::equals)) {
            SearchEnginesFilter.writeDisallowAll(request, response);
        } else if (everySpelling(request, kernel)
                || everySpelling(request, path -> operatorRoute.test(request.getMethod(), path))) {
            chain.doFilter(request, response);
        } else if (everySpelling(request, SiteConsoleHostFilter::isSiteFile)) {
            // As a script, style or image inside another document a file is under that document's policy, so the
            // preview still loads it; opened by itself it runs nothing. CspFilter leaves a policy set here alone.
            response.setHeader("Content-Security-Policy", "sandbox");
            chain.doFilter(request, response);
        } else {
            String elsewhere = navigates(request) && !anySpelling(request, kernel) ? publicAddress(site, request) : null;
            if (elsewhere == null) {
                response.sendError(HttpServletResponse.SC_NOT_FOUND);
            } else {
                response.setHeader("Cache-Control", "no-store");
                response.sendRedirect(elsewhere);
            }
        }
    }

    /** Whether a person's browser is opening the address, as it says itself; a page's script cannot send this header. */
    private static boolean navigates(HttpServletRequest request) {
        return "GET".equals(request.getMethod()) && "navigate".equals(request.getHeader("Sec-Fetch-Mode"));
    }

    /**
     * The address asked for, on the site's own public origin; {@code null} when the site's record names none, or only
     * the host this request came in on.
     */
    private static String publicAddress(Site site, HttpServletRequest request) {
        String origin;
        try {
            origin = SiteBaseUrl.normalize(SiteViews.toView(site).baseUrl());
        } catch (IllegalArgumentException unusable) {
            return null;
        }
        if (origin == null
                || SiteHosts.key(URI.create(origin).getHost()).equals(SiteHosts.key(request.getServerName()))) {
            return null;
        }
        String query = request.getQueryString();
        return origin + request.getRequestURI() + (query == null ? "" : "?" + query);
    }

    /** Whether {@code request} came in on an address where nothing of a site may be shown. */
    static boolean onlyConsolesAnswer(HttpServletRequest request) {
        return request.getAttribute(SiteContextFilter.CONSOLE_HOST_ATTRIBUTE) != null
                || request.getAttribute(NO_PAGES_ATTRIBUTE) != null;
    }

    /** The kernel's own surface: both consoles (the platform's was judged by {@link ConsoleHostFilter}) and {@code /__…}. */
    private static boolean kernelPath(String path) {
        return path != null
                && (TenantConsolePaths.isConsolePage(path) || AppRealmPaths.isAppRealm(path) || path.startsWith("/__"));
    }

    /** Whether the decoded {@code path} is one of the site's static files or icons, served sandboxed here. */
    public static boolean isSiteFile(String path) {
        return AppRealmPaths.inNamespace(path, STATIC_PREFIX) || SiteIcon.fromUrl(path).isPresent();
    }

    /** An exemption holds only when the path the dispatcher uses and the one the client sent, decoded, both pass. */
    private static boolean everySpelling(HttpServletRequest request, Predicate<String> test) {
        String sent = RequestPaths.decode(RequestPaths.raw(request));
        return test.test(RequestPaths.normalized(request)) && sent != null && test.test(sent);
    }

    /** A refusal holds when any spelling of the path matches. */
    private static boolean anySpelling(HttpServletRequest request, Predicate<String> test) {
        return RequestPaths.eitherMatches(request, test) || test.test(RequestPaths.decode(RequestPaths.raw(request)));
    }
}
