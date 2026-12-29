package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The Sites group over HTTP on the loopback listener: each call's permission, its
 * validation codes, the dry run, partial changes and the activity line naming the token.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiSitesEndToEndTest {

    private static final String PW = "Secret-Pass-7";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-sites");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        for (String id : List.of("alpha", "bravo", "charlie", "delta", "echo")) {
            sites.save(new Site(id, id.toUpperCase(Locale.ROOT), List.of(id + ".test"), Locale.ENGLISH,
                    List.of(Locale.ENGLISH, Locale.forLanguageTag("es")), null, SiteStatus.ACTIVE));
        }
        new UserStore(yaml).save(external.resolve("app-users.yml"), new User("app-master", "root",
                PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW), "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private SiteStore sites;
    @Autowired
    private TenantMasterStore masters;
    @Autowired
    private PlatformSettingsStore platform;
    @Autowired
    private AppActivityLog activity;
    @Autowired
    private StorageLayout layout;

    private final HttpClient client = HttpClient.newHttpClient();

    // --- reads ---

    @Test
    void readingSitesNeedsViewTenanciesOrManageSiteHosts() throws Exception {
        assertThat(send(token("blind", "VIEW_AUDIT"), "GET", "/__api/v1/app/sites", null).statusCode())
                .isEqualTo(403);
        HttpResponse<String> list = send(token("lister", "MANAGE_SITE_HOSTS"), "GET", "/__api/v1/app/sites?limit=2",
                null);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains("\"id\":\"alpha\"", "\"id\":\"bravo\"", "\"next\":\"bravo\"")
                .doesNotContain("\"id\":\"charlie\"");
        HttpResponse<String> one = send(token("reader", "VIEW_TENANCIES"), "GET", "/__api/v1/app/sites/alpha", null);
        assertThat(one.body()).contains("\"hosts\":[\"alpha.test\"]", "\"locales\":[\"en\",\"es\"]",
                "\"status\":\"ACTIVE\"", "\"bandwidthQuota\":{\"bytes\":", "\"storageCeiling\":{");
        HttpResponse<String> missing = send(token("reader2", "VIEW_TENANCIES"), "GET", "/__api/v1/app/sites/nope",
                null);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(missing.body()).contains("site.not-found");
    }

    // --- create ---

    @Test
    void creatingASiteNeedsCreateSitesAndSetCredentials() throws Exception {
        HttpResponse<String> refused = send(token("creator-no-cred", "CREATE_SITES"), "POST", "/__api/v1/app/sites",
                createBody("newsite", "newsite.test", "newadmin"));
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("SET_CREDENTIALS");
        assertThat(sites.exists("newsite")).isFalse();
    }

    @Test
    void aSiteIsCreatedWithItsSuperadminAndTheLineNamesTheToken() throws Exception {
        ApiTokenService.Issued issued = issue("creator", "CREATE_SITES", "SET_CREDENTIALS");
        HttpResponse<String> created = send(issued.token(), "POST", "/__api/v1/app/sites",
                createBody("made", "made.test", "madeadmin"));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(created.body()).contains("\"id\":\"made\"", "\"superadmins\":[\"madeadmin\"]")
                .doesNotContain("Secret", "password", "$argon2");
        assertThat(sites.exists("made")).isTrue();
        assertThat(masters.findByUsername("madeadmin")).hasValueSatisfying(u -> assertThat(u.sites())
                .containsExactly("made"));
        assertThat(activity.tail(50)).anyMatch(line -> line.contains("site.created") && line.contains("made")
                && line.contains("api:" + issued.record().id()) && line.contains("via=api token=creator"));
    }

    @Test
    void aDryRunCreatesNothing() throws Exception {
        HttpResponse<String> dry = send(token("dry-creator", "CREATE_SITES", "SET_CREDENTIALS"), "POST",
                "/__api/v1/app/sites?dryRun=true", createBody("ghost", "ghost.test", "ghostadmin"));
        assertThat(dry.statusCode()).isEqualTo(201);
        assertThat(dry.body()).contains("\"id\":\"ghost\"", "\"superadmins\":[\"ghostadmin\"]");
        assertThat(sites.exists("ghost")).isFalse();
        assertThat(masters.findByUsername("ghostadmin")).isEmpty();
    }

    @Test
    void createRefusalsCarryStableCodes() throws Exception {
        String token = token("creator-codes", "CREATE_SITES", "SET_CREDENTIALS");
        assertCode(send(token, "POST", "/__api/v1/app/sites", createBody("Bad Id", "x.test", "u1")), 400,
                "site.invalid-id");
        assertCode(send(token, "POST", "/__api/v1/app/sites", createBody("alpha", "x2.test", "u2")), 409,
                "site.exists");
        HttpResponse<String> taken = send(token, "POST", "/__api/v1/app/sites", createBody("other", "bravo.test",
                "u3"));
        assertCode(taken, 409, "site.host-taken");
        assertThat(taken.body()).contains("\"hosts\":[\"bravo.test\"]");
        assertCode(send(token, "POST", "/__api/v1/app/sites", createBody("bad-host", "not a host", "u4")), 400,
                "site.invalid-host");
        assertCode(send(token, "POST", "/__api/v1/app/sites", "{\"id\":\"tpl\",\"name\":\"T\",\"defaultLocale\":"
                + "\"en\",\"templateId\":\"no-such\",\"superadmin\":{\"username\":\"u5\",\"password\":\"x\"}}"), 422,
                "site-template.not-found");
        assertCode(send(token, "POST", "/__api/v1/app/sites", "{\"id\":\"nopw\",\"name\":\"T\",\"defaultLocale\":"
                + "\"en\",\"superadmin\":{\"username\":\"u6\"}}"), 400, "user.invalid-password");
        assertCode(send(token, "POST", "/__api/v1/app/sites", "{\"id\":\"noname\",\"name\":\" \",\"defaultLocale\":"
                + "\"en\",\"superadmin\":{\"username\":\"u7\",\"password\":\"x\"}}"), 400, "site.invalid-name");
        assertThat(sites.exists("tpl") || sites.exists("nopw") || sites.exists("noname")).isFalse();
    }

    // --- change ---

    @Test
    void aPatchChangesOnlyTheFieldsItNames() throws Exception {
        String token = token("editor", "MANAGE_TENANCIES");
        HttpResponse<String> renamed = send(token, "PATCH", "/__api/v1/app/sites/charlie", "{\"name\":\"Charlie Co\"}");
        assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);
        assertThat(renamed.body()).contains("\"name\":\"Charlie Co\"", "\"locales\":[\"en\",\"es\"]");

        HttpResponse<String> capped = send(token, "PATCH", "/__api/v1/app/sites/charlie",
                "{\"bandwidthQuotaBytes\":1073741824}");
        assertThat(capped.body()).contains("\"bandwidthQuota\":{\"bytes\":1073741824,\"source\":\"SITE\"}",
                "\"name\":\"Charlie Co\"");
        HttpResponse<String> restored = send(token, "PATCH", "/__api/v1/app/sites/charlie",
                "{\"bandwidthQuotaBytes\":null}");
        assertThat(restored.body()).contains("\"source\":\"DEFAULT\"");

        assertCode(send(token, "PATCH", "/__api/v1/app/sites/charlie", "{\"nmae\":\"typo\"}"), 400,
                "request.unknown-field");
        assertCode(send(token, "PATCH", "/__api/v1/app/sites/charlie", "{\"storageCeilingBytes\":-1}"), 400,
                "site.invalid-limit");
        assertCode(send(token, "PATCH", "/__api/v1/app/sites/charlie", "{\"locales\":[\"fr\"]}"), 400,
                "site.invalid-locales");
        assertCode(send(token("editor-blind", "VIEW_TENANCIES"), "PATCH", "/__api/v1/app/sites/charlie",
                "{\"name\":\"x\"}"), 403, "auth.forbidden");
    }

    @Test
    void hostsAreReplacedAndTheBaseUrlKeptUnlessNamed() throws Exception {
        String token = token("hoster", "MANAGE_SITE_HOSTS", "MANAGE_TENANCIES");
        HttpResponse<String> withBase = send(token, "PUT", "/__api/v1/app/sites/delta/hosts",
                "{\"hosts\":[\"delta.test\",\"www.delta.test\"],\"baseUrl\":\"https://www.delta.test\"}");
        assertThat(withBase.statusCode()).as(withBase.body()).isEqualTo(200);
        assertThat(withBase.body()).contains("\"hosts\":[\"delta.test\",\"www.delta.test\"]",
                "\"baseUrl\":\"https://www.delta.test\"");
        HttpResponse<String> kept = send(token, "PUT", "/__api/v1/app/sites/delta/hosts",
                "{\"hosts\":[\"delta.test\"]}");
        assertThat(kept.body()).contains("\"baseUrl\":\"https://www.delta.test\"");
        assertCode(send(token, "PUT", "/__api/v1/app/sites/delta/hosts",
                "{\"hosts\":[\"delta.test\"],\"baseUrl\":\"https://x.test/path\"}"), 400, "site.invalid-base-url");
        assertThat(activity.tail(50)).anyMatch(line -> line.contains("site.hosts-updated") && line.contains("delta"));
    }

    /** The site's reset mails link to its base URL, or its first host: who may move that can receive the tokens. */
    @Test
    void movingWhereASitesLinksPointNeedsManageTenancies() throws Exception {
        String full = token("origin-full", "MANAGE_SITE_HOSTS", "MANAGE_TENANCIES");
        String hosts = "/__api/v1/app/sites/delta/hosts";
        assertThat(send(full, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"baseUrl\":null}").statusCode()).isEqualTo(200);
        String hoster = token("origin-hoster", "MANAGE_SITE_HOSTS");
        for (String query : List.of("?dryRun=true", "")) {
            for (String body : List.of("{\"hosts\":[\"delta.test\"],\"baseUrl\":\"https://evil.example\"}",
                    "{\"hosts\":[\"evil.example\",\"delta.test\"]}", "{\"hosts\":[]}")) {
                assertCode(send(hoster, "PUT", hosts + query, body), 403, "site.link-origin");
            }
        }
        assertThat(send(hoster, "PUT", hosts, "{\"hosts\":[\"delta.test\",\"alias.test\"]}").body())
                .as("the other hosts are theirs to change").contains("\"hosts\":[\"delta.test\",\"alias.test\"]");
        assertThat(activity.tail(20)).anyMatch(line -> line.contains("site.hosts-updated")
                && line.contains("hosts=delta.test,alias.test baseUrl=-"));

        assertThat(send(full, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"baseUrl\":\"https://www.delta.test\"}")
                .statusCode()).isEqualTo(200);
        assertCode(send(hoster, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"baseUrl\":\"\"}"), 403, "site.link-origin");
        assertThat(send(hoster, "PUT", hosts, "{\"hosts\":[\"other.test\",\"delta.test\"]}").statusCode())
                .as("with a base URL of its own, the order of the hosts moves no link").isEqualTo(200);
        send(full, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"baseUrl\":null}");
    }

    /** Its reset links go to the console's own address too, so that needs the same permission. */
    @Test
    void aConsoleAddressIsSetKeptAndRemoved() throws Exception {
        String full = token("console-full", "MANAGE_SITE_HOSTS", "MANAGE_TENANCIES");
        String hoster = token("console-hoster", "MANAGE_SITE_HOSTS");
        String hosts = "/__api/v1/app/sites/delta/hosts";
        String with = "{\"hosts\":[\"delta.test\"],\"consoleUrl\":\"https://Admin.delta.test/\"}";
        assertThat(send(full, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"baseUrl\":null}").statusCode()).isEqualTo(200);
        for (String query : List.of("?dryRun=true", "")) {
            assertCode(send(hoster, "PUT", hosts + query, with), 403, "site.link-origin");
            assertCode(send(full, "PUT", hosts + query, "{\"hosts\":[\"delta.test\"],\"consoleUrl\":\"https://delta.test\"}"),
                    400, "site.invalid-console-url");
            assertCode(send(full, "PUT", hosts + query, "{\"hosts\":[\"delta.test\"],\"consoleUrl\":\"admin\"}"),
                    400, "site.invalid-console-url");
        }
        assertThat(send(full, "PUT", hosts + "?dryRun=true", with).body())
                .contains("\"consoleUrl\":\"https://admin.delta.test\"");
        assertThat(sites.find("delta").orElseThrow().consoleUrl()).isNull();
        assertThat(send(full, "PUT", hosts, with).statusCode()).isEqualTo(200);
        assertThat(send(hoster, "PUT", hosts, "{\"hosts\":[\"delta.test\",\"alias.test\"]}").body())
                .as("not named: kept").contains("\"consoleUrl\":\"https://admin.delta.test\"");
        assertCode(send(full, "PUT", "/__api/v1/app/sites/charlie/hosts", "{\"hosts\":[\"admin.delta.test\"]}"), 409,
                "site.host-taken");
        assertCode(send(full, "PUT", "/__api/v1/app/sites/charlie/hosts",
                "{\"hosts\":[],\"consoleUrl\":\"https://admin.delta.test\"}"), 409, "site.host-taken");
        assertCode(send(hoster, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"consoleUrl\":null}"), 403,
                "site.link-origin");
        assertThat(send(full, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"consoleUrl\":null}").body())
                .contains("\"consoleUrl\":null");
        assertThat(activity.tail(20)).anyMatch(line -> line.contains("consoleUrl=https://admin.delta.test"));
    }

    /** The call replaces the whole list, so an address sent alone must not take every host away. */
    @Test
    void aConsoleAddressWithoutTheHostsIsRefusedAndOlderCallsStillWork() throws Exception {
        String full = token("console-alone", "MANAGE_SITE_HOSTS", "MANAGE_TENANCIES");
        String hosts = "/__api/v1/app/sites/delta/hosts";
        assertThat(send(full, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"baseUrl\":null}").statusCode()).isEqualTo(200);
        for (String body : List.of("{\"consoleUrl\":\"https://admin.delta.test\"}",
                "{\"hosts\":null,\"consoleUrl\":\"https://admin.delta.test\"}", "{\"consoleUrl\":null}")) {
            for (String query : List.of("?dryRun=true", "")) {
                HttpResponse<String> refused = send(full, "PUT", hosts + query, body);
                assertCode(refused, 400, "request.invalid-field");
                assertThat(refused.body()).contains("\"field\":\"hosts\"");
            }
        }
        assertThat(sites.find("delta").orElseThrow().hosts()).containsExactly("delta.test");
        assertThat(send(full, "PUT", hosts, "{\"hosts\":[],\"consoleUrl\":\"https://admin.delta.test\"}").statusCode())
                .as("an empty list is an answer").isEqualTo(200);
        assertThat(sites.find("delta").orElseThrow().hosts()).isEmpty();
        assertThat(send(full, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"consoleUrl\":null}").statusCode()).isEqualTo(200);
        assertThat(send(full, "PUT", hosts, "{\"baseUrl\":\"https://delta.test\"}").body())
                .as("what earlier releases accepted means what it meant").contains("\"hosts\":[]");
        assertThat(send(full, "PUT", hosts, "{\"hosts\":[\"delta.test\"],\"baseUrl\":null}").statusCode()).isEqualTo(200);
    }

    /** A site whose record cannot be read is named, not a fault of the server, and can be deleted. */
    @Test
    void aSiteWhoseRecordCannotBeReadSaysSoAndCanBeDeleted() throws Exception {
        java.nio.file.Files.createDirectories(layout.siteDir("broken"));
        java.nio.file.Files.writeString(layout.siteDir("broken").resolve("site.yml"), "id: broken\nstatus: PAUSED\n");
        String token = token("repairer", "MANAGE_TENANCIES", "VIEW_TENANCIES");
        assertCode(send(token, "GET", "/__api/v1/app/sites/broken", null), 503, "site.unreadable");
        assertCode(send(token, "GET", "/__api/v1/app/health", null), 200, "\"unreadableSites\":[\"broken\"]");
        assertThat(send(token, "GET", "/__api/v1/app/health", null).body()).contains("\"status\":\"DEGRADED\"",
                "\"unreadableSiteCount\":1");
        assertThat(send(token("nosy", "VIEW_AUDIT"), "GET", "/__api/v1/app/health", null).body())
                .contains("\"unreadableSites\":[]", "\"unreadableSiteCount\":1").doesNotContain("broken");
        assertCode(send(token, "DELETE", "/__api/v1/app/sites/broken?dryRun=true", null), 200, "UNREADABLE");
        assertThat(sites.exists("broken")).isTrue();
        assertCode(send(token, "DELETE", "/__api/v1/app/sites/broken", null), 200, "UNREADABLE");
        assertThat(sites.exists("broken")).isFalse();
        assertCode(send(token, "GET", "/__api/v1/app/health", null), 200, "\"unreadableSiteCount\":0");
    }

    /** A field the change does not name keeps the value stored now, not the one read when the call began. */
    @Test
    void aChangeLeavesFieldsItDoesNotNameAsTheyAreStoredNow() throws Exception {
        String token = token("patcher", "MANAGE_TENANCIES");
        send(token, "GET", "/__api/v1/app/sites/charlie", null); // this node has the record cached
        Site cached = sites.find("charlie").orElseThrow();
        SiteStore peer = new SiteStore(layout, new YamlStore());
        peer.save(cached.withConfig("Named by a peer", cached.defaultLocale(), cached.locales()));
        assertThat(send(token, "PATCH", "/__api/v1/app/sites/charlie", "{\"searchEngines\":\"hidden\"}").statusCode())
                .isEqualTo(200);
        assertThat(peer.find("charlie").orElseThrow().name()).isEqualTo("Named by a peer");

        sites.find("charlie");
        peer.save(peer.find("charlie").orElseThrow().withConfig("Named again", cached.defaultLocale(),
                cached.locales()));
        HttpResponse<String> languages = send(token, "PATCH", "/__api/v1/app/sites/charlie",
                "{\"locales\":[\"" + cached.defaultLocale().toLanguageTag() + "\",\"pt\"]}");
        assertThat(languages.body()).contains("\"name\":\"Named again\"", "pt", "\"searchEngines\":\"hidden\"");
        sites.save(cached); // as it was: the other tests read this site too
    }

    @Test
    void theDefaultSitesHostsAlsoNeedManageTenancies() throws Exception {
        String master = token("default-setter", "CONFIGURE_PLATFORM", "MANAGE_TENANCIES");
        for (String query : List.of("?dryRun=true", "")) {
            assertCode(send(token("default-narrow" + query.length(), "CONFIGURE_PLATFORM"), "PUT",
                    "/__api/v1/app/default-site" + query, "{\"siteId\":\"echo\"}"), 403, "site.link-origin");
        }
        assertThat(platform.get().defaultSite()).isEmpty();
        assertThat(send(master, "PUT", "/__api/v1/app/default-site", "{\"siteId\":\"echo\"}").body())
                .contains("\"siteId\":\"echo\"");
        try {
            assertCode(send(token("hoster-only", "MANAGE_SITE_HOSTS"), "PUT", "/__api/v1/app/sites/echo/hosts",
                    "{\"hosts\":[\"echo.test\"]}"), 403, "MANAGE_TENANCIES");
            assertThat(send(token("hoster-full", "MANAGE_SITE_HOSTS", "MANAGE_TENANCIES"), "PUT",
                    "/__api/v1/app/sites/echo/hosts", "{\"hosts\":[\"echo.test\"]}").statusCode()).isEqualTo(200);
        } finally {
            send(master, "PUT", "/__api/v1/app/default-site", "{\"siteId\":null}");
        }
        assertThat(platform.get().defaultSite()).isEmpty();
    }

    @Test
    void theDefaultSiteNeedsConfigurePlatformAndAnExistingSite() throws Exception {
        assertCode(send(token("default-blind", "MANAGE_TENANCIES"), "PUT", "/__api/v1/app/default-site",
                "{\"siteId\":\"alpha\"}"), 403, "CONFIGURE_PLATFORM");
        assertCode(send(token("default-404", "CONFIGURE_PLATFORM"), "PUT", "/__api/v1/app/default-site",
                "{\"siteId\":\"nope\"}"), 404, "site.not-found");
    }

    @Test
    void suspendAndResumeWithADryRunThatChangesNothing() throws Exception {
        String token = token("lifecycle", "MANAGE_TENANCIES");
        HttpResponse<String> dry = send(token, "POST", "/__api/v1/app/sites/bravo/suspend?dryRun=true", "");
        assertThat(dry.body()).contains("\"status\":\"SUSPENDED\"");
        assertThat(sites.find("bravo").orElseThrow().suspended()).isFalse();
        assertThat(send(token, "POST", "/__api/v1/app/sites/bravo/suspend", "").body())
                .contains("\"status\":\"SUSPENDED\"");
        assertThat(sites.find("bravo").orElseThrow().suspended()).isTrue();
        assertThat(send(token, "POST", "/__api/v1/app/sites/bravo/resume", "").body())
                .contains("\"status\":\"ACTIVE\"");
        assertThat(send(token, "POST", "/__api/v1/app/sites/bravo/disable-captcha", "").statusCode())
                .isEqualTo(200);
    }

    @Test
    void deletingASiteIsIrreversibleAndRefusedWithoutTheKey() throws Exception {
        String creator = token("creator-del", "CREATE_SITES", "SET_CREDENTIALS");
        assertThat(send(creator, "POST", "/__api/v1/app/sites", createBody("doomed", "doomed.test", "doomedadmin"))
                .statusCode()).isEqualTo(201);
        assertCode(send(token("del-blind", "VIEW_TENANCIES"), "DELETE", "/__api/v1/app/sites/doomed", null), 403,
                "MANAGE_TENANCIES");
        String deleter = token("deleter", "MANAGE_TENANCIES");
        assertThat(send(deleter, "DELETE", "/__api/v1/app/sites/doomed?dryRun=true", null).statusCode())
                .isEqualTo(200);
        assertThat(sites.exists("doomed")).isTrue();
        HttpResponse<String> gone = send(deleter, "DELETE", "/__api/v1/app/sites/doomed", null);
        assertThat(gone.body()).contains("\"id\":\"doomed\"");
        assertThat(sites.exists("doomed")).isFalse();
        assertCode(send(deleter, "DELETE", "/__api/v1/app/sites/doomed", null), 404, "site.not-found");
    }

    @Test
    void anUnknownDemoIsRefused() throws Exception {
        String token = token("demo", "CREATE_SITES", "SET_CREDENTIALS", "VIEW_TENANCIES");
        assertThat(send(token, "GET", "/__api/v1/app/demos", null).statusCode()).isEqualTo(200);
        assertCode(send(token, "POST", "/__api/v1/app/sites/install-demo",
                "{\"demoId\":\"no-such-demo\",\"superadmin\":{\"password\":\"x\"}}"), 404, "demo.not-found");
    }

    /** Installing a demo as the default site is choosing the default site. */
    @Test
    void aDemoBecomesTheDefaultSiteOnlyWithManageTenancies() throws Exception {
        String installer = token("demo-installer", "CREATE_SITES", "SET_CREDENTIALS");
        String path = "/__api/v1/app/sites/install-demo?dryRun=true";
        String body = "{\"demoId\":\"kettle\",\"hosts\":[\"kettle.test\"],\"superadmin\":{\"username\":\"kettleadmin\","
                + "\"password\":\"Secret-1\"},\"makeDefault\":true}";
        assertCode(send(installer, "POST", path, body), 403, "site.link-origin");
        assertCode(send(installer, "POST", path.replace("?dryRun=true", ""), body), 403, "site.link-origin");
        assertThat(sites.exists("kettle")).isFalse();
        assertThat(send(token("demo-full", "CREATE_SITES", "SET_CREDENTIALS", "MANAGE_TENANCIES"), "POST", path, body)
                .body()).contains("\"defaultSite\":true");
    }

    @Test
    void aRetriedCreateWithTheSameKeyRunsOnce() throws Exception {
        String token = token("creator-key", "CREATE_SITES", "SET_CREDENTIALS");
        String key = UUID.randomUUID().toString();
        String body = createBody("once", "once.test", "onceadmin");
        assertThat(sendKeyed(token, body, key).statusCode()).isEqualTo(201);
        HttpResponse<String> again = sendKeyed(token, body, key);
        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(activity.tail(200).stream().filter(line -> line.contains("site.created")
                && line.contains("once ")).count()).isEqualTo(1);
    }

    // --- helpers ---

    private static String createBody(String id, String host, String username) {
        return "{\"id\":\"" + id + "\",\"name\":\"Made\",\"hosts\":[\"" + host + "\"],\"defaultLocale\":\"en\","
                + "\"locales\":[\"en\"],\"superadmin\":{\"username\":\"" + username + "\",\"password\":\"Secret-1\","
                + "\"email\":\"\"}}";
    }

    private static void assertCode(HttpResponse<String> response, int status, String text) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains(text);
    }

    private ApiTokenService.Issued issue(String name, String... keys) {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(master, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, Set.of(keys), 30,
                List.of()));
    }

    private String token(String name, String... keys) {
        return issue(name, keys).token();
    }

    private HttpResponse<String> sendKeyed(String token, String body, String key) throws Exception {
        return client.send(HttpRequest.newBuilder(uri("/__api/v1/app/sites")).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(String token, String method, String path, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token);
        if (json == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(json));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + listener.boundPort() + path);
    }
}
