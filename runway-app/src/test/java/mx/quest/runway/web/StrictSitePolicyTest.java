package mx.quest.runway.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import mx.quest.runway.platform.TestPlatformSettings;
import mx.quest.runway.security.CsrfExpiryAccessDeniedHandler;
import mx.quest.runway.site.MaintenanceSiteFilter;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.site.SiteContextFilter;
import mx.quest.runway.site.SiteCspService;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.web.csrf.MissingCsrfTokenException;

/** The strict policy of one site: enforced whatever the platform's mode, and the kernel's own pages keep their look. */
class StrictSitePolicyTest {

    @TempDir
    Path external;
    private final List<Object> published = new ArrayList<>();
    private SiteCspService sites;
    private RunwayCspProperties props;
    private StorageLayout layout;

    @BeforeEach
    void setUp() throws Exception {
        StorageProperties storage = new StorageProperties();
        storage.setExternal(external);
        layout = StorageLayout.from(storage);
        sites = new SiteCspService(layout, new YamlStore(), TestPlatformSettings.empty(), published::add);
        Files.createDirectories(layout.siteDir("acme"));
        sites.saveStrict("acme", true);
        props = new RunwayCspProperties();
        props.setExtraHosts(List.of("https://cdn.example.com"));
        props.setStyleSrc("'self' 'unsafe-inline' https://fonts.example.com");
        props.setFormAction("'self' https://pay.example.com");
    }

