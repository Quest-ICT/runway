package mx.quest.runway.api;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.Filter;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The admin API's transport on a real Jetty: the loopback listener serves the API
 * and nothing else, marks what arrives on it, and every refusal on {@code /__api} is a problem document on both
 * listeners.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiTransportEndToEndTest {

    /** Set by {@link MarkProbe} on every response: whether the request carried the listener mark. */
    static final String PROBE_HEADER = "X-Test-Api-Listener";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-transport");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        new SiteStore(layout, yaml).save(new Site("acme", "Acme", List.of("localhost"),
                Locale.ENGLISH, List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        // ACTIVE mode (a pinned app master), so the realm chains apply rather than the first-run wizard.
        new UserStore(yaml).save(external.resolve("app-users.yml"),
                new User("app-master", "root", PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("App-Secret-7"),
                        "Root", "", true, true, Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @TestConfiguration
    static class MarkProbe {
        /** Outermost, so it stamps the header before any filter or chain answers. */
        @Bean
        FilterRegistrationBean<Filter> apiListenerProbe() {
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>((request, response, chain) -> {
                ((jakarta.servlet.http.HttpServletResponse) response).setHeader(PROBE_HEADER,
                        Boolean.toString(ApiListener.arrivedOn(request)));
                chain.doFilter(request, response);
            });
            registration.setOrder(Integer.MIN_VALUE);
            return registration;
        }
    }

    @LocalServerPort
    private int publicPort;

    @Autowired
    private ApiListener listener;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void theListenerIsBoundOnLoopbackOnAPortOfItsOwn() {
        assertThat(listener.enabled()).isTrue();
        assertThat(listener.boundPort()).isPositive().isNotEqualTo(publicPort);
    }

    @Test
    void theListenerServesNothingButTheApi() throws Exception {
        for (String path : List.of("/", "/__app", "/app/login", "/actuator/health", "/__admin", "/robots.txt",
                "/__apix")) {
            HttpResponse<String> response = get(listener.boundPort(), path);
            assertThat(response.statusCode()).as(path).isEqualTo(404);
            assertThat(response.body()).as(path).isEmpty();
            assertThat(response.headers().firstValue(PROBE_HEADER)).as("%s never reaches the application", path)
                    .isEmpty();
        }
    }

    @Test
    void aDotSegmentCannotLeaveTheApiOnTheListener() throws Exception {
        // Sent byte for byte, so no client-side normalisation hides the attempt.
        String api = rawGet("/__api/v1/app/about");
        assertThat(api).as("positive control: what reaches the application shows the header in this very form")
                .startsWith("HTTP/1.1 401").contains("\r\n" + PROBE_HEADER + ": true\r\n");
        // Resolved to a path outside the API: the listener's own empty answer, before the application.
        for (String path : List.of("/__api/../__app", "/__api/v1/../../__app")) {
            assertThat(rawGet(path)).as(path).startsWith("HTTP/1.1 404").doesNotContain(PROBE_HEADER)
                    .contains("\r\nContent-Length: 0\r\n");
        }
        // Ambiguous: refused by the server as a bad request, before the application too.
        for (String path : List.of("/__api/%2e%2e/__app", "/__api/..;x=y/__app", "/__api/..%2f__app")) {
            assertThat(rawGet(path)).as(path).startsWith("HTTP/1.1 400").doesNotContain(PROBE_HEADER);
        }
    }

    private String rawGet(String path) throws IOException {
        return raw(listener.boundPort(), "GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
    }

    @Test
    void anApiCallOnTheListenerIsMarkedAndRefusedWithAProblemWithoutAToken() throws Exception {
        HttpResponse<String> response = get(listener.boundPort(), "/__api/v1/app/about");
        assertThat(response.headers().firstValue(PROBE_HEADER)).contains("true");
        assertUnauthenticatedProblem(response);
    }

    @Test
    void anApiCallOnThePublicListenerIsNotMarkedEvenFromLoopback() throws Exception {
        // The client is 127.0.0.1 here too: "local" is the listener, never the client address.
        HttpResponse<String> response = get(publicPort, "/__api/v1/app/about");
        assertThat(response.headers().firstValue(PROBE_HEADER)).contains("false");
        assertUnauthenticatedProblem(response);
    }

    @Test
    void anUnknownApiPathIsAProblemToo() throws Exception {
        assertUnauthenticatedProblem(get(listener.boundPort(), "/__api/v1/nothing-here"));
    }

    @Test
    void theApiCreatesNoSession() throws Exception {
        HttpResponse<String> response = get(publicPort, "/__api/v1/sites/acme/backups");
        assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
    }

    private static void assertUnauthenticatedProblem(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(response.headers().firstValue("WWW-Authenticate")).hasValueSatisfying(
                value -> assertThat(value).startsWith("Bearer"));
        assertThat(response.headers().firstValue("Cache-Control")).hasValueSatisfying(
                value -> assertThat(value).contains("no-store"));
        assertThat(response.body()).contains("\"code\":\"auth.required\"");
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String raw(int port, String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
