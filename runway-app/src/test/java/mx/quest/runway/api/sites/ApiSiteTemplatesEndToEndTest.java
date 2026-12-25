package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.SeedTemplateStore;
import mx.quest.runway.spi.model.Realm;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Site templates over HTTP on the loopback listener: create, rename, edit and reset files,
 * export and import through an upload, delete, the built-in template's protections and the activity lines.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiSiteTemplatesEndToEndTest {

    private static final String BASE = "/__api/v1/app/site-templates";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-templates");
        new UserStore(new mx.quest.runway.storage.YamlStore()).save(external.resolve("app-users.yml"),
                new User("app-master", "root", PasswordEncoders.argon2id(PasswordStrength.STANDARD)
                        .encode("Secret-Pass-7"), "Root", "", true, true, Realm.APPLICATION,
                        Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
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
    private SeedTemplateStore catalog;
    @Autowired
    private AppActivityLog activity;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void everyCallNeedsManageStyles() throws Exception {
        String blind = token("tpl-blind", "VIEW_TENANCIES");
        assertCode(send(blind, "GET", BASE, null), 403, "MANAGE_STYLES");
        assertCode(send(blind, "POST", BASE, "{\"id\":\"nope\"}"), 403, "MANAGE_STYLES");
        assertThat(catalog.templateExists("nope")).isFalse();
    }

    @Test
    void aTemplateIsCreatedEditedResetAndDeleted() throws Exception {
        String token = token("tpl-editor", "MANAGE_STYLES");
        HttpResponse<String> created = send(token, "POST", BASE, "{\"id\":\"brochure\",\"name\":\"Brochure\"}");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(created.body()).contains("\"id\":\"brochure\"", "\"name\":\"_master.html\"");

        HttpResponse<String> saved = send(token, "PUT", BASE + "/brochure/files/index.html",
                "{\"content\":\"<p>Hello</p>\"}");
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        HttpResponse<String> read = send(token, "GET", BASE + "/brochure/files/index.html", null);
        assertThat(read.body()).contains("\"content\":\"<p>Hello</p>\"", "\"overridden\":true");
        assertThat(activity.tail(50)).anyMatch(line -> line.contains("site-template.file-saved")
                && line.contains("brochure/index.html") && line.contains("via=api"));

        assertThat(send(token, "DELETE", BASE + "/brochure/files/index.html", null).body())
                .contains("\"overridden\":false");
        assertThat(catalog.isOverridden("brochure", "index.html")).isFalse();

        HttpResponse<String> renamed = send(token, "PATCH", BASE + "/brochure", "{\"description\":\"For brochures\"}");
        assertThat(renamed.body()).contains("\"name\":\"Brochure\"", "\"description\":\"For brochures\"");

        assertThat(send(token, "DELETE", BASE + "/brochure", null).statusCode()).isEqualTo(200);
        assertThat(catalog.templateExists("brochure")).isFalse();
        assertCode(send(token, "GET", BASE + "/brochure", null), 404, "site-template.not-found");
    }

    @Test
    void theBuiltInTemplateCannotBeDeletedOrRenamed() throws Exception {
        String token = token("tpl-default", "MANAGE_STYLES");
        assertCode(send(token, "DELETE", BASE + "/default", null), 409, "site-template.default-undeletable");
        assertCode(send(token, "PATCH", BASE + "/default", "{\"name\":\"Mine\"}"), 409,
                "site-template.default-name-fixed");
        assertCode(send(token, "PATCH", BASE + "/default?dryRun=true", "{\"name\":\"Mine\"}"), 409,
                "site-template.default-name-fixed");
        assertCode(send(token, "GET", BASE + "/default/files/secret.txt", null), 404, "site-template.no-such-file");
    }

    @Test
    void createRefusalsCarryStableCodes() throws Exception {
        String token = token("tpl-codes", "MANAGE_STYLES");
        assertThat(send(token, "POST", BASE, "{\"id\":\"taken\"}").statusCode()).isEqualTo(201);
        assertCode(send(token, "POST", BASE, "{\"id\":\"taken\"}"), 409, "site-template.exists");
        assertCode(send(token, "POST", BASE, "{\"id\":\"Bad Id\"}"), 400, "site-template.invalid-id");
        assertCode(send(token, "POST", BASE, "{\"id\":\"copy\",\"copyFrom\":\"missing\"}"), 422,
                "site-template.no-source");
        assertThat(send(token, "POST", BASE + "?dryRun=true", "{\"id\":\"drytpl\"}").statusCode()).isEqualTo(201);
        assertThat(catalog.templateExists("drytpl")).isFalse();
    }

    @Test
    void anExportedTemplateImportsThroughAnUpload() throws Exception {
        String token = token("tpl-porter", "MANAGE_STYLES");
        assertThat(send(token, "POST", BASE, "{\"id\":\"source\"}").statusCode()).isEqualTo(201);
        send(token, "PUT", BASE + "/source/files/about.html", "{\"content\":\"<p>About us</p>\"}");
        HttpResponse<byte[]> exported = client.send(HttpRequest.newBuilder(uri(BASE + "/source/export"))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(exported.statusCode()).isEqualTo(200);
        byte[] zip = exported.body();

        HttpResponse<String> opened = send(token, "POST", "/__api/v1/app/uploads", "{\"kind\":\"site-template\","
                + "\"size\":" + zip.length + ",\"sha256\":\"" + HexFormat.of().formatHex(MessageDigest
                .getInstance("SHA-256").digest(zip)) + "\"}");
        assertThat(opened.statusCode()).as(opened.body()).isEqualTo(201);
        String uploadId = opened.body().replaceAll(".*\"id\":\"(u_[A-Za-z0-9]+)\".*", "$1");
        HttpResponse<String> chunk = client.send(HttpRequest.newBuilder(uri("/__api/v1/app/uploads/" + uploadId))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/octet-stream")
                .header("Content-Range", "bytes 0-" + (zip.length - 1) + "/" + zip.length)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(zip)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(chunk.statusCode()).as(chunk.body()).isEqualTo(200);
        assertThat(send(token, "POST", "/__api/v1/app/uploads/" + uploadId + "/complete", "").statusCode())
                .isEqualTo(200);
        assertCode(send(token, "GET", "/__api/v1/app/uploads/" + uploadId, null), 200, "\"complete\":true");

        HttpResponse<String> imported = send(token, "POST", BASE + "/import",
                "{\"id\":\"copied\",\"name\":\"Copied\",\"uploadId\":\"" + uploadId + "\"}");
        assertThat(imported.statusCode()).as(imported.body()).isEqualTo(201);
        assertThat(catalog.readText("copied", "about.html")).isEqualTo("<p>About us</p>");
        assertThat(send(token, "GET", "/__api/v1/app/uploads/" + uploadId, null).statusCode())
                .as("the upload is deleted once imported").isEqualTo(404);
    }

    @Test
    void anImportBeforeTheUploadIsCompleteIsRefusedAndItsKeyStillWorksAfterwards() throws Exception {
        String token = token("tpl-hasty", "MANAGE_STYLES");
        assertThat(send(token, "POST", BASE, "{\"id\":\"hasty-source\"}").statusCode()).isEqualTo(201);
        byte[] zip = client.send(HttpRequest.newBuilder(uri(BASE + "/hasty-source/export"))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofByteArray())
                .body();
        HttpResponse<String> opened = send(token, "POST", "/__api/v1/app/uploads", "{\"kind\":\"site-template\","
                + "\"size\":" + zip.length + ",\"sha256\":\"" + HexFormat.of().formatHex(MessageDigest
                .getInstance("SHA-256").digest(zip)) + "\"}");
        String uploadId = opened.body().replaceAll(".*\"id\":\"(u_[A-Za-z0-9]+)\".*", "$1");
        HttpRequest keyed = HttpRequest.newBuilder(uri(BASE + "/import")).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "import-hasty-1").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"id\":\"hasty\",\"uploadId\":\"" + uploadId + "\"}"))
                .build();
        assertCode(client.send(keyed, HttpResponse.BodyHandlers.ofString()), 409, "upload.not-complete");
        assertCode(send(token, "POST", BASE + "/import", "{\"id\":\"hasty\",\"uploadId\":\"" + uploadId + "\"}"), 409,
                "upload.not-complete");
        assertCode(send(token, "POST", BASE + "/import", "{\"id\":\"hasty\",\"uploadId\":\"u_x\"}"), 404,
                "upload.not-found");

        assertThat(client.send(HttpRequest.newBuilder(uri("/__api/v1/app/uploads/" + uploadId))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/octet-stream")
                .header("Content-Range", "bytes 0-" + (zip.length - 1) + "/" + zip.length)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(zip)).build(), HttpResponse.BodyHandlers.ofString())
                .statusCode()).isEqualTo(200);
        assertThat(send(token, "POST", "/__api/v1/app/uploads/" + uploadId + "/complete", "").statusCode())
                .isEqualTo(200);
        HttpResponse<String> imported = client.send(keyed, HttpResponse.BodyHandlers.ofString());
        assertThat(imported.statusCode()).as(imported.body()).isEqualTo(201);
        assertThat(imported.headers().firstValue("Idempotent-Replayed")).as("run, not replayed").isEmpty();
        assertThat(catalog.templateExists("hasty")).isTrue();
    }

    // --- helpers ---

    private static void assertCode(HttpResponse<String> response, int status, String text) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains(text);
    }

    private String token(String name, String... keys) {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(master, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, Set.of(keys), 30,
                List.of())).token();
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
