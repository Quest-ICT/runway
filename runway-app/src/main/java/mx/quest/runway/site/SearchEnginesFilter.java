package mx.quest.runway.site;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import mx.quest.runway.web.RequestPaths;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Keeps a site that is {@linkplain SearchEngines#HIDDEN hidden from search engines} out of their indexes. For a site
 * that is not hidden it does nothing at all.
 *
 * <p>On a hidden site:
 * <ul>
 *   <li><b>Every response</b> carries {@code X-Robots-Tag: noindex, nofollow}, whoever answers it: a page, a document,
 *       an image, an error page, a maintenance {@code 503}. The header is <em>set</em>, not added, and nothing inner
 *       may change or remove it: a plugin or a page that sets its own {@code X-Robots-Tag} (an {@code index} hint,
 *       say) is ignored, because a hidden site must not be indexable by any route.</li>
 *   <li>{@code /robots.txt} answers {@code User-agent: *} / {@code Disallow: /} for any method, ahead of whatever
 *       would serve it otherwise (the discoverability plugin's own file never runs).</li>
 *   <li>The discovery files answer {@code 404}: the sitemap and its shards ({@code /sitemap*.xml}),
 *       {@code /llms.txt}, and the IndexNow key file ({@code /indexnow-key.txt}). Without the key file an engine
 *       rejects any IndexNow submission made for the site, so a plugin that still pings one gets nowhere.</li>
 * </ul>
 *
 * <p><b>What it does not do.</b> The pages stay reachable to anyone with the address; this is a request to
 * search engines, which well-behaved ones honour, not access control. And under RFC 9309 a crawler that obeys the
 * {@code Disallow} never fetches a page, so never sees its {@code noindex}: a page already indexed, or linked from
 * elsewhere, can linger in results as a bare address until the engine drops it. The administration manual says so.
 *
 * <p><b>Placement.</b> {@code FilterOrder.CORE_SEARCH_ENGINES}: inner of site binding (it reads the bound site) and
 * of the suspension gate (a suspended site answers {@code 503} to everything, robots.txt included, which crawlers
 * treat as "come back later"); outer of maintenance, the bandwidth limit and the security chain, so a maintenance
 * {@code 503} carries the header and {@code robots.txt} is still answered during maintenance; and far outer of the
 * endpoint dispatcher where plugins serve {@code robots.txt} and the sitemap. It also runs on the error dispatch,
 * so an error page rendered after {@code sendError} carries the header too.
 */
public class SearchEnginesFilter extends OncePerRequestFilter {

    /** The header and value every response of a hidden site carries. */
    public static final String HEADER = "X-Robots-Tag";
    public static final String VALUE = "noindex, nofollow";

    /** The robots.txt a hidden site serves. */
    static final String ROBOTS = "User-agent: *\nDisallow: /\n";

    /** The discovery files a hidden site does not serve: the sitemap and its shards, llms.txt, the IndexNow key. */
    private static final Pattern WITHHELD = Pattern.compile("/sitemap[^/]*\\.xml|/llms\\.txt|/indexnow-key\\.txt");

    private final SiteResolver resolver;

    public SearchEnginesFilter(SiteResolver resolver) {
        this.resolver = resolver;
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;   // the error page rendered after sendError is a response of the site too
    }

    @Override
    protected void doFilterNestedErrorDispatch(HttpServletRequest request, HttpServletResponse response,
                                               FilterChain chain) throws ServletException, IOException {
        doFilterInternal(request, response, chain);   // an error page rendered inside the request: pin it too
    }

    /**
     * The site the request is for: the one bound by site binding, or on an error dispatch (which runs after the
     * binding has ended) the one it recorded on the request.
     */
    private Site site(HttpServletRequest request) {
        return resolver.current().or(() -> request.getAttribute(SiteContextFilter.SITE_ID_ATTRIBUTE)
                instanceof String id ? resolver.byId(id) : java.util.Optional.empty()).orElse(null);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Site site = site(request);
        if (site == null || !site.hiddenFromSearchEngines()) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader(HEADER, VALUE);
        String path = RequestPaths.normalized(request);
        if ("/robots.txt".equals(path)) {
            writeDisallowAll(request, response);
            return;
        }
        if (WITHHELD.matcher(path).matches()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            response.setContentType("text/plain;charset=UTF-8");
            response.setHeader("Cache-Control", "max-age=300");
            byte[] body = "Not found\n".getBytes(StandardCharsets.UTF_8);
            response.setContentLength(body.length);
            if (!"HEAD".equalsIgnoreCase(request.getMethod())) {
                response.getOutputStream().write(body);
            }
            return;
        }
        chain.doFilter(request, new PinnedRobotsHeader(response));
    }

    /** Answers with the robots.txt that disallows everything. */
    public static void writeDisallowAll(HttpServletRequest request, HttpServletResponse response) throws IOException {
        byte[] body = ROBOTS.getBytes(StandardCharsets.UTF_8);
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/plain;charset=UTF-8");
        // Short-lived, so a CDN in front stops serving the old file soon after the site is made visible again.
        response.setHeader("Cache-Control", "max-age=300");
        response.setContentLength(body.length);
        if (!"HEAD".equalsIgnoreCase(request.getMethod())) {
            response.getOutputStream().write(body);
        }
    }

    /**
     * A response on which {@code X-Robots-Tag} stays {@value #VALUE}: setting or adding the header is ignored, and a
     * {@code reset()} puts it back.
     */
    static final class PinnedRobotsHeader extends HttpServletResponseWrapper {

        PinnedRobotsHeader(HttpServletResponse response) {
            super(response);
        }

        @Override
        public void setHeader(String name, String value) {
            if (!HEADER.equalsIgnoreCase(name)) {
                super.setHeader(name, value);
            }
        }

        @Override
        public void addHeader(String name, String value) {
            if (!HEADER.equalsIgnoreCase(name)) {
                super.addHeader(name, value);
            }
        }

        @Override
        public void setIntHeader(String name, int value) {
            if (!HEADER.equalsIgnoreCase(name)) {
                super.setIntHeader(name, value);
            }
        }

        @Override
        public void addIntHeader(String name, int value) {
            if (!HEADER.equalsIgnoreCase(name)) {
                super.addIntHeader(name, value);
            }
        }

        @Override
        public void setDateHeader(String name, long date) {
            if (!HEADER.equalsIgnoreCase(name)) {
                super.setDateHeader(name, date);
            }
        }

        @Override
        public void addDateHeader(String name, long date) {
            if (!HEADER.equalsIgnoreCase(name)) {
                super.addDateHeader(name, date);
            }
        }

        @Override
        public void reset() {
            super.reset();
            super.setHeader(HEADER, VALUE);
        }
    }
}
