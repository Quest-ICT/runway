package mx.quest.runway.api.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.job.ApiJob;
import mx.quest.runway.api.job.ApiJobScheduler;
import mx.quest.runway.api.token.ApiTokenService;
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

/** Upload sessions and job reads over HTTP on the loopback listener. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "runway.api.max-upload-bytes.site-template=1000")
class UploadEndToEndTest {

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-uploads");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        for (String id : List.of("acme", "beta")) {
            new SiteStore(layout, yaml).save(new Site(id, id, List.of(id + ".test"), Locale.ENGLISH,
                    List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
            new UserStore(yaml).save(layout.siteDir(id).resolve("users.yml"), new User(id + "-admin", id + "admin",
                    PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Pw-12345"), "A", "", true, false,
                    Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        }
        new UserStore(yaml).save(external.resolve("app-users.yml"), new User("app-master", "root",
                PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Pw-12345"), "Root", "", true, true,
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
    private SiteUserStore siteUsers;
    @Autowired
    private UploadService uploads;
    @Autowired
    private ApiJobScheduler scheduler;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void aFileArrivesInChunksOutOfOrderIsCheckedAndCanBeConsumed() throws Exception {
        String token = token("uploader", Set.of("RESTORE_SITES"));
        byte[] file = new byte[300_000];
        new Random(7).nextBytes(file);
        String id = open(token, "backup", file.length, sha256(file));

        assertThat(chunk(token, id, file, 200_000, 299_999).statusCode()).isEqualTo(200);
        HttpResponse<String> early = post(token, "/__api/v1/app/uploads/" + id + "/complete", "");
        assertThat(early.statusCode()).isEqualTo(409);
        assertThat(early.body()).contains("\"code\":\"upload.incomplete\"", "\"missing\":[\"0-199999\"]");

        assertThat(chunk(token, id, file, 0, 199_999).body()).contains("\"received\":[\"0-299999\"]");
        HttpResponse<String> done = post(token, "/__api/v1/app/uploads/" + id + "/complete", "");
        assertThat(done.statusCode()).isEqualTo(200);
        assertThat(done.body()).contains("\"complete\":true");

        Path consumed = uploads.consume(tokenId(token), "platform", null, id, "backup");
        assertThat(Files.readAllBytes(consumed)).isEqualTo(file);
        assertThatThrownBy(() -> uploads.consume(tokenId(token), "platform", null, id, "plugin"))
                .isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("code", "upload.wrong-kind");
        assertThat(get(token, "/__api/v1/app/uploads/" + id).statusCode()).as("until it is deleted").isEqualTo(200);
        uploads.delete(id);
        assertThat(get(token, "/__api/v1/app/uploads/" + id).statusCode()).isEqualTo(404);
    }

    @Test
    void aWrongChecksumIsRefusedAtCompletion() throws Exception {
        String token = token("checksum", Set.of("RESTORE_SITES"));
        byte[] file = "hello".getBytes();
        String id = open(token, "backup", file.length, "0".repeat(64));
        chunk(token, id, file, 0, 4);
        HttpResponse<String> done = post(token, "/__api/v1/app/uploads/" + id + "/complete", "");
        assertThat(done.statusCode()).isEqualTo(422);
        assertThat(done.body()).contains("upload.checksum-mismatch");
    }

    @Test
    void openingNeedsTheConsumingPermissionAndRespectsTheKindsCap() throws Exception {
        String reader = token("no-restore", Set.of("VIEW_TENANCIES"));
        HttpResponse<String> refused = post(reader, "/__api/v1/app/uploads",
                "{\"kind\":\"backup\",\"size\":10,\"sha256\":\"" + "a".repeat(64) + "\"}");
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("RESTORE_SITES or CREATE_SITES");

        String styles = token("styles", Set.of("MANAGE_STYLES"));
        HttpResponse<String> tooBig = post(styles, "/__api/v1/app/uploads",
                "{\"kind\":\"site-template\",\"size\":1001,\"sha256\":\"" + "a".repeat(64) + "\"}");
        assertThat(tooBig.statusCode()).isEqualTo(413);
        assertThat(tooBig.body()).contains("upload.too-large", "runway.api.max-upload-bytes.site-template");

        HttpResponse<String> wrongKind = post(styles, "/__api/v1/app/uploads",
                "{\"kind\":\"document\",\"size\":10,\"sha256\":\"" + "a".repeat(64) + "\"}");
        assertThat(wrongKind.statusCode()).isEqualTo(400);
        assertThat(wrongKind.body()).contains("upload.invalid-kind");
    }

    @Test
    void anotherTokenCannotSeeOrSendToAnUpload() throws Exception {
        String owner = token("owner", Set.of("RESTORE_SITES"));
        String other = token("other", Set.of("RESTORE_SITES"));
        String id = open(owner, "backup", 5, "a".repeat(64));
        assertThat(get(owner, "/__api/v1/app/uploads/" + id).statusCode()).as("its own token reads it").isEqualTo(200);
        assertThat(get(other, "/__api/v1/app/uploads/" + id).statusCode()).isEqualTo(404);
        assertThat(chunk(other, id, "hello".getBytes(), 0, 4).statusCode()).isEqualTo(404);
    }

    @Test
    void aCompleteUploadIsReadUsedAndDeletedOnlyByTheTokenThatOpenedIt() throws Exception {
        String owner = token("complete-owner", Set.of("RESTORE_SITES"));
        String other = token("complete-other", Set.of("RESTORE_SITES"));
        byte[] file = "hello".getBytes();
        String id = open(owner, "backup", file.length, sha256(file));
        String path = "/__api/v1/app/uploads/" + id;
        assertThat(get(owner, path).body()).contains("\"id\":\"" + id + "\"", "\"received\":[]",
                "\"complete\":false");
        assertThat(chunk(owner, id, file, 0, 4).statusCode()).isEqualTo(200);
        assertThat(get(owner, path).body()).contains("\"received\":[\"0-4\"]");
        assertThat(post(other, path + "/complete", "").statusCode()).isEqualTo(404);
        assertThat(post(owner, path + "/complete", "").statusCode()).isEqualTo(200);

        assertThatThrownBy(() -> uploads.consume(tokenId(other), "platform", null, id, "backup"))
                .isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("code", "upload.not-found");
        assertThatThrownBy(() -> uploads.consume(tokenId(owner), "site", "acme", id, "backup"))
                .as("nor in the other realm").isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("code", "upload.not-found");
        assertThat(get(other, path).statusCode()).isEqualTo(404);
        assertThat(delete(other, path).statusCode()).isEqualTo(404);

        HttpResponse<String> read = get(owner, path);
        assertThat(read.statusCode()).as("the others changed nothing").isEqualTo(200);
        assertThat(read.body()).contains("\"complete\":true");
        assertThat(Files.readAllBytes(uploads.consume(tokenId(owner), "platform", null, id, "backup")))
                .isEqualTo(file);
        assertThat(delete(owner, path).statusCode()).isEqualTo(204);
        assertThat(get(owner, path).statusCode()).isEqualTo(404);
    }

    @Test
    void aSiteTokenReadsItsOwnUploadAndNoOtherTokenDoes() throws Exception {
        String owner = siteToken("acme", "site-owner");
        String id = open(owner, "/__api/v1/sites/acme/uploads", "backup", 5, "a".repeat(64));
        String path = "/__api/v1/sites/acme/uploads/" + id;
        HttpResponse<String> read = get(owner, path);
        assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
        assertThat(read.body()).contains("\"id\":\"" + id + "\"", "\"complete\":false");
        assertThat(get(siteToken("acme", "site-other"), path).statusCode()).isEqualTo(404);
        assertThat(get(siteToken("beta", "beta-other"), "/__api/v1/sites/beta/uploads/" + id).statusCode())
                .isEqualTo(404);
        assertThat(get(token("platform-other", Set.of("RESTORE_SITES")), "/__api/v1/app/uploads/" + id).statusCode())
                .isEqualTo(404);
    }

    @Test
    void aBadRangeAndAShortBodyAreRefused() throws Exception {
        String token = token("ranges", Set.of("RESTORE_SITES"));
        String id = open(token, "backup", 10, "a".repeat(64));
        HttpResponse<String> outside = send(token, "PUT", "/__api/v1/app/uploads/" + id, "bytes 5-12/10",
                new byte[8]);
        assertThat(outside.statusCode()).isEqualTo(400);
        assertThat(outside.body()).contains("upload.invalid-range");
        HttpResponse<String> shortBody = send(token, "PUT", "/__api/v1/app/uploads/" + id, "bytes 0-9/10",
                new byte[4]);
        assertThat(shortBody.statusCode()).isEqualTo(400);
        assertThat(shortBody.body()).contains("upload.short-chunk");
    }

    @Test
    void aTokenReadsTheJobsItsPermissionCovers() throws Exception {
        String restorer = token("job-reader", Set.of("RESTORE_SITES"));
        String viewer = token("job-blind", Set.of("VIEW_TENANCIES"));
        ApiJob job = scheduler.submit("site.restore", "platform", "acme", tokenId(restorer), "RESTORE_SITES",
                ApiJobScheduler.Lane.site("acme"), id -> Map.of("ok", true));
        HttpResponse<String> read = awaitEnded(restorer, job.id());
        assertThat(read.body()).contains("\"state\":\"succeeded\"", "\"report\":{\"ok\":true}")
                .doesNotContain("tokenId", "owner", "permission");
        assertThat(get(viewer, "/__api/v1/app/jobs/" + job.id()).statusCode()).isEqualTo(404);
        assertThat(get(restorer, "/__api/v1/app/jobs?limit=1").body()).contains(job.id());
        assertThat(get(viewer, "/__api/v1/app/jobs").body()).doesNotContain(job.id());
    }

    // --- helpers ---

    private String token(String name, Set<String> keys) {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(master, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, keys, 30,
                List.of())).token();
    }

    private static String tokenId(String token) {
        return token.substring(4, 16);
    }

    private String siteToken(String site, String name) {
        RunwayUserDetails admin = new RunwayUserDetails(siteUsers.findByPrincipalId(site, site + "-admin")
                .orElseThrow());
        return tokens.issue(admin, new ApiTokenService.IssueRequest(name, Realm.TENANT, site, Set.of("RESTORE_SITE"),
                30, List.of())).token();
    }

    private String open(String token, String kind, long size, String sha) throws Exception {
        return open(token, "/__api/v1/app/uploads", kind, size, sha);
    }

    private String open(String token, String path, String kind, long size, String sha) throws Exception {
        HttpResponse<String> opened = post(token, path,
                "{\"kind\":\"" + kind + "\",\"size\":" + size + ",\"sha256\":\"" + sha + "\"}");
        assertThat(opened.statusCode()).as(opened.body()).isEqualTo(201);
        return opened.body().replaceAll(".*\"id\":\"(u_[A-Za-z0-9]+)\".*", "$1");
    }

    private HttpResponse<String> chunk(String token, String id, byte[] file, int first, int last) throws Exception {
        return send(token, "PUT", "/__api/v1/app/uploads/" + id, "bytes " + first + "-" + last + "/" + file.length,
                Arrays.copyOfRange(file, first, last + 1));
    }

    private HttpResponse<String> send(String token, String method, String path, String range, byte[] body)
            throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/octet-stream").header("Content-Range", range)
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String token, String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String token, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).GET()
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> delete(String token, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).DELETE()
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> awaitEnded(String token, String jobId) throws Exception {
        for (int i = 0; i < 200; i++) {
            HttpResponse<String> response = get(token, "/__api/v1/app/jobs/" + jobId);
            String body = response.body();
            if (body.contains("\"state\":\"succeeded\"") || body.contains("\"state\":\"failed\"")) {
                return response;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("job did not end");
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + listener.boundPort() + path);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
