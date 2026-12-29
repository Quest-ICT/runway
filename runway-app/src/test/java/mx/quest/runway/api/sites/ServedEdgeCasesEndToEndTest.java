package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** Answers at the edges of what a site serves, read raw from the socket: no body where none belongs, no header lost. */
class ServedEdgeCasesEndToEndTest extends SiteApiTestBase {

    private static final int SIZE = 300_000;

    private void bigFile() throws Exception {
        Path folder = Files.createDirectories(layout.siteDir("acme").resolve("static"));
        Files.writeString(folder.resolve("big.bin"), "x".repeat(SIZE));
    }

    private static String head(Answer answer) {
        return answer.text().substring(0, answer.text().indexOf("\r\n\r\n"));
    }

    private static int bodyLength(Answer answer) {
        return answer.text().length() - answer.text().indexOf("\r\n\r\n") - 4;
    }

    private static TreeSet<String> headerNames(Answer answer) {
        TreeSet<String> names = new TreeSet<>();
        Arrays.stream(head(answer).split("\r\n")).skip(1)
                .forEach(l -> names.add(l.substring(0, l.indexOf(':')).toLowerCase(Locale.ROOT)));
        return names;
    }

    @Test
    void aRangeOutsideTheFileGets416AndNoFile() throws Exception {
        bigFile();
        Answer answer = visit("acme", "GET", "/static/big.bin", "Range: bytes=" + SIZE + "-\r\n");
        assertThat(answer.status()).isEqualTo(416);
        assertThat(head(answer)).containsIgnoringCase("Content-Range: bytes */" + SIZE);
        assertThat(bodyLength(answer)).as("no part of the file").isZero();
        Answer part = visit("acme", "GET", "/static/big.bin", "Range: bytes=0-9\r\n");
        assertThat(part.status()).as("positive control").isEqualTo(206);
        assertThat(bodyLength(part)).isEqualTo(10);
    }

    @Test
    void aHeadOfALargeFileCarriesEveryHeaderOfItsGet() throws Exception {
        bigFile();
        Answer get = visit("acme", "/static/big.bin");
        Answer head = visit("acme", "HEAD", "/static/big.bin", "");
        assertThat(headerNames(get)).contains("x-frame-options", "x-content-type-options");
        assertThat(headerNames(head)).containsAll(headerNames(get));
        assertThat(head(head)).containsIgnoringCase("Content-Length: " + SIZE);
        assertThat(bodyLength(head)).isZero();
        Answer part = visit("acme", "HEAD", "/static/big.bin", "Range: bytes=0-99999\r\n");
        assertThat(headerNames(part)).contains("x-frame-options", "x-content-type-options");
        assertRange(part, "bytes 0-99999/" + SIZE, 100_000);
        assertRange(visit("acme", "HEAD", "/static/big.bin", "Range: bytes=" + (SIZE - 10) + "-" + (SIZE + 100_000)
                + "\r\n"), "bytes " + (SIZE - 10) + "-" + (SIZE - 1) + "/" + SIZE, 10);
    }

    /** What a HEAD of one range announces: the values the GET of the same range has, and no body. */
    private static void assertRange(Answer part, String range, long length) {
        assertThat(part.status()).isEqualTo(206);
        assertThat(bodyLength(part)).isZero();
        assertThat(Arrays.stream(head(part).split("\r\n")).map(l -> l.toLowerCase(Locale.ROOT)))
                .contains("content-range: " + range, "content-length: " + length);
    }

    @Test
    void theSitesOwnErrorPageAtLogoutGetsTheSitesPolicy() throws Exception {
        Files.writeString(layout.siteDir("acme").resolve("templates/_404.html"),
                "<!DOCTYPE html><html><head><title>Lost</title></head><body>Our own 404</body></html>");
        Answer missing = visit("acme", "/nowhere");
        assertThat(missing.text()).contains("Our own 404");
        Answer logout = visit("acme", "/logout");
        assertThat(logout.text()).contains("Our own 404");
        assertThat(policy(logout)).isEqualTo(policy(missing)).doesNotContain("nonce-");
        assertThat(policy(visit("acme", "/login"))).as("a page with a nonce keeps its own").contains("nonce-");
    }

    @Test
    void theServersOwnErrorPageRunsNothingAndNamesNothing() throws Exception {
        Answer refused = visit("acme", "/a%2Fb");
        assertThat(refused.status()).isEqualTo(400);
        assertThat(policy(refused)).contains("default-src 'none'");
        assertThat(head(refused)).containsIgnoringCase("X-Content-Type-Options: nosniff");
        assertThat(refused.text()).doesNotContainIgnoringCase("jetty").doesNotContain("a%2Fb");
    }

    /** An API client reads {@code code} from every answer, the ones the web server gives by itself included. */
    @Test
    void theServersOwnRefusalOfAnApiCallIsAProblemDocument() throws Exception {
        for (int at : new int[] {port, listener.boundPort()}) {
            for (String path : List.of("/__api/v1/sites/acme/documents/2024%2Fa.pdf/content", "/__api/v1/x%2Fy")) {
                Answer refused = raw(at, path);
                assertThat(refused.status()).as(at + path).isEqualTo(400);
                assertThat(head(refused)).containsIgnoringCase("Content-Type: application/problem+json")
                        .containsIgnoringCase("Cache-Control: no-store")
                        .containsIgnoringCase("X-Content-Type-Options: nosniff");
                assertThat(refused.text()).contains("\"code\":\"request.rejected\"").doesNotContain("%2F")
                        .doesNotContain("<html");
            }
        }
        assertThat(raw(listener.boundPort(), "/a%2Fb").text()).as("that listener serves the API only")
                .contains("request.rejected");
        assertThat(raw(port, "/a%2Fb").text()).contains("<html");
    }

    private static Answer raw(int at, String path) throws Exception {
        try (java.net.Socket socket = new java.net.Socket("127.0.0.1", at)) {
            socket.setSoTimeout(20_000);
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: acme.test\r\nConnection: close\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String answer = new String(socket.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            return new Answer(Integer.parseInt(answer.split(" ", 3)[1]), answer);
        }
    }

    private static String policy(Answer answer) {
        return Arrays.stream(head(answer).split("\r\n"))
                .filter(l -> l.toLowerCase(Locale.ROOT).startsWith("content-security-policy")).findFirst().orElse("");
    }
}
