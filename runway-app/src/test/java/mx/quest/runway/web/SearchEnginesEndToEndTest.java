package mx.quest.runway.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.SearchEngines;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteLifecycleService;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.EndpointContributor;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.spi.model.Route;
import mx.quest.runway.spi.model.RouteRequest;
import mx.quest.runway.spi.model.RouteResponse;
import mx.quest.runway.spi.model.SurfacePosture;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * A site hidden from search engines, end to end: what a visitor (and a crawler) gets on its host — the pinned header
 * on pages, error pages and the maintenance page, the disallow-all robots.txt, the withheld discovery files — and
 * nothing of it on a visible site; then setting it through the admin API, platform and site, with its permission, its
 * validation, the dry run and the audit lines, and the dashboards that show it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(SearchEnginesEndToEndTest.DiscoveryPlugin.class)
class SearchEnginesEndToEndTest {

    private static final List<String> DISCOVERY = List.of("/sitemap.xml", "/sitemap-1.xml", "/llms.txt",
            "/indexnow-key.txt");

    /** Serves the discovery files on every site, as the discoverability plugin does. */
    @TestConfiguration(proxyBeanMethods = false)
    static class DiscoveryPlugin {
        @Bean
        EndpointContributor discoveryFiles() {
            return new EndpointContributor() {
                @Override
                public String key() {
                    return "discovery-files";
                }

                @Override
                public List<Route> routes() {
                    return Stream.concat(Stream.of("/robots.txt"), DISCOVERY.stream())
                            .map(path -> new Route("GET", path, Realm.TENANT, SurfacePosture.discoverable())).toList();
                }

                @Override
                public RouteResponse handle(RouteRequest request) {
                    return new RouteResponse(200, java.util.Map.of("Content-Type", "text/plain;charset=UTF-8",
                            "X-Robots-Tag", "index"), "served by the plugin".getBytes(StandardCharsets.UTF_8));
                }
            };
        }
    }

