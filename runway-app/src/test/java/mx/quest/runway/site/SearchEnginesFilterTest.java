package mx.quest.runway.site;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * {@link SearchEnginesFilter}: nothing at all for a visible site; for a hidden one the pinned {@code X-Robots-Tag} on
 * every response (an inner layer can neither change nor remove it, a reset puts it back, an error page carries it),
 * the disallow-all robots.txt for any method, and 404 for the discovery files.
 */
class SearchEnginesFilterTest {

    private static final Site VISIBLE = new Site("alpha", "Alpha", List.of("alpha.test"), Locale.ENGLISH,
            List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE);
    private static final Site HIDDEN = VISIBLE.withSearchEngines(SearchEngines.HIDDEN);

    @Test
    void aVisibleSiteIsLeftExactlyAsItWas() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean reached = new AtomicBoolean();
        filter(VISIBLE).doFilter(get("/robots.txt"), response, (req, res) -> {
            reached.set(true);
            ((HttpServletResponse) res).setHeader("X-Robots-Tag", "index");
        });
        assertThat(reached).isTrue();
        assertThat(response.getHeader("X-Robots-Tag")).isEqualTo("index");
    }

    @Test
    void noBoundSitePassesThrough() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter(null).doFilter(get("/sitemap.xml"), response, chain);
        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getHeader("X-Robots-Tag")).isNull();
    }

    @Test
    void everyResponseOfAHiddenSiteCarriesTheHeaderAndNothingInnerChangesIt() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter(HIDDEN).doFilter(get("/about"), response, (req, res) -> {
            HttpServletResponse inner = (HttpServletResponse) res;
            inner.setHeader("X-Robots-Tag", "index, follow");
            inner.addHeader("x-robots-tag", "all");
            inner.setHeader("X-Robots-Tag", null);
            inner.setHeader("Cache-Control", "no-store");   // other headers are untouched
            inner.setStatus(200);
        });
        assertThat(response.getHeaders("X-Robots-Tag")).containsExactly("noindex, nofollow");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }

    @Test
    void aResetPutsTheHeaderBack() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter(HIDDEN).doFilter(get("/page"), response, (req, res) -> res.reset());
        assertThat(response.getHeader("X-Robots-Tag")).isEqualTo("noindex, nofollow");
    }

    @Test
    void noHeaderMethodChangesTheHeader() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter(HIDDEN).doFilter(get("/page"), response, (req, res) -> {
            HttpServletResponse http = (HttpServletResponse) res;
            http.setHeader("x-robots-tag", "index");
            http.addHeader("X-Robots-Tag", "index");
            http.setIntHeader("X-Robots-Tag", 1);
            http.addIntHeader("x-robots-tag", 2);
            http.setDateHeader("X-ROBOTS-TAG", 3);
            http.addDateHeader("X-Robots-Tag", 4);
            http.setIntHeader("X-Count", 1);
            http.addIntHeader("X-Count", 2);
            http.setDateHeader("X-When", 0);
            http.addDateHeader("X-When", 0);
        });
        assertThat(response.getHeaders("X-Robots-Tag")).containsExactly("noindex, nofollow");
        assertThat(response.getHeaders("X-Count")).as("other headers pass").containsExactly("1", "2");
        assertThat(response.getHeaders("X-When")).hasSize(2);
    }

    @Test
    void anErrorDispatchAfterTheBindingEndedStillFindsTheSite() throws Exception {
        SiteResolver resolver = mock(SiteResolver.class);
        when(resolver.current()).thenReturn(Optional.empty());
        when(resolver.byId("alpha")).thenReturn(Optional.of(HIDDEN));
        MockHttpServletRequest error = get("/error");
        error.setDispatcherType(DispatcherType.ERROR);
        error.setAttribute(SiteContextFilter.SITE_ID_ATTRIBUTE, "alpha");
        MockHttpServletResponse response = new MockHttpServletResponse();
        new SearchEnginesFilter(resolver).doFilter(error, response, new MockFilterChain());
        assertThat(response.getHeader("X-Robots-Tag")).isEqualTo("noindex, nofollow");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "OPTIONS"})
    void robotsTxtDisallowsEverythingForAnyMethodAheadOfAnyoneElse(String method) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/robots.txt");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter(HIDDEN).doFilter(request, response, chain);
        assertThat(chain.getRequest()).as("the plugin's robots.txt never runs").isNull();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/plain");
        assertThat(response.getContentAsString()).isEqualTo("User-agent: *\nDisallow: /\n");
        assertThat(response.getHeader("X-Robots-Tag")).isEqualTo("noindex, nofollow");
    }

    @Test
    void aHeadOfRobotsTxtHasTheLengthButNoBody() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter(HIDDEN).doFilter(new MockHttpServletRequest("HEAD", "/robots.txt"), response, new MockFilterChain());
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentLength()).isEqualTo("User-agent: *\nDisallow: /\n".length());
        assertThat(response.getContentAsByteArray()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/sitemap.xml", "/sitemap-1.xml", "/sitemap-21.xml", "/sitemap_index.xml", "/llms.txt",
            "/indexnow-key.txt"})
    void theDiscoveryFilesAnswer404(String path) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter(HIDDEN).doFilter(get(path), response, chain);
        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getHeader("X-Robots-Tag")).isEqualTo("noindex, nofollow");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/docs/sitemap.xml", "/llms.txt.bak", "/robots.txt/x", "/my-sitemap.xml"})
    void otherPathsReachTheSiteWithTheHeader(String path) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter(HIDDEN).doFilter(get(path), response, chain);
        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getHeader("X-Robots-Tag")).isEqualTo("noindex, nofollow");
    }

    @Test
    void theSettingParsesStrictlyAndAnUnknownStoredValueHides() {
        assertThat(SearchEngines.parseStrict("hidden")).contains(SearchEngines.HIDDEN);
        assertThat(SearchEngines.parseStrict(" Visible ")).contains(SearchEngines.VISIBLE);
        assertThat(SearchEngines.parseStrict("hiden")).isEmpty();
        assertThat(SearchEngines.fromKey(null)).isEqualTo(SearchEngines.VISIBLE);
        assertThat(SearchEngines.fromKey("")).isEqualTo(SearchEngines.VISIBLE);
        assertThat(SearchEngines.fromKey("hiden")).as("a typo never publishes a hidden site")
                .isEqualTo(SearchEngines.HIDDEN);
        assertThat(VISIBLE.searchEngines()).isEqualTo(SearchEngines.VISIBLE);
        assertThat(HIDDEN.withStatus(SiteStatus.SUSPENDED).withMaintenance(true, "x").withHosts(List.of())
                .withBaseUrl(null).withConfig("N", Locale.ENGLISH, List.of(Locale.ENGLISH))
                .withEditorial(EditorialLevel.REVIEWED).searchEngines())
                .as("every copy keeps the setting").isEqualTo(SearchEngines.HIDDEN);
    }

    private static SearchEnginesFilter filter(Site site) {
        SiteResolver resolver = mock(SiteResolver.class);
        when(resolver.current()).thenReturn(Optional.ofNullable(site));
        return new SearchEnginesFilter(resolver);
    }

    private static MockHttpServletRequest get(String path) {
        return new MockHttpServletRequest("GET", path);
    }
}
