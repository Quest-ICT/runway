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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.platform.PlatformSettingsOperations;
import mx.quest.runway.platform.PlatformSettings;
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
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Platform settings over HTTP on the loopback listener: the read needs a settings key and never returns a secret,
 * a change names only what it changes and is audited by name, the mail secret follows its server, a host-set switch
 * is refused, a dry run saves nothing, and the mail test reports what the mail server said.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiPlatformSettingsEndToEndTest {

    private static final String PW = "Secret-Pass-7";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-settings");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        UserStore users = new UserStore(yaml);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        SiteStore sites = new SiteStore(layout, yaml);
        sites.save(new Site("acme", "Acme", List.of("acme.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
        sites.save(new Site("beta", "Beta", List.of("beta.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(external.resolve("app-users.yml"), new User("app-op", "operator", hash, "Op", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-admin", "acmeadmin", hash, "A", "",
                true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.security.secret-key", () -> "api-settings-test-master-key-0123456789");
        registry.add("runway.compression.gzip.enabled", () -> "true"); // set on the host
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
    private PlatformSettingsStore platform;
    @Autowired
    private PlatformSettingsOperations operations;

    private final HttpClient client = HttpClient.newHttpClient();
    private String reader;
    private String writer;
    private ApiTokenService.Issued writerIssued;

    @BeforeEach
    void reset() {
        platform.update(current -> new PlatformSettings(null, null, null, null, null, null, null, current.settings(),
                current.siteQuotas(), current.embedHosts(), current.logLevels(), current.siteStorageCeilings()));
        reader = issue("settings-reader-" + System.nanoTime(), Set.of("READ_SETTINGS")).token();
        writerIssued = issue("settings-writer-" + System.nanoTime(), Set.of("CONFIGURE_PLATFORM"));
        writer = writerIssued.token();
    }

    @Test
    void readingNeedsASettingsKeyAndNeverReturnsASecret() throws Exception {
        HttpResponse<String> refused = get(issue("settings-blind", Set.of("VIEW_AUDIT")).token(),
                "/__api/v1/app/settings");
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("READ_SETTINGS or CONFIGURE_PLATFORM");

        assertThat(patch(writer, "/__api/v1/app/settings", """
                {"smtp": {"host": "mail.example.test", "port": 587, "auth": true, "username": "mailer",
                          "password": "Very-Secret-Mail-Pw", "from": "noreply@example.test", "starttls": true}}
                """).statusCode()).isEqualTo(200);
        String stored = platform.get().smtp().password();
        assertThat(stored).startsWith("ENC(");

        HttpResponse<String> read = get(reader, "/__api/v1/app/settings");
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).contains("\"host\":\"mail.example.test\"", "\"passwordSet\":true",
                "\"configured\":true", "\"defaultPasswordStrength\":", "\"gzipLockedBy\":")
                .doesNotContain("Very-Secret-Mail-Pw", stored, "\"password\":");
    }

    @Test
    void aReaderCannotChange() throws Exception {
        HttpResponse<String> refused = patch(reader, "/__api/v1/app/settings", "{\"nodeName\":\"n1\"}");
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("CONFIGURE_PLATFORM");
        assertThat(platform.get().nodeName()).isNull();
    }

    @Test
    void aChangeNamesOnlyWhatItChangesAndIsAuditedByName() throws Exception {
        HttpResponse<String> saved = patch(writer, "/__api/v1/app/settings",
                "{\"defaultSiteId\":\"beta\",\"nodeName\":\"node-a\",\"passwordStrength\":\"high\"}");
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).contains("\"changed\":[\"default site\",\"password strength\",\"node name\"]",
                "\"applied\":true", "\"defaultSiteId\":\"beta\"", "\"passwordStrength\":\"HIGH\"");
        assertThat(platform.get().defaultSiteId()).isEqualTo("beta");

        HttpResponse<String> again = patch(writer, "/__api/v1/app/settings", "{\"nodeName\":\"node-b\"}");
        assertThat(again.body()).contains("\"changed\":[\"node name\"]");
        assertThat(platform.get().defaultSiteId()).as("an absent field keeps its value").isEqualTo("beta");
        assertThat(platform.get().passwordStrength()).isEqualTo("HIGH");

        String actor = "api:" + writerIssued.record().id();
        assertThat(activity.tail(50)).anyMatch(line -> line.contains(PlatformSettingsOperations.SETTINGS_CHANGED)
                && line.contains(actor) && line.contains("node name") && !line.contains("node-b"));

        HttpResponse<String> cleared = patch(writer, "/__api/v1/app/settings",
                "{\"defaultSiteId\":null,\"passwordStrength\":null}");
        assertThat(cleared.statusCode()).isEqualTo(200);
        assertThat(platform.get().defaultSiteId()).isNull();
        assertThat(platform.get().passwordStrength()).isNull();
    }

    @Test
    void refusedValuesNameTheirField() throws Exception {
        HttpResponse<String> site = patch(writer, "/__api/v1/app/settings", "{\"defaultSiteId\":\"nope\"}");
        assertThat(site.statusCode()).isEqualTo(400);
        assertThat(site.body()).contains("\"code\":\"settings.invalid\"", "\"field\":\"defaultSiteId\"", "nope");

        HttpResponse<String> strength = patch(writer, "/__api/v1/app/settings", "{\"passwordStrength\":\"max\"}");
        assertThat(strength.statusCode()).isEqualTo(400);
        assertThat(strength.body()).contains("\"field\":\"passwordStrength\"", "STANDARD, HIGH");

        HttpResponse<String> port = patch(writer, "/__api/v1/app/settings", "{\"smtp\":{\"port\":70000}}");
        assertThat(port.statusCode()).isEqualTo(400);
        assertThat(port.body()).contains("\"field\":\"smtp.port\"");

        HttpResponse<String> unknown = patch(writer, "/__api/v1/app/settings", "{\"nodename\":\"x\"}");
        assertThat(unknown.statusCode()).isEqualTo(400);
        assertThat(unknown.body()).contains("request.unknown-field", "nodeName");

        HttpResponse<String> nested = patch(writer, "/__api/v1/app/settings", "{\"smtp\":{\"pass\":\"x\"}}");
        assertThat(nested.statusCode()).isEqualTo(400);
        assertThat(nested.body()).contains("request.unknown-field", "smtp.pass");

        HttpResponse<String> type = patch(writer, "/__api/v1/app/settings",
                "{\"compression\":{\"enabled\":\"yes\"}}");
        assertThat(type.statusCode()).isEqualTo(400);
        assertThat(type.body()).contains("request.invalid-field");
        assertThat(platform.get().nodeName()).as("nothing saved by a refused change").isNull();
    }

    @Test
    void aSwitchTheServerSetsIsRefusedAndTheOthersApply() throws Exception {
        HttpResponse<String> locked = patch(writer, "/__api/v1/app/settings", "{\"compression\":{\"gzip\":false}}");
        assertThat(locked.statusCode()).isEqualTo(409);
        assertThat(locked.body()).contains("settings.locked-by-host", "compression.gzip");
        assertThat(patch(writer, "/__api/v1/app/settings", "{\"compression\":{\"gzip\":null}}").statusCode())
                .as("null drops a stored value even for a switch the server sets").isEqualTo(200);

        HttpResponse<String> free = patch(writer, "/__api/v1/app/settings", "{\"compression\":{\"brotli\":false}}");
        assertThat(free.statusCode()).isEqualTo(200);
        assertThat(platform.get().brotliEnabled()).isFalse();
        assertThat(free.body()).contains("\"brotli\":false", "\"gzip\":true");
        patch(writer, "/__api/v1/app/settings", "{\"compression\":{\"brotli\":null}}");
        assertThat(platform.get().brotliEnabled()).as("null returns it to the server's default").isNull();
        patch(writer, "/__api/v1/app/settings", "{\"compression\":{\"brotli\":false,\"gzip\":false}}");
        patch(writer, "/__api/v1/app/settings", "{\"compression\":null}");
        assertThat(platform.get().brotliEnabled()).as("all three return to the default").isNull();
        assertThat(platform.get().gzipEnabled()).isNull();
    }

    @Test
    void theMailPasswordFollowsItsServer() throws Exception {
        patch(writer, "/__api/v1/app/settings", """
                {"smtp": {"host": "mail.example.test", "auth": true, "username": "mailer",
                          "password": "Pw-One-For-Mail", "from": "noreply@example.test"}}
                """);
        String stored = platform.get().smtp().password();

        HttpResponse<String> sameServer = patch(writer, "/__api/v1/app/settings",
                "{\"smtp\":{\"from\":\"other@example.test\"}}");
        assertThat(sameServer.body()).contains("\"cleared\":[]", "\"passwordSet\":true");
        assertThat(platform.get().smtp().password()).isEqualTo(stored);

        HttpResponse<String> moved = patch(writer, "/__api/v1/app/settings",
                "{\"smtp\":{\"host\":\"evil.example.test\"}}");
        assertThat(moved.statusCode()).isEqualTo(200);
        assertThat(moved.body()).contains("\"cleared\":[\"SMTP password\"]", "\"passwordSet\":false");
        assertThat(platform.get().smtp().password()).isNull();

        // Turning TLS off drops the password too: it was given for an encrypted connection.
        patch(writer, "/__api/v1/app/settings", "{\"smtp\":{\"host\":\"mail.example.test\",\"starttls\":true,"
                + "\"password\":\"Pw-Two-For-Mail\"}}");
        assertThat(platform.get().smtp().password()).isNotNull();
        HttpResponse<String> plain = patch(writer, "/__api/v1/app/settings",
                "{\"smtp\":{\"starttls\":false,\"ssl\":false}}");
        assertThat(plain.body()).contains("\"cleared\":[\"SMTP password\"]");
        assertThat(platform.get().smtp().password()).isNull();

        // The sign-in method is one of two, in any case; anything else is refused and nothing changes.
        HttpResponse<String> typo = patch(writer, "/__api/v1/app/settings", "{\"smtp\":{\"authMethod\":\"oauth\"}}");
        assertThat(typo.statusCode()).isEqualTo(400);
        assertThat(typo.body()).contains("smtp.authMethod");
        assertThat(patch(writer, "/__api/v1/app/settings", "{\"smtp\":{\"authMethod\":\"Password\"}}")
                .statusCode()).isEqualTo(200);

        HttpResponse<String> removed = patch(writer, "/__api/v1/app/settings", "{\"smtp\":null}");
        assertThat(removed.statusCode()).isEqualTo(200);
        assertThat(removed.body()).contains("\"smtp\":null");
        assertThat(platform.get().smtp()).isNull();
    }

    @Test
    void aDryRunReportsButSavesAndAuditsNothing() throws Exception {
        HttpResponse<String> dry = patch(writer, "/__api/v1/app/settings?dryRun=true", "{\"nodeName\":\"dry-node\"}");
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(dry.body()).contains("\"changed\":[\"node name\"]", "\"applied\":false", "\"nodeName\":null");
        assertThat(platform.get().nodeName()).isNull();
        String actor = "api:" + writerIssued.record().id();
        assertThat(activity.tail(200)).noneMatch(line -> line.contains(actor));

        HttpResponse<String> dryInvalid = patch(writer, "/__api/v1/app/settings?dryRun=true",
                "{\"defaultSiteId\":\"nope\"}");
        assertThat(dryInvalid.statusCode()).as("a dry run checks like a real change").isEqualTo(400);
    }

    @Test
    void theMailTestSaysWhatHappened() throws Exception {
        HttpResponse<String> unset = post(writer, "/__api/v1/app/settings/test-email", "{}");
        assertThat(unset.statusCode()).isEqualTo(409);
        assertThat(unset.body()).contains("mail.not-configured");

        // Port 1 on loopback: nothing listens, so the send fails fast.
        patch(writer, "/__api/v1/app/settings",
                "{\"smtp\":{\"host\":\"127.0.0.1\",\"port\":1,\"from\":\"noreply@example.test\"}}");
        HttpResponse<String> dry = post(writer, "/__api/v1/app/settings/test-email?dryRun=true",
                "{\"to\":\"ops@example.test\"}");
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(dry.body()).contains("\"to\":\"ops@example.test\"", "\"sent\":false");

        HttpResponse<String> failed = post(writer, "/__api/v1/app/settings/test-email", null);
        assertThat(failed.statusCode()).isEqualTo(422);
        assertThat(failed.body()).contains("mail.send-failed");

        HttpResponse<String> blind = post(reader, "/__api/v1/app/settings/test-email?dryRun=true", null);
        assertThat(blind.statusCode()).isEqualTo(403);
    }

    @Test
    void aSiteCallerReachesNone() throws Exception {
        RunwayUserDetails siteAdmin = new RunwayUserDetails(siteUsers.findByPrincipalId("acme", "acme-admin")
                .orElseThrow());
        String siteToken = tokens.issue(siteAdmin, new ApiTokenService.IssueRequest("site-settings", Realm.TENANT,
                "acme", Set.of("READ_SITE_SETTINGS"), 30, List.of())).token();
        assertThat(get(siteToken, "/__api/v1/app/settings").statusCode()).isEqualTo(403);
        Caller person = Caller.person(siteAdmin, "acme");
        assertThatThrownBy(() -> operations.read(person)).isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "auth.wrong-realm");
    }

    @Test
    void anOperatorPersonMayNotChangeButTheMasterMay() {
        RunwayUserDetails operator = new RunwayUserDetails(appUsers.findByPrincipalId("app-op").orElseThrow());
        PlatformSettingsOperations.Change change = new PlatformSettingsOperations.Change(Patch.keep(), Patch.keep(),
                Patch.of("by-person"), Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep());
        assertThatThrownBy(() -> operations.update(Caller.person(operator, null), change, Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "auth.forbidden");
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        assertThat(operations.update(Caller.person(master, null), change, Mode.APPLY).changed())
                .containsExactly("node name");
        assertThat(activity.tail(20)).anyMatch(line -> line.contains(PlatformSettingsOperations.SETTINGS_CHANGED)
                && line.contains("root") && !line.contains("via=api"));
    }

    // --- helpers ---

    private ApiTokenService.Issued issue(String name, Set<String> keys) {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(master, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, keys, 30,
                List.of()));
    }

    private HttpResponse<String> get(String token, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).GET()
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patch(String token, String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String token, String path, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token);
        if (json == null) {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + listener.boundPort() + path);
    }
}
