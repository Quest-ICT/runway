package mx.quest.runway.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import mx.quest.runway.bandwidth.BandwidthService;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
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
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A site with a console address of its own ({@link Site#consoleUrl}), against a real server: its console answers only
 * there and its public pages never do. {@code main} is the default site and has one too, so a name bound to no site
 * reaches its pages but not its console; {@code plain} has none and is unchanged.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SiteConsoleHostEndToEndTest {

    private static Path external;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-site-console-host");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        sites.save(site("main", "main.test").withConsoleUrl("https://admin.main.test"));
        sites.save(site("shop", "shop.test").withConsoleUrl("https://admin.shop.test"));
        sites.save(site("plain", "plain.test"));
        sites.save(site("broken", "broken.test").withConsoleUrl("not an address"));
        sites.save(site("clash", "clash.test").withConsoleUrl("https://plain.test"));
        for (String id : List.of("main", "shop", "plain", "broken", "clash")) {
            Path dir = layout.siteDir(id);
            Files.createDirectories(dir.resolve("templates"));
            Files.createDirectories(dir.resolve("static"));
            page(dir, "index", "/", "HOME OF " + id);
            page(dir, "about", "/about", "ABOUT " + id);
            page(dir, "_404", null, "SITE 404 " + id);
            // Addresses the consoles answer at, and where a page of an older release may be all the same.
            page(dir, "out", "/logout", "SITE PAGE AT LOGOUT " + id);
            page(dir, "back", "/login/sso/x", "SITE PAGE AT RETURN " + id);
            Files.writeString(dir.resolve("static/app.js"), "var x = 1;");
            Files.createDirectories(dir.resolve("static/doc"));
            Files.writeString(dir.resolve("static/doc/paper.pdf"), "pdf");
            Files.createDirectories(dir.resolve("icons"));
            Files.writeString(dir.resolve("icons/favicon.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>");
            new UserStore(yaml).save(dir.resolve("users.yml"), new User(id + "-boss", "boss",
                    PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Console-Host-9"), "Boss", "", true,
                    false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
            Files.writeString(dir.resolve("static/evil.html"), "<script>fetch('/__admin')</script>");
        }
        new PlatformSettingsStore(layout, yaml).update(current -> current.withDefaultSiteId("main"));
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Console-Host-9");
        new UserStore(yaml).save(external.resolve("app-users.yml"),
                new User("app-master", "root", hash, "Root", "", true, true, Realm.APPLICATION,
                        Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    private static Site site(String id, String host) {
        return new Site(id, id, List.of(host), Locale.ENGLISH, List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE);
    }

    private static void page(Path dir, String slug, String path, String body) throws IOException {
        Files.writeString(dir.resolve("templates/" + slug + ".html"), "<!DOCTYPE html><html><head><title>t</title>"
                + "</head><body>" + body + "<script src=\"/static/app.js\"></script></body></html>");
        Files.writeString(dir.resolve("templates/" + slug + ".meta.yml"),
                (path == null ? "" : "path: " + path + "\n") + "title:\n  en: T\n");
    }

    /** A plugin's routes: a page that says who is asking, and a public one under a prefix that looks like the kernel's. */
    @TestConfiguration
    static class Routes {
        @Bean
        EndpointContributor whoRoutes() {
            return new EndpointContributor() {
                @Override
                public String key() {
                    return "who";
                }

                @Override
                public List<Route> routes() {
                    return List.of(Route.get("/who", Realm.TENANT), Route.get("/__who", Realm.TENANT),
                            new Route("POST", "/who/act", Realm.TENANT, SurfacePosture.safeDefault()));
                }

                @Override
                public RouteResponse handle(RouteRequest request) {
                    Authentication asking = SecurityContextHolder.getContext().getAuthentication();
                    return RouteResponse.text(200, "asking=" + (asking == null ? "nobody" : asking.getName()));
                }
            };
        }
    }

    private static final Map<String, String> NAVIGATION = Map.of("Sec-Fetch-Mode", "navigate", "Sec-Fetch-Dest",
            "document");

    @LocalServerPort
    private int port;
    @Autowired
    private BandwidthService bandwidth;
    @Autowired
    private PlatformSettingsStore platform;

    @Autowired
    private SiteLifecycleService lifecycle;

    private RawHttp.Response get(String host, String path) throws IOException {
        return RawHttp.send(port, "GET", host + ":" + port, path);
    }

    private static final List<String> CONSOLE_PATHS = List.of("/__admin", "/__admin/", "/__admin/pages", "/login",
            "/logout", "/forgot-password", "/reset", "/reset?token=abc");

    @Test
    void thePublicHostRefusesTheConsoleAsAnUnknownPage() throws IOException {
        RawHttp.Response unknown = get("shop.test", "/no-such-page");
        assertEquals(404, unknown.status());
        assertTrue(unknown.body().contains("SITE 404 shop"), unknown.body());
        for (String path : CONSOLE_PATHS) {
            RawHttp.Response res = get("shop.test", path);
            assertEquals(404, res.status(), path);
            assertEquals(unknown.body(), res.body(), path);
            assertNull(res.header("set-cookie"), "no session is started: " + path);
        }
        for (String path : List.of("/%5F%5Fadmin", "/%6Cogin", "/x;/../__admin", "/__admin;x=1/pages", "/a/../login")) {
            int status = get("shop.test", path).status();
            assertTrue(status == 404 || status == 400, path + " -> " + status);
        }
        assertEquals(404, RawHttp.send(port, "POST", "shop.test:" + port, "/login", "username=a&password=b").status());
        assertTrue(get("shop.test", "/about").body().contains("ABOUT shop"), "its pages are unchanged");
        assertNull(get("shop.test", "/static/evil.html").header("x-robots-tag"));
    }

    @Test
    void aNameThatOnlyReachesTheDefaultSiteRefusesItsConsoleToo() throws IOException {
        for (String host : List.of("main.test", "unbound.test", "127.0.0.1")) {
            assertTrue(get(host, "/").body().contains("HOME OF main"), host);
            assertEquals(404, get(host, "/__admin").status(), host);
            assertEquals(404, get(host, "/login").status(), host);
        }
    }

    @Test
    void theConsoleHostServesTheConsole() throws IOException {
        for (String host : List.of("admin.shop.test", "ADMIN.shop.test")) {
            RawHttp.Response admin = get(host, "/__admin");
            assertEquals(302, admin.status());
            assertTrue(admin.header("location").endsWith("/login"), admin.header("location"));
            assertEquals(200, get(host, "/login").status());
            assertEquals(200, get(host, "/forgot-password").status());
            RawHttp.Response home = get(host, "/");
            assertEquals(302, home.status());
            assertTrue(home.header("location").endsWith("/__admin"), home.header("location"));
        }
        assertEquals("noindex, nofollow", get("admin.shop.test", "/login").header("x-robots-tag"));
        assertTrue(get("admin.shop.test", "/robots.txt").body().contains("Disallow: /"));
    }

    @Test
    void theConsoleHostNeverRendersThePublicSite() throws IOException {
        for (String path : List.of("/about", "/no-such-page", "/sitemap.xml", "/static/../about", "/%61bout",
                "/x;/../about", "/__admin/../about", "/static/;/../about", "/static/missing.js")) {
            RawHttp.Response res = get("admin.shop.test", path);
            assertTrue(res.status() == 404 || res.status() == 400, path + " -> " + res.status());
            assertFalse(res.body().contains("ABOUT") || res.body().contains("SITE 404"), path + "\n" + res.body());
        }
    }

    /**
     * Whatever is let through as the console's own surface and has no controller ends at the page controller: it must not
     * answer with a page of the site, nor with the site's own error page, whose scripts would run as the signed-in manager.
     */
    @Test
    void nothingOfTheSiteIsShownAtTheConsolesOwnAddressesEither() throws IOException {
        for (String path : List.of("/logout", "/__nothing", "/__nothing/at/all", "/login/sso/x", "/login/sso/nobody",
                "/login/sso/a/b", "/app/login/sso/x", "/%6Cogout", "/login/sso/x?state=1")) {
            RawHttp.Response res = get("admin.shop.test", path);
            assertFalse(res.body().contains("SITE"), path + " -> " + res.status() + "\n" + res.body());
            assertTrue(res.status() == 404 || res.status() == 400 || res.status() == 302, path + " -> " + res.status());
        }
        assertFalse(get("plain.test", "/login/sso/x").body().contains("SITE PAGE"), "reserved on the site's own hosts too");
    }

    @Test
    void theSitesFilesAreSandboxedOnTheConsoleHost() throws IOException {
        RawHttp.Response script = get("admin.shop.test", "/static/app.js");
        assertEquals(200, script.status(), "the page preview loads them");
        RawHttp.Response html = get("admin.shop.test", "/static/evil.html");
        assertEquals("sandbox", html.header("content-security-policy"));
        assertEquals("nosniff", html.header("x-content-type-options"));
    }

    /**
     * Every link of every console screen, followed on the console host by a signed-in manager: none leads to a page
     * that does not answer there. A new screen that links to the public site without {@code SiteViews.publicPrefix}
     * fails here.
     */
    @Test
    void noConsoleScreenLinksToAPageThatDoesNotAnswerThere() throws IOException {
        String cookie = signIn("admin.shop.test");
        Deque<String> open = new ArrayDeque<>(List.of("/__admin"));
        Set<String> seen = new HashSet<>(open);
        int screens = 0;
        Set<String> elsewhere = new HashSet<>();
        while (!open.isEmpty()) {
            String path = open.poll();
            RawHttp.Response res = RawHttp.send(port, "GET", "admin.shop.test:" + port, path, null,
                    Map.of("Cookie", cookie));
            assertTrue(res.status() < 400, path + " -> " + res.status());
            if (!path.startsWith("/__admin") || !String.valueOf(res.header("content-type")).startsWith("text/html")
                    || path.contains("/preview")) {
                continue;
            }
            screens++;
            Matcher link = LINK.matcher(res.body());
            while (link.find()) {
                String target = link.group(1).replace("&amp;", "&").replaceFirst("#.*", "");
                if (target.startsWith("http")) {
                    elsewhere.add(target);
                } else if (target.startsWith("/") && !target.startsWith("/logout") && seen.add(target)) {
                    open.add(target);
                }
            }
        }
        assertTrue(screens > 20, "the crawl reached the console's screens: " + screens);
        assertTrue(seen.contains("/favicon.svg") || seen.stream().anyMatch(s -> s.startsWith("/favicon.svg?")),
                "the Icons screen shows the site's icons");
        assertTrue(elsewhere.contains("https://shop.test/static/app.js"), "a file's public address: " + elsewhere);
        assertTrue(elsewhere.contains("https://shop.test/static/doc/paper.pdf"), "a document's: " + elsewhere);
        assertTrue(seen.stream().noneMatch(s -> s.startsWith("/static/")), "no screen gives a file's address here: "
                + seen);
    }

    private static final Pattern LINK = Pattern.compile("(?:href|src|data-copy)=\"([^\"]+)\"");

    /** Signs in as the site's manager and returns the session cookie. */
    private String signIn(String host) throws IOException {
        RawHttp.Response form = get(host, "/login");
        String cookie = form.cookies().get(0).split(";")[0];
        Matcher token = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(form.body());
        assertTrue(token.find(), form.body());
        RawHttp.Response done = RawHttp.send(port, "POST", host + ":" + port, "/login",
                "username=boss&password=Console-Host-9&_csrf=" + URLEncoder.encode(token.group(1), StandardCharsets.UTF_8),
                Map.of("Cookie", cookie));
        assertEquals(302, done.status(), done.body());
        assertTrue(done.header("location").endsWith("/__admin"), done.header("location"));
        return done.cookies().get(0).split(";")[0];
    }

    /** The platform console may answer there for the default site (no page of a site runs there), never for another. */
    @Test
    void thePlatformConsoleFollowsItsOwnRule() throws IOException {
        assertEquals(200, get("admin.main.test", "/app/login").status());
        assertEquals(200, get("main.test", "/app/login").status());
        RawHttp.Response refused = get("admin.shop.test", "/app/login");
        assertEquals(404, refused.status());
        assertFalse(refused.body().contains("SITE 404"), "still nothing of the site on its console host");
    }

    @Test
    void aSiteWithoutAConsoleAddressIsUnchanged() throws IOException {
        assertEquals(302, get("plain.test", "/__admin").status());
        assertEquals(200, get("plain.test", "/login").status());
        assertTrue(get("plain.test", "/").body().contains("HOME OF plain"));
        assertNull(get("plain.test", "/login").header("x-robots-tag"));
    }

    /** A console address that cannot be used (a hand edit) closes the console; it never puts it back on the pages. */
    @Test
    void anUnusableConsoleAddressLeavesTheConsoleClosed() throws IOException {
        for (String host : List.of("broken.test", "clash.test")) {
            assertEquals(404, get(host, "/__admin").status(), host);
            assertEquals(404, get(host, "/login").status(), host);
            assertEquals(200, get(host, "/about").status(), host);
        }
        assertTrue(get("plain.test", "/").body().contains("HOME OF plain"), "the other site keeps its host");
    }

    @Test
    void settingAndRemovingItAppliesOnTheNextRequest() throws IOException {
        Site before = lifecycle.create("late", "Late", List.of("late.test"), Locale.ENGLISH, List.of(Locale.ENGLISH));
        assertEquals(200, get("late.test", "/login").status());
        lifecycle.updateRouting("late", before.hosts(), s -> s.withConsoleUrl("https://admin.late.test"), (a, b) -> { });
        assertEquals(404, get("late.test", "/login").status());
        assertEquals(200, get("admin.late.test", "/login").status());
        lifecycle.updateRouting("late", before.hosts(), s -> s.withConsoleUrl(null), (a, b) -> { });
        assertEquals(200, get("late.test", "/login").status());
    }

    private RawHttp.Response open(String host, String path) throws IOException {
        return RawHttp.send(port, "GET", host + ":" + port, path, null, NAVIGATION);
    }

    /** A console screen of a published plugin links to /sitemap.xml without a host: a person who follows it gets there. */
    @Test
    void aPersonFollowingALinkToAPublicPageIsSentToItsPublicAddress() throws IOException {
        for (String path : List.of("/sitemap.xml", "/about?lang=es&x=%2F", "/no-such-page", "/%61bout", "/__who")) {
            RawHttp.Response res = open("admin.shop.test", path);
            assertEquals(302, res.status(), path);
            assertEquals("https://shop.test" + path, res.header("location"));
            assertEquals("no-store", res.header("cache-control"));
        }
        for (String path : List.of("/about", "/sitemap.xml", "/__who")) {
            assertEquals(404, get("admin.shop.test", path).status(), "not a navigation: " + path);
            assertEquals(404, RawHttp.send(port, "HEAD", "admin.shop.test", path, null, NAVIGATION).status(), path);
            int posted = RawHttp.send(port, "POST", "admin.shop.test", path, "a=b", NAVIGATION).status();
            assertTrue(posted == 404 || posted == 403, path + " -> " + posted);
            assertEquals(404, RawHttp.send(port, "GET", "admin.shop.test", path, null,
                    Map.of("Sec-Fetch-Mode", "cors")).status(), path);
        }
        for (String path : List.of("/x;/../__admin/nope", "/a/../__app", "/app/login")) {
            int status = open("admin.shop.test", path).status();
            assertTrue(status == 404 || status == 400, "a console path stays here: " + path + " -> " + status);
        }
        assertTrue(open("admin.shop.test", "/__admin").header("location").endsWith("/login"), "the console itself");
        assertEquals(200, open("admin.shop.test", "/static/app.js").status(), "what it serves, it serves");
    }

    /** Where it leads is the site's record's to say, whatever the request claims. */
    @Test
    void theAddressComesFromTheSitesRecord() throws IOException {
        Site before = lifecycle.create("moved", "Moved", List.of("moved.test"), Locale.ENGLISH, List.of(Locale.ENGLISH));
        lifecycle.updateRouting("moved", before.hosts(), s -> s.withConsoleUrl("https://admin.moved.test"), (a, b) -> { });
        RawHttp.Response sent = RawHttp.send(port, "GET", "admin.moved.test:9", "/about", null,
                Map.of("Sec-Fetch-Mode", "navigate", "Referer", "https://evil.test/", "Origin", "https://evil.test"));
        assertEquals("https://moved.test/about", sent.header("location"), sent.status() + sent.body());
        lifecycle.updateRouting("moved", before.hosts(), s -> s.withBaseUrl("http://moved.test:8080"), (a, b) -> { });
        assertEquals("http://moved.test:8080/about", open("admin.moved.test", "/about").header("location"));
        lifecycle.updateRouting("moved", List.of(), s -> s.withBaseUrl(null), (a, b) -> { });
        assertEquals(404, open("admin.moved.test", "/about").status(), "no public address is known");
    }

    /** A session opened on a public host before the console moved counts for nothing there any more. */
    @Test
    void aSignInOnAPublicHostEndsWhenTheConsoleMoves() throws IOException {
        Site before = lifecycle.create("split", "Split", List.of("split.test"), Locale.ENGLISH, List.of(Locale.ENGLISH));
        Files.copy(external.resolve("sites/shop/users.yml"), external.resolve("sites/split/users.yml"));
        Map<String, String> session = Map.of("Cookie", signIn("split.test"));
        assertEquals("asking=boss", RawHttp.send(port, "GET", "split.test", "/who", null, session).body());
        lifecycle.updateRouting("split", before.hosts(), s -> s.withConsoleUrl("https://admin.split.test"),
                (a, b) -> { });
        assertFalse(RawHttp.send(port, "GET", "split.test", "/who", null, session).body().contains("boss"));
        String cookie = signIn("admin.split.test");
        assertEquals(200, RawHttp.send(port, "GET", "admin.split.test", "/__admin", null, Map.of("Cookie", cookie))
                .status(), "the console's own sign-in counts where the console answers");
        assertFalse(RawHttp.send(port, "GET", "split.test", "/who", null, Map.of("Cookie", cookie)).body()
                .contains("boss"), "and nowhere else, even if the cookie is shared");
        assertEquals(200, RawHttp.send(port, "GET", "admin.split.test", "/__admin", null, Map.of("Cookie", cookie))
                .status(), "looking at a public page signs nobody out of the console");
    }

    /** Maintenance and the traffic cap are about the public pages; the console's own address goes on working. */
    @Test
    void maintenanceAndTheTrafficCapLeaveTheConsoleAddressAlone() throws IOException {
        lifecycle.create("busy", "Busy", List.of("busy.test"), Locale.ENGLISH, List.of(Locale.ENGLISH));
        Files.createDirectories(external.resolve("sites/busy/static"));
        Files.writeString(external.resolve("sites/busy/static/app.css"), "a{}");
        lifecycle.updateRouting("busy", List.of("busy.test"), s -> s.withConsoleUrl("https://admin.busy.test")
                .withMaintenance(true, "soon"), (a, b) -> { });
        assertEquals(503, get("busy.test", "/static/app.css").status());
        assertEquals(200, get("admin.busy.test", "/static/app.css").status(), "the page preview's styles");
        assertEquals(403, RawHttp.send(port, "POST", "admin.busy.test", "/who/act", "a=b").status(),
                "a plugin action reaches the token check");

        lifecycle.updateRouting("busy", List.of("busy.test"), s -> s.withMaintenance(false, null), (a, b) -> { });
        platform.update(current -> current.withSiteQuota("busy", 1L));
        bandwidth.record("busy", 0, 5_000);
        bandwidth.refreshQuotas();
        assertEquals(503, get("busy.test", "/").status());
        assertEquals(403, RawHttp.send(port, "POST", "admin.busy.test", "/who/act", "a=b").status());
        assertEquals(200, get("admin.busy.test", "/login").status());
        assertEquals(503, get("admin.busy.test", "/static/app.css").status(), "no way around the cap");
    }

    /** A link followed inside the page preview would find nothing on the console's address, so it goes nowhere. */
    @Test
    void linksInThePagePreviewLeadNowhereWhereThePagesAreElsewhere() throws IOException {
        String preview = RawHttp.send(port, "GET", "admin.shop.test", "/__admin/pages/about/preview", null,
                Map.of("Cookie", signIn("admin.shop.test"))).body();
        assertTrue(preview.contains("<base href=\"/about\" target=\"_blank\">"), preview);
        preview = RawHttp.send(port, "GET", "plain.test", "/__admin/pages/about/preview", null,
                Map.of("Cookie", signIn("plain.test"))).body();
        assertTrue(preview.contains("<base href=\"/about\">"), preview);
    }
}
