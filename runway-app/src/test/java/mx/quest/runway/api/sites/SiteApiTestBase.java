package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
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
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.EditorialLevel;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Two sites, their administrators and calls over HTTP on the API's own listener, for the tests of what a site's token
 * does to its own site: {@code acme} publishes freely, {@code beta} reviews its pages. Both speak English and Spanish.
 *
 * <p>Every test class gets a server and a data folder of its own. The classes share one context configuration, so
 * without {@link DirtiesContext} Spring would hand the same running server from class to class, and a class that
 * leaves a site stricter than it found it would decide whether the next one passes, by the order they happen to run in.
 * Within a class the tests do share the two sites: a test names its own pages, files and tokens, and does not rely on
 * a setting another test may have changed.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
abstract class SiteApiTestBase {

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-site-content");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        UserStore users = new UserStore(yaml);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Secret-Pass-7");
        for (String id : List.of("acme", "beta")) {
            Site site = new Site(id, id, List.of(id + ".test"), Locale.ENGLISH,
                    List.of(Locale.ENGLISH, Locale.forLanguageTag("es")), null, SiteStatus.ACTIVE);
            sites.save(id.equals("beta") ? site.withEditorial(EditorialLevel.REVIEWED) : site);
            users.save(layout.siteDir(id).resolve("users.yml"), new User(id + "-admin", id + "admin", hash, "A", "",
                    true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
            Path templates = Files.createDirectories(layout.siteDir(id).resolve("templates"));
            Files.writeString(templates.resolve("_master.html"), "<!DOCTYPE html><html><head><title>M</title></head>"
                    + "<body><header id=\"site-header\">Head of " + id + "</header><main id=\"content\"></main>"
                    + "<footer id=\"site-footer\">Foot</footer></body></html>");
        }
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    ApiListener listener;
    @Autowired
    ApiTokenService tokens;
    @Autowired
    SiteUserStore siteUsers;
    @Autowired
    StorageLayout layout;
    @LocalServerPort
    int port;
    @MockitoSpyBean
    SiteLogService siteLog;

    final HttpClient client = HttpClient.newHttpClient();
    final tools.jackson.databind.ObjectMapper json = new tools.jackson.databind.ObjectMapper();

    /** A token of {@code site} holding {@code keys}, issued by its administrator. */
    String token(String site, String name, String... keys) {
        RunwayUserDetails admin = new RunwayUserDetails(siteUsers.findByPrincipalId(site, site + "-admin")
                .orElseThrow());
        return tokens.issue(admin, new ApiTokenService.IssueRequest(name, Realm.TENANT, site, Set.of(keys), 30,
                List.of())).token();
    }

    HttpResponse<String> send(String token, String method, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.boundPort()
                + "/__api/v1/sites/" + path)).header("Authorization", "Bearer " + token);
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(body));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Sends and checks the status and one piece of the answer; the answer as JSON. */
    tools.jackson.databind.JsonNode call(String token, String method, String path, String body, int status,
                                         String text) throws Exception {
        HttpResponse<String> response = send(token, method, path, body);
        assertThat(response.statusCode()).as(method + " " + path + ": " + response.body()).isEqualTo(status);
        assertThat(response.body()).contains(text);
        return json.readTree(response.body());
    }

    /** Sends {@code bytes} as a completed upload and answers its id. */
    String upload(String token, String site, String kind, byte[] bytes) throws Exception {
        String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        String id = call(token, "POST", site + "/uploads", "{\"kind\":\"" + kind + "\",\"size\":" + bytes.length
                + ",\"sha256\":\"" + sha + "\"}", 201, "id").at("/id").asString();
        HttpRequest chunk = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.boundPort()
                        + "/__api/v1/sites/" + site + "/uploads/" + id)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/octet-stream")
                .header("Content-Range", "bytes 0-" + (bytes.length - 1) + "/" + bytes.length)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        assertThat(client.send(chunk, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        call(token, "POST", site + "/uploads/" + id + "/complete", null, 200, id);
        return id;
    }

    /** What a visitor of {@code site} gets at {@code path}. */
    Answer visit(String site, String path) {
        return visit(site, "GET", path, "");
    }

    /** {@link #visit(String, String)} with another method, and header lines that each end in a line break. */
    Answer visit(String site, String method, String path, String headers) {
        // The JDK client does not let a caller set Host, so this speaks HTTP itself.
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoTimeout(20_000);
            socket.getOutputStream().write((method + " " + path + " HTTP/1.1\r\nHost: " + site
                    + ".test\r\nConnection: close\r\n" + headers + "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String answer = new String(socket.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            return new Answer(Integer.parseInt(answer.split(" ", 3)[1]), answer);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A raw answer: its status, and its head and body as one text. */
    record Answer(int status, String text) {
    }
}
