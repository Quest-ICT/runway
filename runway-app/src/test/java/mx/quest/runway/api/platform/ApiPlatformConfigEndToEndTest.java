package mx.quest.runway.api.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.bandwidth.BandwidthService;
import mx.quest.runway.ops.platform.PlatformActivityOperations;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.platform.EmbedHostOperations;
import mx.quest.runway.ops.platform.KernelSettingsOperations;
import mx.quest.runway.ops.platform.LogLevelOperations;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteCspService;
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
 * Kernel settings, embed hosts, log levels, the activity log and bandwidth over HTTP on the loopback listener: reads
 * need their key and never return a secret, a change is checked in full and audited by key, a host-set key is refused
 * and can be adopted, dry runs change nothing, and each operation refuses the other realm and a non-admin person.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiPlatformConfigEndToEndTest {

    private static final String PW = "Secret-Pass-7";
    private static Path external;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-api-config");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        UserStore users = new UserStore(yaml);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        new SiteStore(layout, yaml).save(new Site("acme", "Acme", List.of("acme.test"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(external.resolve("app-users.yml"), new User("app-op", "operator", hash, "Op", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-admin", "acmeadmin", hash, "A", "",
                true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.security.secret-key", () -> "api-config-test-master-key-0123456789");
        registry.add("runway.csp.strict-dynamic", () -> "true"); // set on the host, equal to the default
        registry.add("runway.csp.font-src", () -> "'self'; script-src x"); // one the console would refuse
        registry.add("logging.level.mx.quest.hostset", () -> "WARN"); // a logger the host sets
    }

    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private AppActivityLog activity;
    @Autowired
    private PlatformSettingsStore platform;
    @Autowired
    private KernelSettingsOperations kernel;
    @Autowired
    private EmbedHostOperations embeds;
    @Autowired
    private LogLevelOperations levels;
    @Autowired
    private PlatformActivityOperations records;
    @Autowired
    private BandwidthService bandwidth;
    @Autowired
    private SiteCspService siteCsp;
    @Autowired
    private SiteUserStore siteUsers;

    private final HttpClient client = HttpClient.newHttpClient();

    // ---- script hosts -------------------------------------------------------------------------------------

    @Test
    void scriptHostsAreAddedAssignedAndWithdrawnWithBothPermissions() throws Exception {
        String both = token("sh-both", Set.of("CONFIGURE_PLATFORM", "MANAGE_TENANCIES", "MANAGE_SITE_HOSTS"));
        String entry = "{\"label\":\"Tag\",\"source\":\"https://tag.example.com\",\"alsoDirectives\":[\"connect-src\"]}";
        String path = "/__api/v1/app/script-hosts/tag";
        String site = "/__api/v1/app/sites/acme/script-hosts";
        for (String one : List.of("CONFIGURE_PLATFORM", "MANAGE_TENANCIES")) {
            String half = token("sh-" + one, Set.of(one));
            assertThat(put(half, path, entry).statusCode()).as(one).isEqualTo(403);
            assertThat(put(half, site, "{\"hosts\":[]}").statusCode()).as(one).isEqualTo(403);
            assertThat(delete(half, path).statusCode()).as(one).isEqualTo(403);
        }
        assertThat(put(both, path + "?dryRun=true", entry).statusCode()).isEqualTo(200);
        assertThat(platform.get().scriptHosts()).isEmpty();
        assertThat(put(both, path, entry).body()).contains("\"source\":\"https://tag.example.com\"", "\"siteCount\":0");
        assertThat(put(both, "/__api/v1/app/script-hosts/wild",
                "{\"label\":\"W\",\"source\":\"https://*.example.com\"}").body()).contains("script-host.invalid");
        assertThat(put(both, "/__api/v1/app/script-hosts/tag2", entry).body()).contains("script-host.duplicate");

        HttpResponse<String> unknown = put(both, site, "{\"hosts\":[\"tag\",\"nope\"]}");
        assertThat(unknown.statusCode()).isEqualTo(400);
        assertThat(unknown.body()).contains("script-host.unknown", "nope");
        for (String query : List.of("?dryRun=true", "")) {
            HttpResponse<String> shared = put(both, site + query, "{\"hosts\":[\"tag\"]}");
            assertThat(shared.statusCode()).isEqualTo(409);
            assertThat(shared.body()).contains("site.console-url-required");
        }
        String hosts = "/__api/v1/app/sites/acme/hosts";
        assertThat(put(both, hosts, "{\"hosts\":[\"acme.test\"],\"consoleUrl\":\"https://admin.acme.test\"}").statusCode())
                .isEqualTo(200);
        assertThat(put(both, site, "{\"hosts\":[\"tag\"]}").body()).contains("\"hosts\":[\"tag\"]");
        assertThat(get(both, site).body()).contains("\"siteId\":\"acme\"", "\"hosts\":[\"tag\"]");
        assertThat(get(token("sh-reader", Set.of("READ_SETTINGS")), "/__api/v1/app/script-hosts").body())
                .contains("\"siteCount\":1", "\"sites\":[]");
        for (String query : List.of("?dryRun=true", "")) {
            HttpResponse<String> removed = put(both, hosts + query, "{\"hosts\":[\"acme.test\"],\"consoleUrl\":null}");
            assertThat(removed.statusCode()).isEqualTo(409);
            assertThat(removed.body()).contains("site.console-url-required");
        }
        assertThat(patch(both, "/__api/v1/app/settings", "{\"nodeName\":\"n1\"}").statusCode()).isEqualTo(200);
        assertThat(platform.get().siteScriptHosts()).as("another settings change keeps them").containsKey("acme");
        long saves = activity.tail(200).stream().filter(l -> l.contains("platform.script-host-saved")).count();
        assertThat(put(both, path, entry).body()).contains("\"siteCount\":1");
        assertThat(activity.tail(200).stream().filter(l -> l.contains("platform.script-host-saved")).count())
                .as("the same entry again changes nothing").isEqualTo(saves);
        assertThat(put(both, path, entry.replace("tag.example", "new.example")).statusCode()).isEqualTo(200);
        assertThat(activity.tail(5)).anyMatch(l -> l.contains("tag https://new.example.com connect-src "
                + "was=https://tag.example.com sites=acme"));
        assertThat(delete(both, path).statusCode()).isEqualTo(200);
        assertThat(delete(both, path).body()).contains("script-host.not-found");
        assertThat(get(both, site).body()).contains("\"hosts\":[]");
        assertThat(put(both, hosts, "{\"hosts\":[\"acme.test\"],\"consoleUrl\":null}").statusCode()).isEqualTo(200);
        assertThat(activity.tail(40)).anyMatch(l -> l.contains("site.script-hosts-changed") && l.contains("hosts=tag"))
                .anyMatch(l -> l.contains("platform.script-host-saved")).anyMatch(l -> l.contains("platform.script-host-removed"));
    }

    // ---- kernel settings ---------------------------------------------------------------------------------

    @Test
    void kernelSettingsListEveryKeyWithItsStateAndNoSecret() throws Exception {
        String writer = token("ks-seed", Set.of("CONFIGURE_PLATFORM"));
        assertThat(patch(writer, "/__api/v1/app/kernel-settings",
                "{\"runway.reload.token\":\"Reload-Token-Value-123\"}").statusCode()).isEqualTo(200);

        String reader = token("ks-reader", Set.of("READ_SETTINGS"));
        HttpResponse<String> page = get(reader, "/__api/v1/app/kernel-settings?limit=500");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("\"key\":\"runway.csp.mode\"", "\"screen\":\"server\"",
                "\"type\":\"enum\"", "\"range\":\"report,enforce,off\"", "\"label\":\"",
                "\"key\":\"runway.reload.token\"", "\"secretSet\":true",
                "\"lockedBy\":", "\"lockState\":\"default\"")
                .doesNotContain("Reload-Token-Value-123", "ENC(");

        HttpResponse<String> screen = get(reader, "/__api/v1/app/kernel-settings?screen=backups&limit=500");
        assertThat(screen.body()).contains("\"screen\":\"backups\"").doesNotContain("\"screen\":\"server\"");

        HttpResponse<String> noScreen = get(reader, "/__api/v1/app/kernel-settings?screen=servers");
        assertThat(noScreen.statusCode()).isEqualTo(400);
        assertThat(noScreen.body()).contains("request.invalid-parameter", "\"field\":\"screen\"", "server, ");
        assertThat(get(token("ks-blind", Set.of("VIEW_AUDIT")), "/__api/v1/app/kernel-settings").statusCode())
                .isEqualTo(403);
    }

    @Test
    void aKernelChangeIsCheckedInFullSavedAtomicallyAndAuditedByKey() throws Exception {
        ApiTokenService.Issued issued = issue("ks-writer", Set.of("CONFIGURE_PLATFORM"));
        HttpResponse<String> saved = patch(issued.token(), "/__api/v1/app/kernel-settings",
                "{\"runway.csp.mode\":\"enforce\",\"runway.logs.max-retention-days\":45,"
                        + "\"runway.csp.extra-hosts\":[\"https://a.example\",\"https://b.example\"]}");
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).contains("\"changed\":[", "runway.csp.mode", "runway.logs.max-retention-days",
                "runway.csp.extra-hosts", "\"pendingRestart\":[", "\"applied\":true");
        assertThat(platform.get().settings()).containsEntry("runway.csp.mode", "enforce")
                .containsEntry("runway.logs.max-retention-days", "45")
                .containsEntry("runway.csp.extra-hosts", "https://a.example,https://b.example");

        String actor = "api:" + issued.record().id();
        assertThat(activity.tail(50)).anyMatch(line -> line.contains(KernelSettingsOperations.CHANGED)
                && line.contains(actor) && line.contains("server: ") && line.contains("runway.csp.mode")
                && !line.contains("enforce"));
        assertThat(activity.tail(50)).as("one line per screen; all three keys are on Server settings")
                .anyMatch(line -> line.contains(KernelSettingsOperations.CHANGED) && line.contains(actor)
                        && line.contains("server: runway.csp.mode, runway.csp.extra-hosts, "
                                + "runway.logs.max-retention-days"));

        HttpResponse<String> half = patch(issued.token(), "/__api/v1/app/kernel-settings",
                "{\"runway.csp.mode\":\"report\",\"runway.logs.max-retention-days\":\"lots\"}");
        assertThat(half.statusCode()).isEqualTo(400);
        assertThat(half.body()).contains("\"code\":\"settings.invalid\"",
                "\"field\":\"runway.logs.max-retention-days\"");
        assertThat(platform.get().settings()).as("nothing written when one value is refused")
                .containsEntry("runway.csp.mode", "enforce");

        HttpResponse<String> reset = patch(issued.token(), "/__api/v1/app/kernel-settings",
                "{\"runway.csp.mode\":null}");
        assertThat(reset.statusCode()).isEqualTo(200);
        assertThat(platform.get().settings()).as("null is the default").doesNotContainKey("runway.csp.mode");
        assertThat(platform.get().settings()).as("other keys keep their value")
                .containsEntry("runway.logs.max-retention-days", "45");
    }

    @Test
    void kernelRefusalsSayWhatToDo() throws Exception {
        String writer = token("ks-refusals", Set.of("CONFIGURE_PLATFORM"));
        HttpResponse<String> unknown = patch(writer, "/__api/v1/app/kernel-settings", "{\"runway.no.such\":1}");
        assertThat(unknown.statusCode()).isEqualTo(404);
        assertThat(unknown.body()).contains("settings.unknown-key", "/__api/v1/app/kernel-settings");

        HttpResponse<String> locked = patch(writer, "/__api/v1/app/kernel-settings",
                "{\"runway.csp.strict-dynamic\":false}");
        assertThat(locked.statusCode()).isEqualTo(409);
        assertThat(locked.body()).contains("settings.locked-by-host");

        HttpResponse<String> placeholder = patch(writer, "/__api/v1/app/kernel-settings",
                "{\"runway.csp.report-uri\":\"${runway.security.secret-key}\"}");
        assertThat(placeholder.statusCode()).isEqualTo(400);
        assertThat(placeholder.body()).contains("settings.placeholder");
        // A source list is one directive's value, on one line: neither another directive nor a line break gets in.
        HttpResponse<String> directive = patch(writer, "/__api/v1/app/kernel-settings",
                "{\"runway.csp.img-src\":\"'self'; script-src *\"}");
        assertThat(directive.statusCode()).isEqualTo(400);
        assertThat(directive.body()).contains("settings.invalid", "runway.csp.img-src");
        HttpResponse<String> newline = patch(writer, "/__api/v1/app/kernel-settings",
                "{\"runway.csp.report-uri\":\"/__csp-report\\r\\nX-Evil: 1\"}");
        assertThat(newline.statusCode()).isEqualTo(400);
        assertThat(newline.body()).contains("settings.invalid", "runway.csp.report-uri");

        HttpResponse<String> notObject = patch(writer, "/__api/v1/app/kernel-settings", "[1]");
        assertThat(notObject.statusCode()).isEqualTo(400);
        assertThat(notObject.body()).contains("request.malformed-body");

        assertThat(patch(token("ks-reader-only", Set.of("READ_SETTINGS")), "/__api/v1/app/kernel-settings",
                "{\"runway.csp.mode\":\"off\"}").statusCode()).isEqualTo(403);
    }

    @Test
    void aKernelDryRunChecksButWritesNothing() throws Exception {
        ApiTokenService.Issued issued = issue("ks-dry", Set.of("CONFIGURE_PLATFORM"));
        HttpResponse<String> dryMode = patch(issued.token(), "/__api/v1/app/kernel-settings?dryRun=true",
                "{\"runway.csp.mode\":\"off\"}");
        assertThat(dryMode.statusCode()).isEqualTo(200);
        assertThat(dryMode.body()).contains("\"changed\":[\"runway.csp.mode\"]", "\"applied\":false");
        assertThat(platform.get().settings()).doesNotContainEntry("runway.csp.mode", "off");
        String actor = "api:" + issued.record().id();
        assertThat(activity.tail(200)).noneMatch(line -> line.contains(actor));
    }

    @Test
    void aHostSetKeyCanBeAdoptedAndAnotherCannot() throws Exception {
        ApiTokenService.Issued issued = issue("ks-adopt", Set.of("CONFIGURE_PLATFORM"));
        HttpResponse<String> dry = post(issued.token(),
                "/__api/v1/app/kernel-settings/runway.csp.strict-dynamic/adopt?dryRun=true");
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(dry.body()).contains("\"applied\":false");

        HttpResponse<String> adopted = post(issued.token(),
                "/__api/v1/app/kernel-settings/runway.csp.strict-dynamic/adopt");
        assertThat(adopted.statusCode()).isEqualTo(200);
        assertThat(adopted.body()).contains("\"key\":\"runway.csp.strict-dynamic\"", "\"applied\":true",
                "\"stored\":false"); // the host's value is the default: nothing to store
        assertThat(activity.tail(50)).anyMatch(line -> line.contains(KernelSettingsOperations.ADOPTED)
                && line.contains("api:" + issued.record().id()) && line.contains("runway.csp.strict-dynamic"));

        HttpResponse<String> notOnHost = post(issued.token(), "/__api/v1/app/kernel-settings/runway.csp.mode/adopt");
        assertThat(notOnHost.statusCode()).isEqualTo(409);
        assertThat(notOnHost.body()).contains("settings.not-on-host");
        assertThat(post(issued.token(), "/__api/v1/app/kernel-settings/runway.nope/adopt").statusCode())
                .isEqualTo(404);
    }

    /** The dry run refuses what the copy refuses. */
    @Test
    void aHostValueTheConsoleCannotStoreIsRefusedInADryRunToo() throws Exception {
        String writer = token("ks-adopt-bad", Set.of("CONFIGURE_PLATFORM"));
        for (String query : List.of("?dryRun=true", "")) {
            HttpResponse<String> refused = post(writer,
                    "/__api/v1/app/kernel-settings/runway.csp.font-src/adopt" + query);
            assertThat(refused.statusCode()).as(refused.body()).isEqualTo(400);
            assertThat(refused.body()).contains("settings.invalid", "\"field\":\"runway.csp.font-src\"");
        }
    }

    // ---- embed hosts ---------------------------------------------------------------------------------------

    @Test
    void embedHostsAreApprovedListedAndWithdrawn() throws Exception {
        ApiTokenService.Issued issued = issue("embed-writer", Set.of("CONFIGURE_PLATFORM"));
        String writer = issued.token();
        HttpResponse<String> dry = put(writer, "/__api/v1/app/embed-hosts/video-dry?dryRun=true",
                "{\"label\":\"Video\",\"source\":\"https://video.example\",\"directives\":[\"frame-src\"]}");
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(platform.get().embedHosts()).noneMatch(host -> host.id().equals("video-dry"));

        HttpResponse<String> saved = put(writer, "/__api/v1/app/embed-hosts/video",
                "{\"label\":\"Video\",\"source\":\"https://video.example/\",\"directives\":[\"frame-src\"]}");
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).contains("\"id\":\"video\"", "\"source\":\"https://video.example\"",
                "\"directives\":[\"frame-src\"]");
        assertThat(activity.tail(50)).anyMatch(line -> line.contains(EmbedHostOperations.SAVED)
                && line.contains("api:" + issued.record().id()));

        HttpResponse<String> list = get(token("embed-reader", Set.of("READ_SETTINGS")), "/__api/v1/app/embed-hosts");
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains("\"id\":\"video\"", "\"sites\":[]", "\"siteCount\":0");
        siteCsp.save("acme", List.of("video"));
        try {
            assertThat(get(token("embed-counter", Set.of("READ_SETTINGS")), "/__api/v1/app/embed-hosts").body())
                    .as("how many, for whoever may read the hosts").contains("\"siteCount\":1", "\"sites\":[]")
                    .doesNotContain("acme");
            for (String key : List.of("VIEW_TENANCIES", "MANAGE_SITE_HOSTS")) {
                assertThat(get(token("embed-" + key, Set.of("READ_SETTINGS", key)), "/__api/v1/app/embed-hosts")
                        .body()).as("which, with " + key).contains("\"siteCount\":1", "\"sites\":[\"acme\"]");
            }
            assertThat(put(writer, "/__api/v1/app/embed-hosts/video?dryRun=true",
                    "{\"label\":\"Video\",\"source\":\"https://video.example\",\"directives\":[\"frame-src\"]}").body())
                    .contains("\"siteCount\":1").doesNotContain("acme");
        } finally {
            siteCsp.save("acme", List.of());
        }

        HttpResponse<String> duplicate = put(writer, "/__api/v1/app/embed-hosts/video2",
                "{\"label\":\"Again\",\"source\":\"https://video.example\",\"directives\":[\"frame-src\"]}");
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(duplicate.body()).contains("embed-host.duplicate");

        HttpResponse<String> invalid = put(writer, "/__api/v1/app/embed-hosts/bad",
                "{\"label\":\"Bad\",\"source\":\"http://insecure.example\",\"directives\":[\"frame-src\"]}");
        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(invalid.body()).contains("embed-host.invalid", "\"field\":\"source\"");

        HttpResponse<String> scriptSrc = put(writer, "/__api/v1/app/embed-hosts/scripts",
                "{\"label\":\"S\",\"source\":\"https://s.example\",\"directives\":[\"script-src\"]}");
        assertThat(scriptSrc.statusCode()).isEqualTo(400);
        assertThat(scriptSrc.body()).contains("\"field\":\"directives\"");

        assertThat(delete(writer, "/__api/v1/app/embed-hosts/video").statusCode()).isEqualTo(200);
        assertThat(platform.get().embedHosts()).noneMatch(host -> host.id().equals("video"));
        HttpResponse<String> gone = delete(writer, "/__api/v1/app/embed-hosts/video");
        assertThat(gone.statusCode()).isEqualTo(404);
        assertThat(gone.body()).contains("embed-host.not-found");
    }

    // ---- log levels ----------------------------------------------------------------------------------------

    @Test
    void logLevelsAreSetAtOnceAndKept() throws Exception {
        ApiTokenService.Issued issued = issue("levels-writer", Set.of("CONFIGURE_PLATFORM"));
        String writer = issued.token();
        HttpResponse<String> dry = put(writer, "/__api/v1/app/log-levels/mx.quest.apitest?dryRun=true",
                "{\"level\":\"debug\"}");
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(dry.body()).contains("\"chosen\":\"DEBUG\"");
        assertThat(platform.get().logLevels()).doesNotContainKey("mx.quest.apitest");

        HttpResponse<String> set = put(writer, "/__api/v1/app/log-levels/mx.quest.apitest", "{\"level\":\"debug\"}");
        assertThat(set.statusCode()).isEqualTo(200);
        assertThat(set.body()).contains("\"logger\":\"mx.quest.apitest\"", "\"effective\":\"DEBUG\"",
                "\"chosen\":\"DEBUG\"");
        assertThat(platform.get().logLevels()).containsEntry("mx.quest.apitest", "DEBUG");
        assertThat(activity.tail(50)).anyMatch(line -> line.contains(LogLevelOperations.CHANGED)
                && line.contains("mx.quest.apitest DEBUG") && line.contains("api:" + issued.record().id()));

        assertThat(get(token("levels-reader", Set.of("READ_SETTINGS")), "/__api/v1/app/log-levels?limit=500").body())
                .contains("\"logger\":\"mx.quest.apitest\"");

        assertThat(put(writer, "/__api/v1/app/log-levels/mx.quest.apitest", "{\"level\":null}").statusCode())
                .isEqualTo(200);
        assertThat(platform.get().logLevels()).doesNotContainKey("mx.quest.apitest");

        HttpResponse<String> badLevel = put(writer, "/__api/v1/app/log-levels/mx.quest.apitest",
                "{\"level\":\"loud\"}");
        assertThat(badLevel.statusCode()).isEqualTo(400);
        assertThat(badLevel.body()).contains("log-level.invalid", "\"field\":\"level\"", "TRACE");

        HttpResponse<String> locked = put(writer, "/__api/v1/app/log-levels/mx.quest.hostset",
                "{\"level\":\"TRACE\"}");
        assertThat(locked.statusCode()).isEqualTo(409);
        assertThat(locked.body()).contains("log-level.locked-by-host");
    }

    @Test
    void aStoredLevelThatIsNotAppliedIsReportedWithTheOneThatIs() throws Exception {
        platform.update(p -> p.withLogLevels(java.util.Map.of("runway.access", "OFF")));
        try {
            assertThat(get(token("levels-raised", Set.of("READ_SETTINGS")), "/__api/v1/app/log-levels?limit=500")
                    .body()).containsPattern("\\{\"logger\":\"runway.access\",[^}]*\"chosen\":\"OFF\",[^}]*"
                            + "\"raisedTo\":\"INFO\"\\}")
                    .containsPattern("\\{\"logger\":\"runway.protect\",[^}]*\"raisedTo\":null\\}");
        } finally {
            platform.update(p -> p.withLogLevels(java.util.Map.of()));
        }
    }

    // ---- activity and bandwidth ----------------------------------------------------------------------------

    @Test
    void theActivityLogIsReadByPageAndAsCsv() throws Exception {
        ApiTokenService.Issued writer = issue("activity-maker", Set.of("CONFIGURE_PLATFORM"));
        put(writer.token(), "/__api/v1/app/log-levels/mx.quest.activitytest", "{\"level\":\"INFO\"}");
        put(writer.token(), "/__api/v1/app/log-levels/mx.quest.activitytest", "{\"level\":null}");

        String auditor = token("auditor", Set.of("VIEW_AUDIT"));
        String actor = "api:" + writer.record().id();
        HttpResponse<String> page = get(auditor, "/__api/v1/app/activity?actor=" + actor + "&limit=1");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("\"actor\":\"" + actor + "\"", "\"action\":\"platform.log-level-changed\"",
                "mx.quest.activitytest default", "\"truncated\":false");
        String next = page.body().replaceAll(".*\"next\":\"([^\"]+)\".*", "$1");
        // More entries of the same actor arrive between the two pages: they do not push the first page's into it.
        put(writer.token(), "/__api/v1/app/log-levels/mx.quest.activitytest", "{\"level\":\"WARN\"}");
        put(writer.token(), "/__api/v1/app/log-levels/mx.quest.activitytest", "{\"level\":null}");
        HttpResponse<String> second = get(auditor, "/__api/v1/app/activity?actor=" + actor + "&limit=1&cursor=" + next);
        assertThat(second.body()).contains("mx.quest.activitytest INFO", "\"next\":null");
        for (String bad : List.of("1", "abc", "2026-12-23.x", LocalDate.now() + ".1", LocalDate.now() + ".999999999")) {
            HttpResponse<String> refused = get(auditor, "/__api/v1/app/activity?cursor=" + bad);
            assertThat(refused.statusCode()).as(bad + " -> " + refused.body()).isEqualTo(400);
            assertThat(refused.body()).contains("request.invalid-parameter", "\"field\":\"cursor\"");
        }

        HttpResponse<String> csv = get(auditor, "/__api/v1/app/activity.csv?action=log-level");
        assertThat(csv.statusCode()).isEqualTo(200);
        assertThat(csv.headers().firstValue("Content-Type").orElse("")).startsWith("text/csv");
        assertThat(csv.body()).startsWith("time,actor,action,detail\r\n").contains(actor);
        assertThat(csv.headers().firstValue("X-Runway-Audit-Incomplete")).as("every match is in the file").isEmpty();

        HttpResponse<String> badDate = get(auditor, "/__api/v1/app/activity?from=yesterday");
        assertThat(badDate.statusCode()).isEqualTo(400);
        assertThat(badDate.body()).contains("activity.invalid-filter", "\"field\":\"from\"");
        HttpResponse<String> backwards = get(auditor, "/__api/v1/app/activity?from=2026-12-02&to=2026-12-01");
        assertThat(backwards.statusCode()).isEqualTo(400);

        assertThat(get(token("activity-blind", Set.of("READ_SETTINGS")), "/__api/v1/app/activity").statusCode())
                .isEqualTo(403);
    }

    /** Both ways a file can hold fewer rows than match: the row cap, and a log larger than one scan may read. */
    @Test
    void aCsvWithFewerRowsThanMatchSaysSo() throws Exception {
        Path log = external.resolve("activity");
        Files.createDirectories(log);
        Path capped = log.resolve("activity-" + LocalDate.now().minusDays(1) + ".log");
        Path clipped = log.resolve("activity-" + LocalDate.now().minusDays(2) + ".log");
        String auditor = token("csv-auditor", Set.of("VIEW_AUDIT"));
        int max = PlatformActivityOperations.MAX_EXPORT_ROWS;
        try {
            Files.writeString(capped, (LocalDate.now().minusDays(1) + " 10:00:00\ta\tbulk.entry\t\n").repeat(max));
            String bulk = "/__api/v1/app/activity.csv?action=bulk.entry";
            HttpResponse<String> whole = get(auditor, bulk);
            assertThat(whole.body().lines().count()).isEqualTo(max + 1);
            assertThat(whole.headers().firstValue(INCOMPLETE)).as("exactly as many as fit").isEmpty();
            Files.writeString(capped, LocalDate.now().minusDays(1) + " 11:00:00\ta\tbulk.entry\t\n",
                    java.nio.file.StandardOpenOption.APPEND);
            HttpResponse<String> cut = get(auditor, bulk);
            assertThat(cut.body().lines().count()).isEqualTo(max + 1);
            assertThat(cut.headers().firstValue(INCOMPLETE)).as("one more than fit").contains("true");

            String day = LocalDate.now().minusDays(2) + " 10:00:00\ta\t";
            Files.writeString(clipped, day + "rare.entry\t\n"
                    + (day + "noise\t" + "x".repeat(1000) + "\n").repeat(5000) + day + "rare.entry\t\n");
            HttpResponse<String> scanned = get(auditor, "/__api/v1/app/activity.csv?action=rare.entry");
            assertThat(scanned.body().lines().count()).as("the older one was not reached").isEqualTo(2);
            assertThat(scanned.headers().firstValue(INCOMPLETE)).contains("true");
        } finally {
            Files.deleteIfExists(capped);
            Files.deleteIfExists(clipped);
        }
    }

    private static final String INCOMPLETE = "X-Runway-Audit-Incomplete";

    @Test
    void csvCellsCannotRunAsFormulas() {
        assertThat(ApiPlatformActivityController.cell("=SUM(A1)")).isEqualTo("'=SUM(A1)");
        assertThat(ApiPlatformActivityController.cell("-1")).isEqualTo("'-1");
        assertThat(ApiPlatformActivityController.cell("a,b")).isEqualTo("\"a,b\"");
        assertThat(ApiPlatformActivityController.cell("say \"hi\"")).isEqualTo("\"say \"\"hi\"\"\"");
        assertThat(ApiPlatformActivityController.cell(null)).isEmpty();
    }

    @Test
    void bandwidthNeedsItsKey() throws Exception {
        HttpResponse<String> page = get(token("bw", Set.of("VIEW_BANDWIDTH")), "/__api/v1/app/bandwidth");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("\"items\":[");
        assertThat(get(token("bw-blind", Set.of("VIEW_AUDIT")), "/__api/v1/app/bandwidth").statusCode())
                .isEqualTo(403);
    }

    @Test
    void bandwidthPagesHoldWhileTheTrafficChanges() throws Exception {
        for (String site : List.of("bw-a", "bw-b", "bw-c", "bw-d")) {
            bandwidth.record(site, 1, 1000 - site.charAt(3)); // bw-a the busiest, bw-d the quietest
        }
        String token = token("bw-pager", Set.of("VIEW_BANDWIDTH"));
        List<String> read = new java.util.ArrayList<>();
        String cursor = null;
        do {
            String body = get(token, "/__api/v1/app/bandwidth?limit=1" + (cursor == null ? "" : "&cursor=" + cursor))
                    .body();
            java.util.regex.Matcher site = java.util.regex.Pattern.compile("\"siteId\":\"([^\"]+)\"").matcher(body);
            while (site.find()) {
                read.add(site.group(1));
            }
            // The quietest site becomes the busiest between the pages, then the one before it.
            bandwidth.record(read.size() == 1 ? "bw-d" : "bw-c", 1, 1_000_000L * read.size());
            java.util.regex.Matcher next = java.util.regex.Pattern.compile("\"next\":\"([^\"]+)\"").matcher(body);
            cursor = next.find() ? next.group(1) : null;
        } while (cursor != null);
        assertThat(read).doesNotHaveDuplicates().contains("bw-a", "bw-b", "bw-c", "bw-d").isSorted();
    }

    // ---- who -------------------------------------------------------------------------------------------------

    @Test
    void theOperationsRefuseASiteCaller() {
        // The site's own administrator, who holds every permission there is in the site.
        RunwayUserDetails admin = new RunwayUserDetails(siteUsers.findByPrincipalId("acme", "acme-admin").orElseThrow());
        Caller site = Caller.person(admin, "acme");
        for (Runnable call : List.<Runnable>of(
                () -> kernel.list(site),
                () -> kernel.update(site, java.util.Map.of("runway.csp.mode", "off"), Mode.APPLY),
                () -> kernel.adopt(site, "runway.csp.strict-dynamic", Mode.APPLY),
                () -> embeds.list(site),
                () -> embeds.save(site, "x", "X", "https://x.example", List.of("frame-src"), Mode.APPLY),
                () -> embeds.remove(site, "x", Mode.APPLY),
                () -> levels.list(site),
                () -> levels.set(site, "mx.quest.x", "DEBUG", Mode.APPLY),
                () -> records.activity(site, null, null, null, null, null, 10),
                () -> records.bandwidth(site))) {
            assertThatThrownBy(call::run).isInstanceOf(OperationException.class)
                    .hasFieldOrPropertyWithValue("code", "auth.wrong-realm");
        }
        assertThat(platform.get().embedHosts()).noneMatch(host -> host.id().equals("x"));
        assertThat(platform.get().logLevels()).doesNotContainKey("mx.quest.x");
    }

    @Test
    void anOperatorPersonMayNotChange() {
        RunwayUserDetails operator = new RunwayUserDetails(appUsers.findByPrincipalId("app-op").orElseThrow());
        Caller op = Caller.person(operator, null);
        for (Runnable call : List.<Runnable>of(
                () -> kernel.update(op, java.util.Map.of("runway.csp.mode", "off"), Mode.APPLY),
                () -> kernel.adopt(op, "runway.csp.strict-dynamic", Mode.APPLY),
                () -> embeds.save(op, "x", "X", "https://x.example", List.of("frame-src"), Mode.APPLY),
                () -> embeds.remove(op, "x", Mode.APPLY),
                () -> levels.set(op, "mx.quest.x", "DEBUG", Mode.APPLY))) {
            assertThatThrownBy(call::run).isInstanceOf(OperationException.class)
                    .hasFieldOrPropertyWithValue("code", "auth.forbidden");
        }
    }

    // --- helpers ---

    private ApiTokenService.Issued issue(String name, Set<String> keys) {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(master, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, keys, 30,
                List.of()));
    }

    private String token(String name, Set<String> keys) {
        return issue(name, keys).token();
    }

    private HttpResponse<String> get(String token, String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).GET());
    }

    private HttpResponse<String> post(String token, String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody()));
    }

    private HttpResponse<String> delete(String token, String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).DELETE());
    }

    private HttpResponse<String> patch(String token, String path, String json) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json)));
    }

    private HttpResponse<String> put(String token, String path, String json) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(json)));
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + listener.boundPort() + path);
    }
}