    private static final String PW = "Secret-Pass-7";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-search-engines");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        UserStore users = new UserStore(yaml);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        for (String id : List.of("shown", "staging", "paused", "apisite", "dash")) {
            Site site = new Site(id, id, List.of(id + ".test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                    SiteStatus.ACTIVE);
            if (id.equals("staging") || id.equals("paused")) {
                site = site.withSearchEngines(SearchEngines.HIDDEN);
            }
            if (id.equals("paused")) {
                site = site.withMaintenance(true, "Back soon");
            }
            sites.save(site);
            users.save(layout.siteDir(id).resolve("users.yml"), new User(id + "-admin", id + "admin", hash, "A", "",
                    true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        }
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @LocalServerPort
    private int port;
    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private SiteUserStore siteUsers;
    @Autowired
    private SiteStore sites;
    @Autowired
    private SiteLifecycleService lifecycle;
    @Autowired
    private AppActivityLog activity;
    @MockitoSpyBean
    private SiteLogService siteLog;

    private final HttpClient client = HttpClient.newHttpClient();

    // --- what a visitor gets ---

    @Test
    void everyResponseOfAHiddenSiteAsksNotToBeIndexed() throws IOException {
        for (String path : List.of("/", "/no-such-page", "/login", "/__admin")) {
            RawHttp.Response response = RawHttp.send(port, "GET", "staging.test", path);
            assertThat(response.header("X-Robots-Tag")).as(path + " -> " + response.status())
                    .isEqualTo("noindex, nofollow");
        }
        RawHttp.Response missing = RawHttp.send(port, "GET", "staging.test", "/no-such-page");
        assertThat(missing.status()).as("the error page is a response of the site too").isEqualTo(404);
    }

    @Test
    void aHiddenSiteServesADisallowAllRobotsTxtAndNoDiscoveryFiles() throws IOException {
        RawHttp.Response robots = RawHttp.send(port, "GET", "staging.test", "/robots.txt");
        assertThat(robots.status()).isEqualTo(200);
        assertThat(robots.body()).isEqualTo("User-agent: *\nDisallow: /\n");
        assertThat(RawHttp.send(port, "HEAD", "staging.test", "/robots.txt").status()).isEqualTo(200);
        for (String path : DISCOVERY) {
            assertThat(RawHttp.send(port, "GET", "staging.test", path).status()).as(path).isEqualTo(404);
            RawHttp.Response shown = RawHttp.send(port, "GET", "shown.test", path);
            assertThat(shown.status()).as("a visible site serves " + path).isEqualTo(200);
            assertThat(shown.body()).isEqualTo("served by the plugin");
        }
    }

    @Test
    void theMaintenancePageOfAHiddenSiteCarriesTheHeaderAndRobotsTxtStillAnswers() throws IOException {
        RawHttp.Response page = RawHttp.send(port, "GET", "paused.test", "/");
        assertThat(page.status()).isEqualTo(503);
        assertThat(page.header("X-Robots-Tag")).isEqualTo("noindex, nofollow");
        RawHttp.Response robots = RawHttp.send(port, "GET", "paused.test", "/robots.txt");
        assertThat(robots.status()).isEqualTo(200);
        assertThat(robots.body()).contains("Disallow: /");
    }

    @Test
    void aVisibleSiteIsUntouched() throws IOException {
        for (String path : List.of("/", "/no-such-page")) {
            assertThat(RawHttp.send(port, "GET", "shown.test", path).header("X-Robots-Tag")).as(path).isNull();
        }
        RawHttp.Response robots = RawHttp.send(port, "GET", "shown.test", "/robots.txt");
        assertThat(robots.body()).as("the plugin's own file").isEqualTo("served by the plugin");
        assertThat(robots.header("X-Robots-Tag")).as("and its own header").isEqualTo("index");
    }

    @Test
    void aChangeAppliesOnTheNextRequest() throws IOException {
        assertThat(RawHttp.send(port, "GET", "dash.test", "/").header("X-Robots-Tag")).isNull();
        lifecycle.updateSearchEngines("dash", SearchEngines.HIDDEN);
        try {
            assertThat(RawHttp.send(port, "GET", "dash.test", "/").header("X-Robots-Tag"))
                    .isEqualTo("noindex, nofollow");
        } finally {
            lifecycle.updateSearchEngines("dash", SearchEngines.VISIBLE);
        }
        assertThat(RawHttp.send(port, "GET", "dash.test", "/").header("X-Robots-Tag")).isNull();
    }

    // --- the admin API ---

    @Test
    void thePlatformSetsItWithManageTenancies() throws Exception {
        String reader = platformToken("se-reader", "VIEW_TENANCIES");
        assertThat(send(reader, "GET", "/__api/v1/app/sites/staging", null).body())
                .contains("\"searchEngines\":\"hidden\"");
        assertCode(send(reader, "PATCH", "/__api/v1/app/sites/apisite", "{\"searchEngines\":\"hidden\"}"), 403,
                "MANAGE_TENANCIES");

        String manager = platformToken("se-manager", "MANAGE_TENANCIES");
        assertCode(send(manager, "PATCH", "/__api/v1/app/sites/apisite", "{\"searchEngines\":\"secret\"}"), 400,
                "site.invalid-search-engines");
        assertCode(send(manager, "PATCH", "/__api/v1/app/sites/apisite?dryRun=true",
                "{\"searchEngines\":\"hidden\"}"), 200, "\"searchEngines\":\"hidden\"");
        assertThat(setting("apisite")).as("a dry run changes nothing").isEqualTo(SearchEngines.VISIBLE);

        assertCode(send(manager, "PATCH", "/__api/v1/app/sites/apisite", "{\"searchEngines\":\"hidden\"}"), 200,
                "\"searchEngines\":\"hidden\"");
        assertThat(setting("apisite")).isEqualTo(SearchEngines.HIDDEN);
        assertThat(activity.tail(50)).anyMatch(line -> line.contains("site.search-engines-changed")
                && line.contains("apisite (hidden)") && line.contains("via=api token=se-manager"));
        assertThat(RawHttp.send(port, "GET", "apisite.test", "/").header("X-Robots-Tag"))
                .isEqualTo("noindex, nofollow");

        // A change that leaves it alone keeps it.
        assertCode(send(manager, "PATCH", "/__api/v1/app/sites/apisite", "{\"name\":\"Renamed\"}"), 200,
                "\"searchEngines\":\"hidden\"");
        assertCode(send(manager, "PATCH", "/__api/v1/app/sites/apisite", "{\"searchEngines\":\"visible\"}"), 200,
                "\"searchEngines\":\"visible\"");
        assertThat(setting("apisite")).isEqualTo(SearchEngines.VISIBLE);
    }

    @Test
    void aSiteSetsItsOwnWithConfigureSite() throws Exception {
        String reader = siteToken("apisite", "se-site-reader", "VIEW_SITE_INSIGHTS");
        assertCode(send(reader, "GET", "/__api/v1/sites/apisite/search-engines", null), 200,
                "\"searchEngines\":\"visible\"");
        assertCode(send(reader, "PUT", "/__api/v1/sites/apisite/search-engines", "{\"searchEngines\":\"hidden\"}"),
                403, "CONFIGURE_SITE");
        assertCode(send(reader, "GET", "/__api/v1/sites/shown/search-engines", null), 403, "auth.wrong-realm");

        String config = siteToken("apisite", "se-site-config", "CONFIGURE_SITE");
        assertCode(send(config, "PUT", "/__api/v1/sites/apisite/search-engines", "{\"searchEngines\":\"maybe\"}"), 400,
                "site.invalid-search-engines");
        assertCode(send(config, "PUT", "/__api/v1/sites/apisite/search-engines", "{\"other\":\"hidden\"}"), 400,
                "request.unknown-field");
        assertCode(send(config, "PUT", "/__api/v1/sites/apisite/search-engines?dryRun=true",
                "{\"searchEngines\":\"hidden\"}"), 200, "\"searchEngines\":\"hidden\"");
        assertThat(setting("apisite")).isEqualTo(SearchEngines.VISIBLE);
        try {
            assertCode(send(config, "PUT", "/__api/v1/sites/apisite/search-engines",
                    "{\"searchEngines\":\"hidden\"}"), 200, "\"searchEngines\":\"hidden\"");
            assertThat(setting("apisite")).isEqualTo(SearchEngines.HIDDEN);
            verify(siteLog).auditNow(eq("apisite"), anyString(), eq("site.search-engines-changed"),
                    contains("hidden"));
            assertCode(send(config, "GET", "/__api/v1/sites/apisite/dashboard", null), 200,
                    "\"searchEngines\":\"hidden\"");
        } finally {
            lifecycle.updateSearchEngines("apisite", SearchEngines.VISIBLE);
        }
    }

    @Test
    void settingTheValueItHasWritesNoAuditLine() throws Exception {
        String config = siteToken("shown", "se-same", "CONFIGURE_SITE");
        assertCode(send(config, "PUT", "/__api/v1/sites/shown/search-engines", "{\"searchEngines\":\"visible\"}"), 200,
                "\"searchEngines\":\"visible\"");
        verify(siteLog, never()).auditNow(eq("shown"), anyString(), eq("site.search-engines-changed"), anyString());
    }

    @Test
    void thePlatformDashboardCountsTheHiddenSitesAndNamesThemToWhoMayListSites() throws Exception {
        String dashboard = platformToken("se-dash", "VIEW_APP_DASHBOARD");
        HttpResponse<String> response = send(dashboard, "GET", "/__api/v1/app/dashboard", null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.body()).contains("\"hiddenFromSearchEngines\":[]", "\"hiddenFromSearchEnginesCount\":2")
                .doesNotContain("paused", "staging");
        for (String key : List.of("VIEW_TENANCIES", "MANAGE_SITE_HOSTS")) {
            assertCode(send(platformToken("se-dash-" + key, "VIEW_APP_DASHBOARD", key), "GET",
                    "/__api/v1/app/dashboard", null), 200,
                    "\"hiddenFromSearchEngines\":[\"paused\",\"staging\"],\"hiddenFromSearchEnginesCount\":2");
        }
    }

    // --- helpers ---

    private SearchEngines setting(String siteId) {
        sites.evict(siteId);
        return sites.find(siteId).orElseThrow().searchEngines();
    }

    private String platformToken(String name, String... keys) {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(master, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, Set.of(keys), 30,
                List.of())).token();
    }

    private String siteToken(String site, String name, String... keys) {
        RunwayUserDetails admin = new RunwayUserDetails(siteUsers.findByPrincipalId(site, site + "-admin")
                .orElseThrow());
        return tokens.issue(admin, new ApiTokenService.IssueRequest(name, Realm.TENANT, site, Set.of(keys), 30,
                List.of())).token();
    }

    private static void assertCode(HttpResponse<String> response, int status, String text) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains(text);
    }

    private HttpResponse<String> send(String token, String method, String path, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.boundPort()
                + path)).header("Authorization", "Bearer " + token);
        if (json == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(json));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
