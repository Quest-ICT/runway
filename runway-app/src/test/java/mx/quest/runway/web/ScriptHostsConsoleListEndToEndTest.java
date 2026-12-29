package mx.quest.runway.web;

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
import mx.quest.runway.backup.BackupService;
import mx.quest.runway.backup.RestoreReport;
import mx.quest.runway.console.ConsoleCallers;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.backups.BackupOperations;
import mx.quest.runway.ops.platform.ScriptHostOperations;
import mx.quest.runway.ops.sites.SiteOperations;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.platform.ScriptHostService;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.site.SiteHosts;
import mx.quest.runway.site.SiteLifecycleService;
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
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Script hosts with {@code runway.console.hosts} set: a listed name on which third-party scripts run is refused like any
 * other, and no change may leave the platform console without a name.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ScriptHostsConsoleListEndToEndTest {

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-script-hosts-list");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        new SiteStore(layout, yaml).save(new Site("main", "Main", List.of("main.test"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE).withConsoleUrl("https://admin.main.test"));
        Path templates = Files.createDirectories(layout.siteDir("main").resolve("templates"));
        Files.writeString(templates.resolve("index.html"), "<html><head></head><body>HOME</body></html>");
        Files.writeString(templates.resolve("index.meta.yml"), "path: /\ntitle:\n  en: T\n");
        new PlatformSettingsStore(layout, yaml).update(current -> current.withDefaultSiteId("main"));
        new UserStore(yaml).save(external.resolve("app-users.yml"), new User("app-master", "root",
                PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Script-Hosts-9"), "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.storage.backups", () -> external.resolve("backups").toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.console.hosts", () -> "main.test,ops.test");
    }

    @LocalServerPort
    private int port;
    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private ScriptHostService scripts;
    @Autowired
    private SiteLifecycleService lifecycle;
    @Autowired
    private SiteStore sites;
    @Autowired
    private BackupService backups;
    @Autowired
    private BackupOperations restores;
    @Autowired
    private ScriptHostOperations assignments;
    @Autowired
    private SiteOperations addresses;
    @Autowired
    private StorageLayout layout;
    @Autowired
    private org.springframework.context.ApplicationEventPublisher events;
    private String token;

    @BeforeEach
    void oneHostAssignedToNobody() {
        scripts.list().forEach(host -> scripts.remove(host.id()));
        scripts.save("tag", "Tag", "https://tag.example.com", List.of());
        lifecycle.updateRouting("main", List.of("main.test"), s -> s.withConsoleUrl("https://admin.main.test")
                .withBaseUrl(null), (a, b) -> { });
        token = tokens.issue(new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow()),
                new ApiTokenService.IssueRequest("t" + System.nanoTime(), Realm.APPLICATION, null,
                        Set.of("CONFIGURE_PLATFORM", "MANAGE_TENANCIES", "MANAGE_SITE_HOSTS", "VIEW_TENANCIES"), 30,
                        List.of("127.0.0.1/32"))).token();
    }

    private int page(String host, String path) throws IOException {
        return RawHttp.send(port, "GET", host + ":" + port, path).status();
    }

    private HttpResponse<String> put(String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + listener.boundPort() + "/__api/v1/app/sites/main/" + path))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private int publicApi(String host) throws IOException {
        return RawHttp.send(port, "GET", host + ":" + port, "/__api/v1/app/sites", null,
                java.util.Map.of("Authorization", "Bearer " + token, "X-Forwarded-Proto", "https")).status();
    }

    @Test
    void aListedNameWhereTheScriptsRunIsRefusedAndTheOtherIsNot() throws Exception {
        assertThat(page("main.test", "/app/login")).isEqualTo(200);
        assertThat(publicApi("main.test")).isEqualTo(200);
        assertThat(put("script-hosts", "{\"hosts\":[\"tag\"]}").statusCode()).isEqualTo(200);
        assertThat(page("main.test", "/app/login")).isEqualTo(404);
        assertThat(publicApi("main.test")).isNotEqualTo(200);
        assertThat(page("ops.test", "/app/login")).isEqualTo(200);
        assertThat(publicApi("ops.test")).isEqualTo(200);
        assertThat(page("ops.test", "/")).as("the site's pages leave the console's name").isEqualTo(404);
        assertThat(page("unbound.test", "/app/login")).as("not listed").isEqualTo(404);
        assertThat(page("unbound.test", "/")).as("no console answers there, so the pages may").isEqualTo(200);
    }

    @Test
    void noChangeTakesTheLastName() throws Exception {
        scripts.assign("main", List.of("tag"));
        for (String query : List.of("?dryRun=true", "")) {
            HttpResponse<String> refused = put("hosts" + query, "{\"hosts\":[\"main.test\",\"ops.test\"]}");
            assertThat(refused.statusCode()).isEqualTo(409);
            assertThat(refused.body()).contains("site.platform-console-unreachable");
        }
        assertThat(sites.find("main").orElseThrow().hosts()).containsExactly("main.test");
        scripts.assign("main", List.of());
        assertThat(put("hosts", "{\"hosts\":[\"main.test\",\"ops.test\"]}").statusCode()).isEqualTo(200);
        for (String query : List.of("?dryRun=true", "")) {
            HttpResponse<String> refused = put("script-hosts" + query, "{\"hosts\":[\"tag\"]}");
            assertThat(refused.statusCode()).isEqualTo(409);
            assertThat(refused.body()).contains("site.platform-console-unreachable");
        }
        assertThat(scripts.assigned("main")).isEmpty();
    }

    /** They apply only on listed hosts, and the default site without one would answer nowhere. */
    @Test
    void aSiteWithScriptHostsKeepsAPublicHost() throws Exception {
        scripts.assign("main", List.of("tag"));
        assertThat(put("hosts", "{\"hosts\":[]}").body()).contains("site.public-host-required");
        scripts.assign("main", List.of());
        assertThat(put("hosts", "{\"hosts\":[]}").statusCode()).isEqualTo(200);
        assertThat(put("script-hosts", "{\"hosts\":[\"tag\"]}").body()).contains("site.public-host-required");
        assertThat(scripts.assigned("main")).isEmpty();
    }

    /**
     * A restore follows the rules of Edit hosts: with the backup's hosts back, the site keeps the console address its
     * scripts need and the platform console keeps a name.
     */
    @Test
    void aRestoreOfOlderHostsKeepsBothConsolesReachable() throws Exception {
        lifecycle.updateRouting("main", List.of("main.test", "admin.main.test", "ops.test"),
                s -> s.withConsoleUrl(null).withBaseUrl("https://admin.main.test"), (a, b) -> { });
        String older = backups.create("main");
        lifecycle.updateRouting("main", List.of("main.test"),
                s -> s.withConsoleUrl("https://admin.main.test").withBaseUrl(null), (a, b) -> { });
        scripts.assign("main", List.of("tag"));
        Caller.Person root = root();
        for (Mode mode : List.of(Mode.DRY_RUN, Mode.APPLY)) {
            RestoreReport report = restores.restore(root, "main", new BackupOperations.Source(older, null), "keep",
                    "archive", mode);
            assertThat(report.routing().hosts()).containsExactly("main.test");
            assertThat(report.routing().consoleUrl()).isEqualTo("https://admin.main.test");
            assertThat(report.routing().baseUrl()).isNull();
            assertThat(report.warnings()).anyMatch(w -> w.contains("keeps its console address https://admin.main.test"))
                    .anyMatch(w -> w.contains("[ops.test]") && w.contains("runway.console.hosts"));
        }
        assertThat(page("ops.test", "/app/login")).isEqualTo(200);
        assertThat(page("admin.main.test", "/login")).isEqualTo(200);
        assertThat(page("main.test", "/login")).isEqualTo(404);
        scripts.assign("main", List.of());
        assertThat(restores.restore(root, "main", new BackupOperations.Source(older, null), "keep", "archive",
                Mode.DRY_RUN).routing().hosts()).as("without script hosts the backup's routing comes back whole")
                .containsExactly("main.test", "admin.main.test", "ops.test");
    }

    /** The default site would answer on no name at all. */
    @Test
    void aRestoreThatWouldLeaveNoPublicHostIsRefused() throws Exception {
        lifecycle.updateRouting("main", List.of(), s -> s.withConsoleUrl(null), (a, b) -> { });
        String older = backups.create("main");
        lifecycle.updateRouting("main", List.of("main.test"), s -> s.withConsoleUrl("https://admin.main.test"),
                (a, b) -> { });
        scripts.assign("main", List.of("tag"));
        for (Mode mode : List.of(Mode.DRY_RUN, Mode.APPLY)) {
            assertThatThrownBy(() -> restores.restore(root(), "main", new BackupOperations.Source(older, null), "keep",
                    "archive", mode)).isInstanceOfSatisfying(OperationException.class,
                            refused -> assertThat(refused.code()).isEqualTo("site.public-host-required"));
        }
        assertThat(page("main.test", "/")).isEqualTo(200);
        assertThat(restores.restore(root(), "main", new BackupOperations.Source(older, null), "keep", "keep",
                Mode.DRY_RUN).routing().hosts()).containsExactly("main.test");
    }

    /** The console list shortened to a name the site still has: giving that name up is what frees it. */
    @Test
    void aSiteMayGiveUpTheNameTheConsoleNeeds() throws Exception {
        lifecycle.updateRouting("main", List.of("main.test", "ops.test"), s -> s, (a, b) -> { });
        scripts.assign("main", List.of("tag")); // written past the checks, as a restart with a shorter list leaves it
        assertThat(page("ops.test", "/app/login")).isEqualTo(404);
        assertThat(put("hosts", "{\"hosts\":[\"main.test\"]}").statusCode()).isEqualTo(200);
        assertThat(page("ops.test", "/app/login")).isEqualTo(200);
    }

    /** The way to restore a site whose record is damaged leads through taking its script hosts away. */
    @Test
    void scriptHostsLeaveASiteWhoseRecordCannotBeRead() throws Exception {
        scripts.assign("main", List.of("tag"));
        Path record = layout.siteDir("main").resolve("site.yml");
        String good = Files.readString(record);
        try {
            Files.writeString(record, "id: [broken\n");
            events.publishEvent(new SiteChangedEvent("main", SiteChangedEvent.Kind.UPDATED));
            assertThat(put("script-hosts", "{\"hosts\":[]}").statusCode()).isEqualTo(200);
            assertThat(scripts.assigned("main")).isEmpty();
        } finally {
            Files.writeString(record, good);
            events.publishEvent(new SiteChangedEvent("main", SiteChangedEvent.Kind.UPDATED));
        }
        assertThat(put("script-hosts", "{\"hosts\":[]}").statusCode()).isEqualTo(200);
    }

    private Caller.Person root() {
        return ConsoleCallers.platform(UsernamePasswordAuthenticationToken.authenticated(
                new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow()), null, List.of(
                        new SimpleGrantedAuthority("ROLE_" + Roles.SYSTEM_SUPERADMIN))));
    }

    /**
     * Runs {@code change} up to the point where it waits for the hold on every site's addresses, makes
     * {@code meanwhile} happen, and lets it go on.
     *
     * @return the code it was refused with, or {@code null}
     */
    private static String overtaken(Runnable change, Runnable meanwhile) throws Exception {
        String[] refused = new String[1];
        Thread running = new Thread(() -> {
            try {
                change.run();
            } catch (OperationException e) {
                refused[0] = e.code();
            }
        });
        synchronized (SiteHosts.CLAIMS) {
            running.start();
            for (int i = 0; i < 1_000 && running.isAlive() && running.getState() != Thread.State.BLOCKED; i++) {
                Thread.sleep(10);
            }
            meanwhile.run();
        }
        running.join(20_000);
        return refused[0];
    }

    @Test
    void anAssignmentAndAChangeOfAddressSeeEachOther() throws Exception {
        assertThat(overtaken(() -> assignments.assign(root(), "main", List.of("tag"), Mode.APPLY),
                () -> lifecycle.updateRouting("main", List.of("main.test"), s -> s.withConsoleUrl(null), (a, b) -> { })))
                .isEqualTo("site.console-url-required");
        assertThat(scripts.assigned("main")).isEmpty();
        lifecycle.updateRouting("main", List.of("main.test"), s -> s.withConsoleUrl("https://admin.main.test"),
                (a, b) -> { });
        assertThat(overtaken(() -> addresses.setHosts(root(), "main", List.of("main.test"), Patch.keep(),
                Patch.of(null), Mode.APPLY), () -> scripts.assign("main", List.of("tag"))))
                .isEqualTo("site.console-url-required");
        assertThat(sites.find("main").orElseThrow().consoleUrl()).isEqualTo("https://admin.main.test");
    }
}
