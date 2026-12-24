package mx.quest.runway.api.platform;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.api.upload.UploadService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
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
 * Plugins over HTTP on the loopback listener: the list for any platform token, management under
 * {@code MANAGE_PLUGINS} (enable, disable, retry, uninstall, install from an upload as a job, with dry runs and
 * audit lines), app-level settings (checked, never echoing a secret), and a site's plugin settings and widgets under
 * the site's own keys.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiPluginsEndToEndTest {

    private static final String PW = "Secret-Pass-7";
    private static Path external;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-api-plugins");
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
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-admin", "acmeadmin", hash, "A", "",
                true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        plugin("gadgets", """
                id: gadgets
                name: Gadgets
                version: 1.0.0
                settings:
                  - key: banner
                    type: string
                    default: "hello"
                  - key: limit
                    type: int
                    default: "3"
                    range: "1..10"
                  - key: apiKey
                    type: secret
                siteSettings:
                  - key: greeting
                    type: string
                """);
        plugin("toy", """
                id: toy
                name: Toy
                version: 0.1.0
                """);
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.security.secret-key", () -> "api-plugins-test-master-key-0123456789");
    }

    private static void plugin(String id, String descriptor) throws IOException {
        Path dir = Files.createDirectories(external.resolve("plugins").resolve(id));
        Files.writeString(dir.resolve("plugin.yml"), descriptor);
    }

    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private SiteUserStore siteUsers;
    @Autowired
    private AppActivityLog activity;
    @Autowired
    private UploadService uploads;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void anyPlatformTokenListsThePlugins() throws Exception {
        HttpResponse<String> list = get(token("pl-reader", Set.of("VIEW_AUDIT")), "/__api/v1/app/plugins");
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains("\"id\":\"gadgets\"", "\"id\":\"toy\"", "\"restartRequired\":");
        HttpResponse<String> one = get(token("pl-one", Set.of("VIEW_AUDIT")), "/__api/v1/app/plugins/gadgets");
        assertThat(one.body()).contains("\"name\":\"Gadgets\"", "\"hasSettings\":true");
        assertThat(get(token("pl-404", Set.of("VIEW_AUDIT")), "/__api/v1/app/plugins/nope").statusCode())
                .isEqualTo(404);
    }

    @Test
    void managingNeedsTheCapabilityAndAppliesToTheFolder() throws Exception {
        HttpResponse<String> refused = post(token("pl-blind", Set.of("CONFIGURE_PLATFORM")),
                "/__api/v1/app/plugins/toy/disable", null);
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("MANAGE_PLUGINS");

        ApiTokenService.Issued issued = issue("pl-manager", Set.of("MANAGE_PLUGINS"));
        HttpResponse<String> dry = post(issued.token(), "/__api/v1/app/plugins/toy/disable?dryRun=true", null);
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(Files.readString(descriptor("toy"))).doesNotContain("enabled: false");

        HttpResponse<String> disabled = post(issued.token(), "/__api/v1/app/plugins/toy/disable", null);
        assertThat(disabled.statusCode()).isEqualTo(200);
        assertThat(disabled.body()).contains("\"enabled\":false");
        assertThat(Files.readString(descriptor("toy"))).contains("enabled: false");
        assertThat(post(issued.token(), "/__api/v1/app/plugins/toy/enable", null).body())
                .contains("\"enabled\":true");

        HttpResponse<String> retry = post(issued.token(), "/__api/v1/app/plugins/toy/retry", null);
        assertThat(retry.statusCode()).isEqualTo(200);
        assertThat(retry.body()).contains("\"quarantined\":false");

        String actor = "api:" + issued.record().id();
        assertThat(activity.tail(50)).anyMatch(l -> l.contains("plugin.disabled") && l.contains(actor));
        assertThat(activity.tail(50)).anyMatch(l -> l.contains("plugin.enabled") && l.contains(actor));
        assertThat(post(issued.token(), "/__api/v1/app/plugins/nope/disable", null).statusCode()).isEqualTo(404);
    }

    @Test
    void anUploadedArchiveIsCheckedThenInstalledByAJob() throws Exception {
        ApiTokenService.Issued issued = issue("pl-installer", Set.of("MANAGE_PLUGINS"));
        String empty = upload(issued, zip(null));
        HttpResponse<String> invalid = post(issued.token(), "/__api/v1/app/plugins?dryRun=true",
                "{\"uploadId\":\"" + empty + "\"}");
        assertThat(invalid.statusCode()).isEqualTo(422);
        assertThat(invalid.body()).contains("plugin.invalid", "plugin.yml");

        String good = upload(issued, zip("id: zippy\nname: Zippy\nversion: 2.0.0\n"));
        HttpResponse<String> dry = post(issued.token(), "/__api/v1/app/plugins?dryRun=true",
                "{\"uploadId\":\"" + good + "\"}");
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(dry.body()).contains("\"id\":\"zippy\"", "\"version\":\"2.0.0\"", "\"applied\":false");
        assertThat(external.resolve("plugins").resolve("zippy")).doesNotExist();

        HttpRequest.Builder keyed = HttpRequest.newBuilder(uri("/__api/v1/app/plugins"))
                .header("Authorization", "Bearer " + issued.token()).header("Idempotency-Key", "install-zippy-1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"uploadId\":\"" + good + "\"}"));
        HttpResponse<String> queued = send(keyed);
        assertThat(queued.statusCode()).isEqualTo(202);
        String job = awaitJob(issued.token(), queued.headers().firstValue("Location").orElseThrow());
        assertThat(job).contains("\"state\":\"succeeded\"", "\"id\":\"zippy\"", "\"applied\":true");
        // A retry with the same key, after the job deleted the upload, replays the first answer.
        HttpResponse<String> retried = send(keyed);
        assertThat(retried.statusCode()).as(retried.body()).isEqualTo(202);
        assertThat(retried.headers().firstValue("Location")).isEqualTo(queued.headers().firstValue("Location"));
        assertThat(external.resolve("plugins").resolve("zippy").resolve("plugin.yml")).exists();
        assertThat(activity.tail(50)).anyMatch(l -> l.contains("plugin.installed") && l.contains("zippy v2.0.0")
                && l.contains("api:" + issued.record().id()));

        HttpResponse<String> uninstalled = delete(issued.token(), "/__api/v1/app/plugins/zippy?dryRun=true");
        assertThat(uninstalled.statusCode()).isEqualTo(200);
        assertThat(external.resolve("plugins").resolve("zippy")).exists();
        assertThat(delete(issued.token(), "/__api/v1/app/plugins/zippy").statusCode()).isEqualTo(200);
        assertThat(external.resolve("plugins").resolve("zippy")).doesNotExist();
    }

    @Test
    void appSettingsAreCheckedAndNeverEchoASecret() throws Exception {
        String reader = token("pls-reader", Set.of("READ_SETTINGS"));
        HttpResponse<String> read = get(reader, "/__api/v1/app/plugins/gadgets/settings");
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).contains("\"key\":\"banner\"", "\"value\":\"hello\"", "\"key\":\"apiKey\"",
                "\"secretSet\":false");
        assertThat(patch(reader, "/__api/v1/app/plugins/gadgets/settings", "{\"banner\":\"x\"}").statusCode())
                .isEqualTo(403);

        ApiTokenService.Issued writer = issue("pls-writer", Set.of("CONFIGURE_PLATFORM"));
        HttpResponse<String> saved = patch(writer.token(), "/__api/v1/app/plugins/gadgets/settings",
                "{\"limit\":5,\"apiKey\":\"Plugin-Api-Key-Value\"}");
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).contains("\"value\":\"5\"", "\"secretSet\":true", "\"applied\":true",
                "\"pendingRestart\":[").doesNotContain("Plugin-Api-Key-Value");
        assertThat(get(reader, "/__api/v1/app/plugins/gadgets/settings").body())
                .contains("\"value\":\"hello\"").doesNotContain("Plugin-Api-Key-Value");
        assertThat(activity.tail(50)).anyMatch(l -> l.contains("plugin.settings-changed") && l.contains("gadgets")
                && !l.contains("Plugin-Api-Key-Value") && l.contains("api:" + writer.record().id()));

        HttpResponse<String> range = patch(writer.token(), "/__api/v1/app/plugins/gadgets/settings?dryRun=true",
                "{\"limit\":50}");
        assertThat(range.statusCode()).isEqualTo(400);
        assertThat(range.body()).contains("settings.invalid", "\"field\":\"limit\"");
        HttpResponse<String> unknown = patch(writer.token(), "/__api/v1/app/plugins/gadgets/settings",
                "{\"nope\":1}");
        assertThat(unknown.statusCode()).isEqualTo(404);
        assertThat(unknown.body()).contains("settings.unknown-key");
        HttpResponse<String> dry = patch(writer.token(), "/__api/v1/app/plugins/gadgets/settings?dryRun=true",
                "{\"banner\":\"dry\"}");
        assertThat(dry.body()).contains("\"applied\":false").doesNotContain("\"value\":\"dry\"");
    }

    @Test
    void aSitesPluginSettingsAndWidgetsUseTheSitesKeys() throws Exception {
        RunwayUserDetails siteAdmin = new RunwayUserDetails(siteUsers.findByPrincipalId("acme", "acme-admin")
                .orElseThrow());
        String reader = siteToken(siteAdmin, "sp-reader", Set.of("READ_SITE_SETTINGS"));
        String narrow = siteToken(siteAdmin, "sp-narrow", Set.of("CONFIGURE_SITE"));
        String admin = siteToken(siteAdmin, "sp-admin", Set.of("MANAGE_ROLES"));
        String base = "/__api/v1/sites/acme/plugins/gadgets/settings";

        assertThat(get(reader, base).statusCode()).isEqualTo(200);
        HttpResponse<String> refused = patch(narrow, base, "{\"greeting\":\"hi\"}");
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("MANAGE_ROLES");
        HttpResponse<String> saved = patch(admin, base, "{\"greeting\":\"Hola\"}");
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).contains("\"value\":\"Hola\"");
        assertThat(get(reader, "/__api/v1/sites/acme/plugins/toy/settings").statusCode()).isEqualTo(404);

        HttpResponse<String> widgets = get(narrow, "/__api/v1/sites/acme/widgets");
        assertThat(widgets.statusCode()).isEqualTo(200);
        assertThat(widgets.body()).contains("\"items\":[");
        HttpResponse<String> notConfigurable = get(narrow, "/__api/v1/sites/acme/widgets/nope/main");
        assertThat(notConfigurable.statusCode()).isEqualTo(404);
        assertThat(notConfigurable.body()).contains("widget.not-configurable");
        assertThat(get(siteToken(siteAdmin, "sp-blind", Set.of("EDIT_PAGES")), "/__api/v1/sites/acme/widgets")
                .statusCode()).isEqualTo(403);

        String platform = token("sp-platform", Set.of("CONFIGURE_PLATFORM"));
        assertThat(get(platform, base).statusCode()).as("a platform token is not a site caller").isEqualTo(403);
    }

    // --- helpers ---

    private Path descriptor(String id) {
        return external.resolve("plugins").resolve(id).resolve("plugin.yml");
    }

    private static byte[] zip(String descriptor) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry(descriptor == null ? "README.txt" : "plugin.yml"));
            zip.write((descriptor == null ? "nothing here" : descriptor).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private String upload(ApiTokenService.Issued issued, byte[] content) throws Exception {
        String owner = issued.record().id();
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        String id = uploads.open(owner, "platform", null, "plugin", content.length, sha).id();
        uploads.write(owner, "platform", null, id, "bytes 0-" + (content.length - 1) + "/" + content.length,
                new ByteArrayInputStream(content));
        uploads.complete(owner, "platform", null, id);
        return id;
    }

    private String awaitJob(String token, String location) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (true) {
            HttpResponse<String> job = get(token, location);
            if (!job.body().contains("\"state\":\"queued\"") && !job.body().contains("\"state\":\"running\"")) {
                return job.body();
            }
            assertThat(System.nanoTime()).as("job still running: " + job.body()).isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    private ApiTokenService.Issued issue(String name, Set<String> keys) {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(master, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, keys, 30,
                List.of()));
    }

    private String token(String name, Set<String> keys) {
        return issue(name, keys).token();
    }

    private String siteToken(RunwayUserDetails issuer, String name, Set<String> keys) {
        return tokens.issue(issuer, new ApiTokenService.IssueRequest(name, Realm.TENANT, "acme", keys, 30,
                List.of())).token();
    }

    private HttpResponse<String> get(String token, String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).GET());
    }

    private HttpResponse<String> post(String token, String path, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token);
        return send(json == null ? b.POST(HttpRequest.BodyPublishers.noBody())
                : b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    private HttpResponse<String> patch(String token, String path, String json) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json)));
    }

    private HttpResponse<String> delete(String token, String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).DELETE());
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + listener.boundPort() + path);
    }
}
