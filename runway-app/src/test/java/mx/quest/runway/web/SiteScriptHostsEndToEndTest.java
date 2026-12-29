package mx.quest.runway.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.platform.ScriptHostService;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteCspService;
import mx.quest.runway.site.SiteLifecycleService;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.ContentSource;
import mx.quest.runway.spi.model.ContentBody;
import mx.quest.runway.spi.model.ContentRef;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.spi.model.SiteView;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The operator's script hosts against a real server with the policy enforced: the assigned site's public pages get them,
 * in the header, in the stamped markup and in the ETag alike, and nothing else does: no other site, no console, no name
 * the site does not list, no site whose console shares its origin.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SiteScriptHostsEndToEndTest {

    private static final String TAG = "https://tag.example.com";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-script-hosts");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        sites.save(site("main", "main.test").withConsoleUrl("https://admin.main.test"));
        sites.save(site("shop", "shop.test").withConsoleUrl("https://admin.shop.test"));
        sites.save(site("plain", "plain.test"));
        for (String id : List.of("main", "shop", "plain")) {
            Files.writeString(Files.createDirectories(layout.siteDir(id).resolve("static")).resolve("page.html"),
                    "<script>1</script>");
            Path templates = Files.createDirectories(layout.siteDir(id).resolve("templates"));
            for (String slug : List.of("index", "_404")) {
                Files.writeString(templates.resolve(slug + ".html"), "<!DOCTYPE html><html><head><title>t</title></head>"
                        + "<body><h1>" + id + "</h1><script src=\"" + TAG + "/t.js\"></script>"
                        + "<script src=\"" + TAG + ".evil.example/t.js\"></script>"
                        + "<script src=\"http://tag.example.com/t.js\"></script><script>inline()</script></body></html>");
                Files.writeString(templates.resolve(slug + ".meta.yml"),
                        ("index".equals(slug) ? "path: /\n" : "") + "title:\n  en: T\n");
            }
        }
        new PlatformSettingsStore(layout, yaml).update(current -> current.withDefaultSiteId("main"));
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Script-Hosts-9");
        new UserStore(yaml).save(external.resolve("app-users.yml"),
                new User("app-master", "root", hash, "Root", "", true, true, Realm.APPLICATION,
                        Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.csp.mode", () -> "enforce");
    }

    /** A plugin's page: shop's {@code /entry}, whose body template is the same markup as its home page. */
    @TestConfiguration
    static class VirtualPages {
        @Bean
        ContentSource entries() {
            return new ContentSource() {
                @Override
                public String key() {
                    return "entries";
                }

                @Override
                public List<ContentRef> enumerate(SiteView site) {
                    return "shop".equals(site.id()) ? List.of(ContentRef.of("one", "/entry", Map.of(),
                            List.of(Locale.ENGLISH), Map.of("en", "One"), Map.of(), "__site__/shop/index", null))
                            : List.of();
                }

                @Override
                public ContentBody body(SiteView site, String id, Locale locale) {
                    return ContentBody.empty();
                }
            };
        }
    }

    private static Site site(String id, String host) {
        return new Site(id, id, List.of(host), Locale.ENGLISH, List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE);
    }

    @LocalServerPort
    private int port;
    @Autowired
    private ScriptHostService hosts;
    @Autowired
    private SiteCspService siteCsp;
    @Autowired
    private SiteLifecycleService lifecycle;

    @BeforeEach
    void noneAssigned() {
        hosts.list().forEach(host -> hosts.remove(host.id()));
        hosts.save("tag", "Tag", TAG, List.of("connect-src"));
        siteCsp.saveStrict("shop", false);
    }

    private RawHttp.Response get(String host, String path) throws IOException {
        return RawHttp.send(port, "GET", host + ":" + port, path);
    }

    private static String directive(RawHttp.Response res, String name) {
        for (String part : res.header("content-security-policy").split(";")) {
            if (part.strip().startsWith(name + " ")) {
                return part.strip();
            }
        }
        return "";
    }

    private static void allowed(RawHttp.Response res) {
        assertThat(directive(res, "script-src")).contains(" " + TAG);
        assertThat(directive(res, "connect-src")).contains(" " + TAG);
        assertThat(directive(res, "img-src")).doesNotContain(TAG);
    }

    private static void stamped(RawHttp.Response res) {
        allowed(res);
        assertThat(res.body()).containsPattern("<script[^>]*nonce=\"[^\"]+\"[^>]*src=\"" + TAG + "/t.js\"|<script[^>]*src=\""
                + TAG + "/t.js\"[^>]*nonce=");
        assertThat(res.body().split("nonce=", -1)).as("only that one: not a look-alike, not http, not the inline script")
                .hasSize(2);
    }

    private static void refused(RawHttp.Response res) {
        assertThat(res.header("content-security-policy")).doesNotContain("tag.example.com");
        assertThat(res.body()).doesNotContain("nonce=\"");
    }

    @Test
    void theAssignedSitesPagesGetItAndNoOtherSitesDo() throws IOException {
        refused(get("shop.test", "/"));
        String plainTag = get("plain.test", "/").header("etag");
        String mainTag = get("main.test", "/").header("etag");
        hosts.assign("shop", List.of("tag"));
        stamped(get("shop.test", "/"));
        for (String host : List.of("plain.test", "main.test", "unbound.test")) {
            refused(get(host, "/"));
        }
        assertThat(get("plain.test", "/").header("etag")).as("nothing changes elsewhere").isEqualTo(plainTag);
        assertThat(get("main.test", "/").header("etag")).isEqualTo(mainTag);
        hosts.remove("tag");
        refused(get("shop.test", "/"));
    }

    @Test
    void theETagMovesWithTheAssignmentAndA304CarriesTheSamePolicy() throws IOException {
        String without = get("shop.test", "/").header("etag");
        hosts.assign("shop", List.of("tag"));
        RawHttp.Response page = get("shop.test", "/");
        assertThat(page.header("etag")).isNotEqualTo(without);
        assertThat(revalidate(without).status()).isEqualTo(200);
        RawHttp.Response same = revalidate(page.header("etag"));
        assertThat(same.status()).isEqualTo(304);
        assertThat(same.header("content-security-policy")).isEqualTo(page.header("content-security-policy"));
        hosts.save("tag", "Tag", "https://other.example.com", List.of());
        assertThat(revalidate(page.header("etag")).status()).as("another host under the same id").isEqualTo(200);
        hosts.assign("shop", List.of());
        assertThat(get("shop.test", "/").header("etag")).isEqualTo(without);
    }

    /** A page a plugin serves has a validator of its own, and it must move for the same reasons. */
    @Test
    void theETagOfAPluginsPageMovesWithTheAssignmentToo() throws IOException {
        RawHttp.Response before = get("shop.test", "/entry");
        assertThat(before.status()).isEqualTo(200);
        refused(before);
        assertThat(revalidate("/entry", before.header("etag")).status()).as("positive control").isEqualTo(304);
        hosts.assign("shop", List.of("tag"));
        RawHttp.Response page = revalidate("/entry", before.header("etag"));
        assertThat(page.status()).as("the copy without the nonce is not confirmed").isEqualTo(200);
        allowed(page);
        RawHttp.Response same = revalidate("/entry", page.header("etag"));
        assertThat(same.status()).isEqualTo(304);
        assertThat(same.header("content-security-policy")).isEqualTo(page.header("content-security-policy"));
        hosts.assign("shop", List.of());
        assertThat(get("shop.test", "/entry").header("etag")).isEqualTo(before.header("etag"));
    }

    private RawHttp.Response revalidate(String etag) throws IOException {
        return revalidate("/", etag);
    }

    private RawHttp.Response revalidate(String path, String etag) throws IOException {
        return RawHttp.send(port, "GET", "shop.test:" + port, path, null, Map.of("If-None-Match", etag));
    }

    @Test
    void itWorksUnderTheStrictPolicyAndTheSiteCannotAddOne() throws IOException {
        siteCsp.saveStrict("shop", true);
        refused(get("shop.test", "/"));
        hosts.assign("shop", List.of("tag"));
        RawHttp.Response page = get("shop.test", "/");
        allowed(page);
        // With a nonce, what the tag loads with import() would be allowed from any host.
        assertThat(directive(page, "script-src")).isEqualTo("script-src 'self' " + TAG);
        assertThat(page.body()).doesNotContain("nonce=");
        RawHttp.Response same = revalidate(page.header("etag"));
        assertThat(same.status()).isEqualTo(304);
        assertThat(same.header("content-security-policy")).isEqualTo(page.header("content-security-policy"));
        assertThat(directive(page, "style-src")).doesNotContain("unsafe-inline");
        hosts.assign("shop", List.of());
        siteCsp.save("shop", List.of("tag"));
        assertThat(siteCsp.chosen("shop")).as("a script host is no embed host").isEmpty();
        refused(get("shop.test", "/"));
    }

    @Test
    void theSitesErrorPageGetsTheHostWithoutANonceAndItsConsoleNever() throws IOException {
        hosts.assign("shop", List.of("tag"));
        RawHttp.Response missing = get("shop.test", "/nope");
        assertThat(missing.status()).isEqualTo(404);
        assertThat(directive(missing, "script-src")).contains(TAG).doesNotContain("nonce-");
        for (String path : List.of("/login", "/forgot-password", "/nope", "/__admin")) {
            RawHttp.Response res = get("admin.shop.test", path);
            assertThat(res.header("content-security-policy") == null ? "" : res.header("content-security-policy"))
                    .as(path).doesNotContain("tag.example.com");
            assertThat(res.body()).as(path).doesNotContain("tag.example.com");
        }
    }

    /** Whatever took the console address away (a restore, a hand edit), the two never share an origin. */
    @Test
    void withoutAConsoleAddressNothingApplies() throws IOException {
        hosts.assign("plain", List.of("tag"));
        refused(get("plain.test", "/"));
        assertThat(get("plain.test", "/login").status()).isEqualTo(200);
        hosts.assign("shop", List.of("tag"));
        lifecycle.updateRouting("shop", List.of("shop.test"), s -> s.withConsoleUrl(null), (a, b) -> { });
        try {
            refused(get("shop.test", "/"));
            assertThat(get("shop.test", "/login").status()).isEqualTo(200);
        } finally {
            lifecycle.updateRouting("shop", List.of("shop.test"), s -> s.withConsoleUrl("https://admin.shop.test"),
                    (a, b) -> { });
        }
        stamped(get("shop.test", "/"));
    }

    /**
     * The pages hold the tag whatever the policy says, and it runs while the policy only reports or when a script of the
     * site adds it. So where the platform console answers, no page of the site does, not even its "not found".
     */
    @Test
    void thePlatformConsoleLeavesTheDefaultSitesPublicHostsAndItsPagesLeaveTheOthers() throws IOException {
        assertThat(get("main.test", "/app/login").status()).isEqualTo(200);
        hosts.assign("main", List.of("tag"));
        stamped(get("main.test", "/"));
        for (String path : List.of("/app/login", "/__app", "/app/forgot-password")) {
            RawHttp.Response res = get("main.test", path);
            assertThat(res.status()).as(path).isEqualTo(404);
        }
        for (String host : List.of("127.0.0.1", "unbound.test")) {
            assertThat(get(host, "/app/login").status()).as(host).isEqualTo(200);
            for (String path : List.of("/", "/nope", "/login", "/__admin", "/index", "/x;/../", "/%69ndex",
                    "/__assets/nope.css", "/__app/nope")) {
                RawHttp.Response res = get(host, path);
                assertThat(res.status()).as(host + path).isGreaterThanOrEqualTo(300);
                assertThat(res.body()).as(host + path).doesNotContain("tag.example.com").doesNotContain("<h1>main</h1>");
            }
            assertThat(get(host, "/static/page.html").header("content-security-policy")).isEqualTo("sandbox");
            RawHttp.Response opened = RawHttp.send(port, "GET", host + ":" + port, "/?a=b", null,
                    Map.of("Sec-Fetch-Mode", "navigate"));
            assertThat(opened.status()).isEqualTo(302);
            assertThat(opened.header("location")).isEqualTo("https://main.test/?a=b");
        }
        assertThat(get("admin.main.test", "/app/login").status()).isEqualTo(200);
        hosts.assign("main", List.of());
        assertThat(get("main.test", "/app/login").status()).isEqualTo(200);
        assertThat(get("unbound.test", "/").body()).as("as before").contains("<h1>main</h1>");
    }

    /** An operator signed in on the default site's address before it got script hosts is nobody there afterwards. */
    @Test
    void anOperatorsSessionOnThatHostNoLongerOpensTheActuator() throws IOException {
        RawHttp.Response form = get("main.test", "/app/login");
        Matcher token = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(form.body());
        assertThat(token.find()).isTrue();
        RawHttp.Response done = RawHttp.send(port, "POST", "main.test:" + port, "/app/login",
                "username=root&password=Script-Hosts-9&_csrf=" + java.net.URLEncoder.encode(token.group(1),
                        java.nio.charset.StandardCharsets.UTF_8), Map.of("Cookie", form.cookies().get(0)));
        Map<String, String> session = Map.of("Cookie", done.cookies().get(0));
        String prometheus = "/actuator/prometheus";
        assertThat(RawHttp.send(port, "GET", "main.test:" + port, prometheus, null, session).status()).isEqualTo(200);
        hosts.assign("main", List.of("tag"));
        assertThat(RawHttp.send(port, "GET", "main.test:" + port, prometheus, null, session).status()).isNotEqualTo(200);
        assertThat(RawHttp.send(port, "GET", "main.test:" + port, "/actuator/health", null, session).status())
                .as("monitoring by address").isEqualTo(200);
    }

    @Autowired
    private PlatformSettingsStore platformSettings;

    @Test
    void anIncompleteEntryInTheFileFailsNoPage() throws IOException {
        platformSettings.update(now -> now.withScriptHosts(List.of(
                new mx.quest.runway.platform.PlatformSettings.ScriptHost("broken", "No source", null, null),
                new mx.quest.runway.platform.PlatformSettings.ScriptHost(null, "No id", "https://noid.example.com", null),
                new mx.quest.runway.platform.PlatformSettings.ScriptHost("inline", "Inline", "'unsafe-inline'", null),
                new mx.quest.runway.platform.PlatformSettings.ScriptHost("tag", "Tag", TAG, List.of("connect-src"))))
                .withSiteScriptHosts("shop", List.of("broken", "inline", "tag")));
        try {
            RawHttp.Response page = get("shop.test", "/");
            assertThat(page.status()).isEqualTo(200);
            allowed(page);
            hosts.assign("main", List.of("tag"));
            allowed(get("main.test", "/"));
        } finally {
            platformSettings.update(now -> now.withScriptHosts(List.of()).withSiteScriptHosts("shop", null)
                    .withSiteScriptHosts("main", null));
        }
    }
}