    private MockHttpServletResponse page(String site) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        request.setAttribute(SiteContextFilter.SITE_ID_ATTRIBUTE, site);
        MockHttpServletResponse response = new MockHttpServletResponse();
        new CspFilter(props, List.of("https://www.google.com"),
                new SiteCspPolicies(props, List.of("https://www.google.com"), sites))
                .doFilter(request, response, (rq, rs) -> {
                    rs.setContentType("text/html");
                    rs.getOutputStream().write(1);
                });
        return response;
    }

    @Test
    void itIsEnforcedWhereThePlatformOnlyReports() throws Exception {
        props.setMode(RunwayCspProperties.Mode.REPORT);
        MockHttpServletResponse strict = page("acme");
        String policy = strict.getHeader("Content-Security-Policy");
        assertTrue(policy.contains("script-src 'self';"), "no 'strict-dynamic', which allows other hosts: " + policy);
        assertNull(strict.getHeader("Content-Security-Policy-Report-Only"));
        for (String host : List.of("google", "cdn.example.com", "fonts.example.com", "unsafe")) {
            assertFalse(policy.contains(host), host + ": " + policy);
        }
        assertTrue(policy.contains("form-action 'self' https://pay.example.com"), "as the platform has it: " + policy);

        MockHttpServletResponse other = page("beta");
        assertNull(other.getHeader("Content-Security-Policy"));
        assertTrue(other.getHeader("Content-Security-Policy-Report-Only").contains("google"));
    }

    @Test
    void offMeansOffForEverySite() throws Exception {
        props.setMode(RunwayCspProperties.Mode.OFF);
        assertNull(page("acme").getHeader("Content-Security-Policy"));
    }

    @Test
    void thePagesTheKernelWritesCarryExactlyTheStylesThePolicyNames() throws Exception {
        String policy = page("acme").getHeader("Content-Security-Policy");

        Site site = new Site("acme", "Acme", List.of("acme.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE, true, "Back at 100%");
        SiteResolver resolver = new SiteResolver(new SiteStore(layout, new YamlStore()), TestPlatformSettings.empty());
        resolver.bind(site);
        MockHttpServletResponse maintenance = new MockHttpServletResponse();
        new MaintenanceSiteFilter(resolver).doFilter(new MockHttpServletRequest("GET", "/"), maintenance,
                (rq, rs) -> { });
        assertTrue(maintenance.getContentAsString().contains("Back at 100%"));

        MockHttpServletResponse expired = new MockHttpServletResponse();
        new CsrfExpiryAccessDeniedHandler("/login").handle(new MockHttpServletRequest("POST", "/x"), expired,
                new MissingCsrfTokenException("x"));

        for (MockHttpServletResponse response : List.of(maintenance, expired)) {
            Matcher style = Pattern.compile("<style>(.*?)</style>", Pattern.DOTALL)
                    .matcher(response.getContentAsString(StandardCharsets.UTF_8));
            assertTrue(style.find());
            assertTrue(policy.contains(KernelPageStyles.source(style.group(1))), "hash of: " + style.group(1));
        }
        assertEquals(3, KernelPageStyles.hashes().stream().distinct().count());
    }

    private boolean strictWith(String file) throws Exception {
        Files.writeString(layout.siteDir("acme").resolve("csp.yml"), file);
        sites.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.RESTORED)); // nothing remembered
        return sites.strict("acme");
    }

    @Test
    void onlyANoSwitchesItOff() throws Exception {
        for (String on : List.of("true", "True", "\"true\"", "yes", "\"yes\"", "on", "1", "ture")) {
            assertTrue(strictWith("hosts: [a]\nstrict: " + on + "\n"), on);
            assertEquals(List.of("a"), sites.chosen("acme"), on);
        }
        for (String off : List.of("false", "no", "off", "0", "null", "~", "", "\"no\"")) {
            assertFalse(strictWith("hosts: [a]\nstrict: " + off + "\n"), off);
        }
        assertFalse(strictWith("hosts: [a]\n"));
        assertFalse(strictWith("{}\n"));
    }

    @Test
    void anOddHostsListDoesNotCostThePolicy() throws Exception {
        assertTrue(strictWith("hosts: [null, a]\nstrict: true\n"));
        assertEquals(List.of("a"), sites.chosen("acme"));
        assertTrue(strictWith("hosts: a\nstrict: true\n"));
        assertEquals(List.of("a"), sites.chosen("acme"));
    }

    @Test
    void aFileThatIsNotYamlKeepsThePolicyTheSiteHad() throws Exception {
        assertTrue(strictWith("strict: true\nhosts: [a\n"), "at a start, the line itself counts");
        assertTrue(sites.unreadable("acme"));
        assertFalse(strictWith("strict: false\nhosts: [a\n"));
        assertFalse(strictWith("# strict: true\nhosts: [a\n"));

        assertTrue(strictWith("strict: true\n"));
        assertFalse(sites.unreadable("acme"));
        Files.writeString(layout.siteDir("acme").resolve("csp.yml"), "hosts: [a\n");
        sites.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED)); // a reload
        assertTrue(sites.strict("acme"), "as last read");

        sites.save("acme", List.of());
        assertTrue(sites.strict("acme"));
        assertFalse(sites.unreadable("acme"));
        try (var files = Files.list(layout.siteDir("acme"))) {
            assertTrue(files.anyMatch(f -> f.getFileName().toString().startsWith("csp.yml.malformed-")),
                    "the broken file is kept");
        }
    }

    @Test
    void aSaveTellsTheOtherNodes() {
        published.clear();
        sites.saveStrict("acme", false);
        assertEquals(List.of(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED)), published);
    }

    @Test
    void anEmptiedOrCommentedOutFileSwitchesItOff() throws Exception {
        for (String none : List.of("", "\n", "# strict: true\n", "---\n")) {
            Files.writeString(layout.siteDir("acme").resolve("csp.yml"), "strict: true\n");
            sites.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED));
            assertTrue(sites.strict("acme"));
            Files.writeString(layout.siteDir("acme").resolve("csp.yml"), none);
            sites.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED));
            assertFalse(sites.strict("acme"), none);
            assertFalse(sites.unreadable("acme"), none);
        }
    }

    @Test
    void aBrokenFileIsReadLineByLineWhateverItsEncodingOrSize() throws Exception {
        for (String on : List.of("strict : true", "  strict: true", "\"strict\": yes", "strict: true # sí", "\uFEFFstrict: true")) {
            assertTrue(strictWith(on + "\nhosts: [a\n"), on);
        }
        assertFalse(strictWith("strict: \"false\" # x\nhosts: [a\n"));
        Files.write(layout.siteDir("acme").resolve("csp.yml"),
                "# pol\u00edtica\nstrict: true\n".getBytes(StandardCharsets.ISO_8859_1));
        sites.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.RESTORED));
        assertTrue(sites.strict("acme"));

        org.junit.jupiter.api.Assertions.assertTimeout(java.time.Duration.ofSeconds(2),
                () -> strictWith("strict:" + " ".repeat(1_000_000) + "\nhosts: [a\n"));
    }
}
