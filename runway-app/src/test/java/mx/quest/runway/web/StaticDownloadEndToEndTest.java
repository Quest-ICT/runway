package mx.quest.runway.web;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A site's static files against a real server and the whole filter chain, as a browser asks for them (compression
 * offered): an installer larger than every buffer arrives whole, with its length and without a made-up name, a range of
 * it too, and a style sheet is still compressed.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StaticDownloadEndToEndTest {

    private static final byte[] INSTALLER = new byte[9 * 1024 * 1024 + 7]; // over the page filter's 8 MiB cap
    private static final String CSS = "body { color: #123456; }\n".repeat(400);

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-static-download");
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Static-Test-Secret-9");
        new UserStore(new YamlStore()).save(external.resolve("app-users.yml"),
                new User("app-master", "root", hash, "Root", "", true, true, Realm.APPLICATION,
                        Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        Path files = Files.createDirectories(external.resolve("sites/acme/static"));
        new YamlStore().write(external.resolve("sites/acme/site.yml"), new Site("acme", "Acme", List.of("localhost"),
                Locale.ENGLISH, List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        new Random(7).nextBytes(INSTALLER);
        Files.write(files.resolve("Setup-1.0.exe"), INSTALLER);
        Files.writeString(files.resolve("site.css"), CSS);
        for (int size : new int[] {9000, 20_000, 70_000}) {
            Files.write(files.resolve("f" + size + ".png"), Arrays.copyOf(INSTALLER, size));
        }
        Files.write(files.resolve("f200000.css"), Arrays.copyOf(INSTALLER, 200_000));
        Files.write(files.resolve("big.html"), Arrays.copyOf(INSTALLER, 9 * 1024 * 1024));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @LocalServerPort
    private int port;

    private HttpResponse<byte[]> get(String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Accept-Encoding", "gzip, br");
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse(null);
    }

    @Test
    void anInstallerArrivesWholeWithItsLengthAndNoInventedName() throws Exception {
        HttpResponse<byte[]> response = get("/static/Setup-1.0.exe");

        assertEquals(200, response.statusCode());
        assertArrayEquals(INSTALLER, response.body());
        assertEquals(String.valueOf(INSTALLER.length), header(response, "Content-Length"));
        assertEquals("inline", header(response, "Content-Disposition"), "f.txt is what Spring would add");
        assertEquals(null, header(response, "Content-Encoding"));
    }

    @Test
    void aRangeOfItIsAnsweredWithTheRangesLength() throws Exception {
        HttpResponse<byte[]> response = get("/static/Setup-1.0.exe", "Range", "bytes=100-");

        assertEquals(206, response.statusCode());
        assertArrayEquals(Arrays.copyOfRange(INSTALLER, 100, INSTALLER.length), response.body());
        assertEquals(String.valueOf(INSTALLER.length - 100), header(response, "Content-Length"));
        assertEquals("bytes 100-" + (INSTALLER.length - 1) + "/" + INSTALLER.length, header(response, "Content-Range"));
    }

    @Test
    void aStyleSheetIsStillCompressed() throws Exception {
        HttpResponse<byte[]> response = get("/static/site.css");

        assertEquals("br", header(response, "Content-Encoding"));
        assertTrue(response.body().length < CSS.length() / 4);
        assertEquals(String.valueOf(response.body().length), header(response, "Content-Length"));
        HttpResponse<byte[]> plain = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/static/site.css")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(CSS, new String(plain.body(), StandardCharsets.UTF_8));
        assertEquals(String.valueOf(CSS.length()), header(plain, "Content-Length"));
    }

    @Test
    void everyFileCarriesTheSecurityHeadersWhateverItsSize() throws Exception {
        for (String path : List.of("/static/site.css", "/static/f9000.png", "/static/f20000.png", "/static/f70000.png",
                "/static/f200000.css", "/static/big.html", "/static/Setup-1.0.exe")) {
            for (String encoding : List.of("gzip, br", "identity")) {
                HttpResponse<byte[]> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path)).header("Accept-Encoding", encoding).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                String what = path + " (" + encoding + ")";
                assertEquals(200, response.statusCode(), what);
                assertEquals("nosniff", header(response, "X-Content-Type-Options"), what);
                assertEquals("SAMEORIGIN", header(response, "X-Frame-Options"), what);
                assertEquals("same-origin", header(response, "Cross-Origin-Opener-Policy"), what);
                assertEquals(String.valueOf(response.body().length), header(response, "Content-Length"), what);
            }
        }
    }

    @Test
    void anErrorAfterTheFirstBytesIsAnsweredAsAnErrorWithItsOwnLength() throws Exception {
        HttpResponse<byte[]> handled = get("/probe/partial");
        assertEquals(503, handled.statusCode());
        assertEquals("sorry", new String(handled.body(), StandardCharsets.UTF_8));
        assertEquals("5", header(handled, "Content-Length"), "not the length of the file that failed");
        assertTrue(header(handled, "Content-Security-Policy-Report-Only") != null, "an HTML answer has its policy");
    }

    @Test
    void anUnexpectedExceptionIsAServerErrorNotAnEmptyPage() throws Exception {
        assertEquals(500, get("/probe/throw").statusCode());
    }

    @org.springframework.boot.test.context.TestConfiguration
    static class Probes {

        @org.springframework.web.bind.annotation.RestController
        static class Probe {

            @org.springframework.web.bind.annotation.GetMapping("/probe/partial")
            void partial(jakarta.servlet.http.HttpServletResponse response) throws IOException {
                response.setContentType("application/octet-stream");
                response.setContentLength(100_000);
                response.getOutputStream().write(new byte[10]);
                throw new java.nio.file.NoSuchFileException("half way");
            }

            @org.springframework.web.bind.annotation.GetMapping("/probe/throw")
            void fail() {
                throw new IllegalStateException("unexpected");
            }

            @org.springframework.web.bind.annotation.ExceptionHandler(java.nio.file.NoSuchFileException.class)
            org.springframework.http.ResponseEntity<String> sorry() {
                return org.springframework.http.ResponseEntity.status(503)
                        .contentType(org.springframework.http.MediaType.TEXT_HTML).body("sorry");
            }
        }
    }
}
