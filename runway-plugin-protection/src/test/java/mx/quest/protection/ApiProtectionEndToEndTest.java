package mx.quest.protection;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import mx.quest.runway.RunwayApplication;
import mx.quest.runway.api.ApiDescriptionChecks;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.plugin.PluginManager;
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
import org.eclipse.jetty.server.ConnectionMetaData;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Request;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.jetty.servlet.JettyServletWebServerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The protection group of the admin API over HTTP, on the whole application with this module installed as its
 * essential plugin, called with real API tokens: which keys each call needs, that a site token never reaches the
 * platform's protection and one site's token never reaches another site's, the block rules, the activity lines, and
 * that a block turns the blocked peer away at the edge. The served description lists the group, and meets the checks
 * the kernel's operations do.
 */
@SpringBootTest(classes = RunwayApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ApiProtectionEndToEndTest.PeerFromHeader.class)
class ApiProtectionEndToEndTest {

    private static final String PW = "Secret-Pass-7";
    private static final String APP = "/__api/v1/app/protection";
    private static final String BLOCKS = APP + "/blocks";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static Path external;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-api-protection");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        UserStore users = new UserStore(yaml);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        SiteStore sites = new SiteStore(layout, yaml);
        for (String id : List.of("acme", "bravo")) {
            sites.save(new Site(id, id, List.of(id + ".test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                    SiteStatus.ACTIVE));
            users.save(layout.siteDir(id).resolve("users.yml"), new User(id + "-admin", id + "admin", hash, "A", "",
                    true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        }
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        // This module as the installed essential plugin: its descriptor and resources, its classes on the class path.
        Path plugin = Files.createDirectories(external.resolve("plugins").resolve("protection"));
        Files.copy(Path.of("plugin.yml"), plugin.resolve("plugin.yml"));
        for (String dir : List.of("i18n", "templates")) {
            copyTree(Path.of(dir), plugin.resolve(dir));
        }
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.security.secret-key", () -> "api-protection-test-master-key-0123456789");
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path file : files.toList()) {
                Path target = to.resolve(from.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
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
    private PluginManager plugins;

    @LocalServerPort
    private int port;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    private final HttpClient client = HttpClient.newHttpClient();

    /**
     * Lets a request on the public port say which peer it comes from, below everything Runway does: Jetty itself then
     * renders that peer's address for the application, in its own form.
     */
    @TestConfiguration(proxyBeanMethods = false)
    static class PeerFromHeader {

        @Bean
        WebServerFactoryCustomizer<JettyServletWebServerFactory> peerFromHeader() {
            HttpConfiguration.Customizer customizer = (request, headers) -> {
                String peer = request.getHeaders().get("X-Test-Peer");
                return peer == null ? request : new Request.Wrapper(request) {
                    @Override
                    public ConnectionMetaData getConnectionMetaData() {
                        return new ConnectionMetaData.Wrapper(super.getConnectionMetaData()) {
                            @Override
                            public SocketAddress getRemoteSocketAddress() {
                                return new InetSocketAddress(InetAddress.ofLiteral(peer), 40_000);
                            }
                        };
                    }
                };
            };
            return factory -> factory.addServerCustomizers(server -> {
                for (Connector connector : server.getConnectors()) {
                    connector.getConnectionFactories().forEach(protocol -> {
                        if (protocol instanceof HttpConfiguration.ConnectionFactory http) {
                            http.getHttpConfiguration().addCustomizer(customizer);
                        }
                    });
                }
            });
        }

        /** Shows the address the application sees, and lets the request go on. */
        @Bean
        SeenPeers seenPeers() {
            return new SeenPeers();
        }
    }

    /** The peers' addresses as the servlet API gave them. */
    static final class SeenPeers implements jakarta.servlet.ServletRequestListener {

        private final Set<String> seen = java.util.concurrent.ConcurrentHashMap.newKeySet();

        @Override
        public void requestInitialized(jakarta.servlet.ServletRequestEvent event) {
            seen.add(event.getServletRequest().getRemoteAddr());
        }
    }

    @Autowired
    private SeenPeers peers;

    /**
     * An operator blocks an address as people write it; the peer arrives as Jetty writes it, bracketed and in full;
     * it is refused before any site is looked up, on every page, and served again once unblocked.
     */
    @Test
    void aBlockedIpv6PeerIsRefusedAtTheEdge() throws Exception {
        String master = token("e-master", Set.of("MANAGE_PROTECTION"));
        String peer = "2001:db8:42::7";
        assertThat(from(peer).statusCode()).as("before the block").isNotEqualTo(403);
        assertThat(peers.seen).as("the form the address arrives in").contains("[2001:db8:42:0:0:0:0:7]");

        HttpResponse<String> blocked = post(master, BLOCKS, "{\"ip\":\"2001:DB8:42:0::7\",\"seconds\":0}");
        assertThat(blocked.statusCode()).isEqualTo(200);
        assertThat(blocked.body()).as("the answer names the canonical form").contains("\"ip\":\"" + peer + "\"");
        HttpResponse<String> refused = from(peer);
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("Forbidden");
        assertThat(from("2001:db8:42::8").statusCode()).as("its neighbour").isNotEqualTo(403);

        assertThat(delete(master, BLOCKS + "?ip=" + peer).body()).contains("\"removed\":true");
        assertThat(from(peer).statusCode()).isNotEqualTo(403);
    }

    private HttpResponse<String> from(String peer) throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).header("X-Test-Peer", peer)
                .GET());
    }

    @Test
    void theBlocksComeInPagesWithTheirTotals() throws Exception {
        String master = token("g-master", Set.of("MANAGE_PROTECTION"));
        for (int i = 1; i <= 3; i++) {
            assertThat(post(master, BLOCKS, "{\"ip\":\"2001:db8:77:" + i + "::/64\",\"seconds\":0}").statusCode())
                    .isEqualTo(200);
        }
        try {
            JsonNode first = JSON.readTree(get(master, BLOCKS + "?limit=2&manual=true").body());
            assertThat(first.path("blocks").size()).isEqualTo(2);
            assertThat(first.path("manualTotal").asInt()).isEqualTo(3);
            assertThat(first.path("automaticTotal").asInt()).isZero();
            String next = java.net.URLEncoder.encode(first.path("next").asString(),
                    java.nio.charset.StandardCharsets.UTF_8);
            JsonNode last = JSON.readTree(get(master, BLOCKS + "?limit=2&manual=true&cursor=" + next).body());
            assertThat(last.path("blocks").size()).isEqualTo(1);
            assertThat(last.has("next")).as("absent on the last page").isFalse();
            JsonNode whole = JSON.readTree(get(master, BLOCKS).body());
            assertThat(whole.path("blocks").size()).as("a call as before shows them all").isEqualTo(3);
            assertThat(whole.has("offenders") && whole.has("ended")).isTrue();
        } finally {
            for (int i = 1; i <= 3; i++) {
                delete(master, BLOCKS + "?ip=2001:db8:77:" + i + "::/64");
            }
        }
        for (String bad : List.of("?limit=0", "?limit=501", "?limit=x", "?cursor=junk", "?manual=maybe")) {
            HttpResponse<String> refused = get(master, BLOCKS + bad);
            assertThat(refused.statusCode()).as(bad).isEqualTo(400);
            assertThat(refused.body()).as(bad).contains("request.invalid-parameter");
        }
    }

    @Test
    void theLockoutHasItsRangeAndANullCaptchaKeepsIt() throws Exception {
        String master = token("l-master", Set.of("MANAGE_PROTECTION"));
        String before = get(master, APP).body();
        for (String bad : List.of("{\"maxAttempts\":1}", "{\"lockoutSeconds\":2147483647}",
                "{\"windowSeconds\":99999999999}")) {
            HttpResponse<String> refused = patch(master, APP, bad);
            assertThat(refused.statusCode()).as(bad).isEqualTo(400);
            assertThat(refused.body()).as(bad).contains("protection.invalid-lockout");
        }
        HttpResponse<String> kept = patch(master, APP, "{\"captcha\":null}");
        assertThat(kept.statusCode()).isEqualTo(200);
        assertThat(kept.body()).as("null keeps the CAPTCHA's fields, as documented").isEqualTo(before);
        assertThat(patch(master, APP, "{\"captcha\":{\"scoreThreshold\":null}}").statusCode())
                .as("a score cannot be null, and is not documented as one that can").isEqualTo(400);
    }

    // --- the served description ---

    @Test
    void theServedDescriptionListsThisModulesOperationsAndDescribesThemInFull() throws Exception {
        ObjectNode document = ApiDescriptionChecks.fetch(listener.boundPort(),
                token("d-reader", Set.of("VIEW_APP_DASHBOARD")));
        Map<RequestMappingInfo, HandlerMethod> all = ApiDescriptionChecks.apiHandlers(handlerMapping);
        Map<RequestMappingInfo, HandlerMethod> own = new java.util.LinkedHashMap<>(all);
        own.values().removeIf(handler -> !handler.getBeanType().getPackageName().equals("mx.quest.protection"));
        assertThat(own).as("this module's operations").hasSize(7);

        assertThat(ApiDescriptionChecks.undescribed(own.values())).isEmpty();
        assertThat(ApiDescriptionChecks.problems(document, own)).isEmpty();
        assertThat(document.path("tags").valueStream().map(tag -> tag.path("name").asString()))
                .contains("Protection", "Sites");
        Map<String, Set<String>> operations = Map.of(APP, Set.of("get", "patch"),
                BLOCKS, Set.of("get", "post", "delete"), "/__api/v1/sites/{siteId}/protection", Set.of("get", "patch"));
        operations.forEach((path, methods) -> {
            JsonNode described = document.path("paths").path(path);
            assertThat(Set.copyOf(described.propertyNames())).as(path).isEqualTo(methods);
            methods.forEach(method -> assertThat(described.path(method).path("tags").valueStream()
                    .map(JsonNode::asString)).as(method + " " + path).containsExactly("Protection"));
        });

        // Among this module's types and the kernel's together: one class's fields must never show for another's.
        Map<String, Set<String>> names = ApiDescriptionChecks.schemaNames(all.values());
        assertThat(names).containsKeys("SiteView", "Blocks", "AppProtectionView", "ChangeDoc", "Problem");
        assertThat(ApiDescriptionChecks.shared(names)).as("schema names used by more than one class").isEmpty();
        assertThat(document.path("paths").path(BLOCKS).path("post").path("responses").path("403")
                .path("description").asString()).contains("protection.range-too-wide", "protection.coverage-too-wide");
    }

    @Test
    void theModuleIsInstalledAndItsApiIsServed() throws Exception {
        assertThat(plugins.installed()).anyMatch(p -> "protection".equals(p.id()));
        assertThat(get(token("p-master", Set.of("MANAGE_PROTECTION")), APP).statusCode()).isEqualTo(200);
    }

    @Test
    void readingNeedsAReadKeyAndChangingNeedsAWriteKey() throws Exception {
        String reader = token("p-reader", Set.of("READ_SETTINGS"));
        HttpResponse<String> read = get(reader, APP);
        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.body()).contains("\"maxAttempts\":", "\"secretSet\":");
        assertThat(get(reader, BLOCKS).statusCode()).isEqualTo(200);
        HttpResponse<String> patch = patch(reader, APP, "{\"honeypotEnabled\":false}");
        assertThat(patch.statusCode()).isEqualTo(403);
        assertThat(patch.body()).contains("auth.forbidden", "protection|settings or MANAGE_PROTECTION");
        assertThat(patch.headers().firstValue("Content-Type").orElse(""))
                .as("a refusal is the API's problem document").startsWith(mx.quest.runway.api.ApiProblem.MEDIA_TYPE);
        HttpResponse<String> malformed = patch(reader, APP, "{not json");
        assertThat(malformed.statusCode()).isEqualTo(400);
        assertThat(malformed.body()).contains("request.malformed-body");
        assertThat(post(reader, BLOCKS, "{\"ip\":\"203.0.113.7\"}").statusCode()).isEqualTo(403);
        assertThat(delete(reader, BLOCKS + "?ip=203.0.113.7").statusCode()).isEqualTo(403);

        String blind = token("p-blind", Set.of("CONFIGURE_PLATFORM"));
        assertThat(get(blind, APP).statusCode()).as("a key that is not one of the read keys").isEqualTo(403);
        assertThat(get(blind, BLOCKS).statusCode()).isEqualTo(403);
    }

    @Test
    void aWriteKeyChangesTheSettingsAndTheChangeIsRecorded() throws Exception {
        ApiTokenService.Issued writer = issue("p-writer", Set.of("MANAGE_PROTECTION"));
        HttpResponse<String> saved = patch(writer.token(), APP, "{\"maxAttempts\":7}");
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).contains("\"maxAttempts\":7");
        String actor = "api:" + writer.record().id();
        assertThat(activity.tail(50)).anyMatch(l -> l.contains("protection.settings-changed")
                && l.contains("maxAttempts") && l.contains(actor));
        long lines = activity.tail(200).stream().filter(l -> l.contains("protection.settings-changed")).count();
        assertThat(patch(writer.token(), APP, "{\"maxAttempts\":7}").statusCode()).isEqualTo(200);
        assertThat(activity.tail(200).stream().filter(l -> l.contains("protection.settings-changed")).count())
                .as("a change that changes nothing is not recorded").isEqualTo(lines);

        HttpResponse<String> score = patch(writer.token(), APP, "{\"captcha\":{\"scoreThreshold\":2}}");
        assertThat(score.statusCode()).isEqualTo(400);
        assertThat(score.body()).contains("protection.invalid-score");

        String plugin = token("p-plugin", Set.of("protection|settings"));
        assertThat(patch(plugin, APP, "{\"windowSeconds\":120}").statusCode()).as("the plugin's own key")
                .isEqualTo(200);
    }

    @Test
    void blocksFollowTheRules() throws Exception {
        String plugin = token("b-plugin", Set.of("protection|settings"));
        HttpResponse<String> own = post(plugin, BLOCKS, "{\"ip\":\"127.0.0.1\"}");
        assertThat(own.statusCode()).as("the caller's own address").isEqualTo(409);
        assertThat(own.body()).contains("protection.refused");

        HttpResponse<String> wide = post(plugin, BLOCKS, "{\"ip\":\"10.0.0.0/7\",\"seconds\":0}");
        assertThat(wide.statusCode()).isEqualTo(403);
        assertThat(wide.body()).contains("protection.range-too-wide", "MANAGE_PROTECTION");

        HttpResponse<String> blocked = post(plugin, BLOCKS, "{\"ip\":\"203.0.113.0/24\",\"seconds\":60}");
        assertThat(blocked.statusCode()).isEqualTo(200);
        assertThat(get(plugin, BLOCKS).body()).contains("\"ip\":\"203.0.113.0/24\"");
        assertThat(delete(plugin, BLOCKS + "?ip=203.0.113.0/24").body()).contains("\"removed\":true");

        String master = token("b-master", Set.of("MANAGE_PROTECTION"));
        // The caller comes from IPv4 loopback, so the two IPv6 halves are the ones it could try.
        assertThat(post(master, BLOCKS, "{\"ip\":\"::/1\",\"seconds\":0}").statusCode()).isEqualTo(200);
        HttpResponse<String> half = post(master, BLOCKS, "{\"ip\":\"8000::/1\",\"seconds\":0}");
        assertThat(half.statusCode()).as("the two halves would block everyone").isEqualTo(400);
        assertThat(half.body()).contains("protection.invalid-address", "everyone");
        assertThat(delete(master, BLOCKS + "?ip=::/1").body()).contains("\"removed\":true");

        HttpResponse<String> reason = post(master, BLOCKS, "{\"ip\":\"203.0.113.9\",\"reason\":\""
                + "r".repeat(501) + "\"}");
        assertThat(reason.statusCode()).isEqualTo(400);
        assertThat(reason.body()).contains("protection.invalid-reason");
    }

    @Test
    void aSiteTokenNeverReachesThePlatformOrAnotherSite() throws Exception {
        RunwayUserDetails acmeAdmin = new RunwayUserDetails(siteUsers.findByPrincipalId("acme", "acme-admin")
                .orElseThrow());
        String acme = siteToken(acmeAdmin, "s-acme", Set.of("CONFIGURE_SITE"));
        assertThat(get(acme, APP).statusCode()).as("a site token on the platform's protection").isEqualTo(403);
        assertThat(patch(acme, APP, "{\"honeypotEnabled\":false}").statusCode()).isEqualTo(403);
        assertThat(get(acme, BLOCKS).statusCode()).isEqualTo(403);
        assertThat(post(acme, BLOCKS, "{\"ip\":\"203.0.113.7\"}").statusCode()).isEqualTo(403);

        HttpResponse<String> other = get(acme, "/__api/v1/sites/bravo/protection");
        assertThat(other.statusCode()).as("site A's token on site B").isEqualTo(403);
        assertThat(patch(acme, "/__api/v1/sites/bravo/protection", "{\"honeypotEnabled\":false}").statusCode())
                .isEqualTo(403);
        assertThat(Files.exists(external.resolve("sites").resolve("bravo").resolve("plugins")
                .resolve("protection.yml"))).as("site B is untouched").isFalse();

        assertThat(get(acme, "/__api/v1/sites/acme/protection").statusCode()).isEqualTo(200);
        HttpResponse<String> saved = patch(acme, "/__api/v1/sites/acme/protection",
                "{\"captcha\":{\"siteKey\":\"acme-key\"}}");
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body()).contains("\"siteKey\":\"acme-key\"");
        HttpResponse<String> lockout = patch(acme, "/__api/v1/sites/acme/protection", "{\"maxAttempts\":3}");
        assertThat(lockout.statusCode()).isEqualTo(400);

        String reader = siteToken(acmeAdmin, "s-reader", Set.of("READ_SITE_SETTINGS"));
        assertThat(get(reader, "/__api/v1/sites/acme/protection").statusCode()).isEqualTo(200);
        assertThat(patch(reader, "/__api/v1/sites/acme/protection", "{\"honeypotEnabled\":false}").statusCode())
                .isEqualTo(403);

        String platform = token("s-platform", Set.of("MANAGE_PROTECTION"));
        assertThat(get(platform, "/__api/v1/sites/acme/protection").statusCode())
                .as("a platform token is not a site caller").isEqualTo(403);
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

    private String siteToken(RunwayUserDetails issuer, String name, Set<String> keys) {
        return tokens.issue(issuer, new ApiTokenService.IssueRequest(name, Realm.TENANT, "acme", keys, 30,
                List.of())).token();
    }

    private HttpResponse<String> get(String token, String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).GET());
    }

    private HttpResponse<String> post(String token, String path, String json) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)));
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
