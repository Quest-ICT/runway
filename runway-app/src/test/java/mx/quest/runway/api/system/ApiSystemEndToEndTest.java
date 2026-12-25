package mx.quest.runway.api.system;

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
import java.util.UUID;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.system.SystemOperations;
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
import java.util.concurrent.atomic.AtomicInteger;
import mx.quest.runway.wizard.Restarter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.cache.ICache;
import org.thymeleaf.cache.TemplateCacheKey;
import org.thymeleaf.engine.TemplateModel;

/**
 * The System group over HTTP on the loopback listener: about, health, dashboard,
 * the template-cache clear and the restart (with a counting restarter), each checked by the operation itself, and the operation layer's realm guard, audit
 * actor and dry run.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ApiSystemEndToEndTest.StubRestarter.class)
class ApiSystemEndToEndTest {

    /** Counts restarts instead of exiting the test JVM. */
    @TestConfiguration
    static class StubRestarter {
        static final AtomicInteger CALLS = new AtomicInteger();

        @Bean
        @Primary
        Restarter stubRestarter() {
            return CALLS::incrementAndGet;
        }
    }

    private static final String PW = "Secret-Pass-7";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-system");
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
        users.save(external.resolve("app-users.yml"), new User("app-op", "operator", hash, "Op", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-admin", "acmeadmin", hash, "A", "",
                true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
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
    private AppActivityLog activity;
    @Autowired
    private SystemOperations system;
    @Autowired
    private TemplateEngine templates;
    @LocalServerPort
    private int publicPort;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void anyPlatformTokenReadsAboutWithPluginsAndRestartState() throws Exception {
        String token = token("about-reader", Set.of("VIEW_AUDIT"));
        HttpResponse<String> about = get(token, "/__api/v1/app/about");
        assertThat(about.statusCode()).isEqualTo(200);
        assertThat(about.body()).contains("\"version\":", "\"node\":", "\"startedAt\":", "\"uptimeSeconds\":",
                "\"java\":{\"version\":", "\"plugins\":[", "\"restart\":{\"required\":");
        assertThat(about.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
    }

    @Test
    void healthListsSitesOnlyForACallerHoldingViewTenancies() throws Exception {
        HttpResponse<String> blind = get(token("health-blind", Set.of("VIEW_AUDIT")), "/__api/v1/app/health");
        assertThat(blind.statusCode()).isEqualTo(200);
        assertThat(blind.body()).contains("\"status\":\"UP\"", "\"storage\":{\"up\":true,\"writable\":true}",
                "\"essentialPluginsOk\":true", "\"sites\":null").doesNotContain("acme");

        HttpResponse<String> seeing = get(token("health-sites", Set.of("VIEW_TENANCIES")), "/__api/v1/app/health");
        assertThat(seeing.body()).contains("\"sites\":[{\"id\":\"acme\",\"status\":");
    }

    @Test
    void theDashboardNeedsItsPermission() throws Exception {
        HttpResponse<String> refused = get(token("dash-blind", Set.of("VIEW_AUDIT")), "/__api/v1/app/dashboard");
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        assertThat(refused.body()).contains("\"code\":\"auth.forbidden\"", "VIEW_APP_DASHBOARD");

        HttpResponse<String> dashboard = get(token("dash", Set.of("VIEW_APP_DASHBOARD")), "/__api/v1/app/dashboard");
        assertThat(dashboard.statusCode()).isEqualTo(200);
        assertThat(dashboard.body()).contains("\"sites\":1", "\"appUsers\":2", "\"plugins\":", "\"cards\":[");
    }

    @Test
    void clearingTheTemplateCacheNeedsConfigurePlatformAndIsAuditedAsTheToken() throws Exception {
        HttpResponse<String> refused = post(token("cache-blind", Set.of("VIEW_AUDIT")),
                "/__api/v1/app/template-cache/clear", null);
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("CONFIGURE_PLATFORM");

        ApiTokenService.Issued issued = issue("cache-clear", Set.of("CONFIGURE_PLATFORM"));
        HttpResponse<String> cleared = post(issued.token(), "/__api/v1/app/template-cache/clear", null);
        assertThat(cleared.statusCode()).isEqualTo(200);
        assertThat(cleared.body()).contains("\"cleared\":true", "\"node\":");
        String actor = "api:" + issued.record().id();
        assertThat(activity.tail(50)).anyMatch(line -> line.contains(SystemOperations.TEMPLATE_CACHE_CLEARED)
                && line.contains(actor) && line.contains("via=api token=cache-clear issuer=app-master ip=127.0.0.1"));
    }

    @Test
    void aDryRunChecksButNeitherClearsNorAudits() throws Exception {
        ApiTokenService.Issued issued = issue("cache-dry", Set.of("CONFIGURE_PLATFORM"));
        HttpResponse<String> dry = post(issued.token(), "/__api/v1/app/template-cache/clear?dryRun=true", null);
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(dry.body()).contains("\"cleared\":false");
        String actor = "api:" + issued.record().id();
        assertThat(activity.tail(200)).noneMatch(line -> line.contains(actor));

        HttpResponse<String> dryRefused = post(token("cache-dry-blind", Set.of("VIEW_AUDIT")),
                "/__api/v1/app/template-cache/clear?dryRun=true", null);
        assertThat(dryRefused.statusCode()).as("a dry run still checks the permission").isEqualTo(403);
    }

    @Test
    void aDryRunLeavesTheTemplateCacheAsItWas() throws Exception {
        assertThat(client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + publicPort + "/app/login"))
                .GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        ICache<TemplateCacheKey, TemplateModel> cache = templates.getCacheManager().getTemplateCache();
        Set<TemplateCacheKey> cached = Set.copyOf(cache.keySet());
        assertThat(cached).as("the sign-in page left its template in the cache").isNotEmpty();

        String token = token("cache-kept", Set.of("CONFIGURE_PLATFORM"));
        assertThat(post(token, "/__api/v1/app/template-cache/clear?dryRun=true", null).statusCode()).isEqualTo(200);
        assertThat(cache.keySet()).as("a dry run clears nothing").containsAll(cached);
        assertThat(post(token, "/__api/v1/app/template-cache/clear", null).statusCode()).isEqualTo(200);
        assertThat(cache.keySet()).as("positive control: the call itself clears it").isEmpty();
    }

    @Test
    void aRetryWithTheSameKeyReplaysInsteadOfActingTwice() throws Exception {
        ApiTokenService.Issued issued = issue("cache-retry", Set.of("CONFIGURE_PLATFORM"));
        String key = UUID.randomUUID().toString();
        HttpResponse<String> first = post(issued.token(), "/__api/v1/app/template-cache/clear", key);
        HttpResponse<String> again = post(issued.token(), "/__api/v1/app/template-cache/clear", key);
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).contains("true");
        String actor = "api:" + issued.record().id();
        assertThat(activity.tail(200).stream().filter(line -> line.contains(actor)).count())
                .as("one audit line for two calls with one key").isEqualTo(1);

        HttpResponse<String> otherBody = post(issued.token(), "/__api/v1/app/template-cache/clear?dryRun=true", key);
        assertThat(otherBody.statusCode()).isEqualTo(409);
        assertThat(otherBody.body()).contains("idempotency.mismatch");
    }

    @Test
    void aForbiddenCallKeepsNothingUnderItsKey() throws Exception {
        String blind = token("cache-key-blind", Set.of("VIEW_AUDIT"));
        String key = UUID.randomUUID().toString();
        assertThat(post(blind, "/__api/v1/app/template-cache/clear", key).statusCode()).isEqualTo(403);
        HttpResponse<String> again = post(blind, "/__api/v1/app/template-cache/clear", key);
        assertThat(again.statusCode()).isEqualTo(403);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).as("checked again, not replayed").isEmpty();
        assertThat(again.body()).contains("auth.forbidden");
    }

    @Test
    void aSiteTokenCannotReachTheSystemGroup() throws Exception {
        RunwayUserDetails siteAdmin = new RunwayUserDetails(siteUsers.findByPrincipalId("acme", "acme-admin")
                .orElseThrow());
        String siteToken = tokens.issue(siteAdmin, new ApiTokenService.IssueRequest("site-sys", Realm.TENANT, "acme",
                Set.of("EDIT_PAGES"), 30, List.of())).token();
        HttpResponse<String> response = get(siteToken, "/__api/v1/app/about");
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("auth.wrong-realm");
    }

    @Test
    void theOperationItselfRefusesACallerOfTheOtherRealm() {
        RunwayUserDetails siteAdmin = new RunwayUserDetails(siteUsers.findByPrincipalId("acme", "acme-admin")
                .orElseThrow());
        Caller person = Caller.person(siteAdmin, "acme");
        for (Runnable call : List.<Runnable>of(() -> system.about(person), () -> system.health(person),
                () -> system.dashboard(person), () -> system.clearTemplateCache(person, Mode.APPLY),
                () -> system.restart(person, Mode.APPLY))) {
            assertThatThrownBy(call::run).isInstanceOf(OperationException.class)
                    .hasFieldOrPropertyWithValue("code", "auth.wrong-realm")
                    .hasFieldOrPropertyWithValue("kind", OperationException.Kind.FORBIDDEN);
        }
    }

    @Test
    void aPersonCallerIsAuditedByUsernameWithNoApiDetail() {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        Caller person = Caller.person(master, "ignored-in-the-platform-realm");
        assertThat(person.siteId()).isNull();
        assertThat(person.auditActor()).isEqualTo("root");
        assertThat(person.withAuditDetail("x=1")).isEqualTo("x=1");
        assertThat(system.clearTemplateCache(person, Mode.APPLY).cleared()).isTrue();
        assertThat(activity.tail(20)).anyMatch(line -> line.contains(SystemOperations.TEMPLATE_CACHE_CLEARED)
                && line.contains("root") && !line.contains("via=api"));
    }

    @Test
    void aRestartNeedsItsOwnCapability() throws Exception {
        int before = StubRestarter.CALLS.get();
        HttpResponse<String> refused = post(token("restart-blind", Set.of("CONFIGURE_PLATFORM", "MANAGE_PLUGINS")),
                "/__api/v1/app/restart", null);
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("auth.forbidden", "RESTART");
        assertThat(refused.headers().firstValue("Location")).as("refused before any job is queued").isEmpty();
        HttpResponse<String> dryRefused = post(token("restart-dry-blind", Set.of("VIEW_AUDIT")),
                "/__api/v1/app/restart?dryRun=true", null);
        assertThat(dryRefused.statusCode()).isEqualTo(403);
        assertThat(StubRestarter.CALLS.get()).isEqualTo(before);
    }

    /**
     * The one test here that asks for the restart over HTTP: this server then takes no more jobs, as the real one
     * would not in the moment before it stops.
     */
    @Test
    void aRestartIsAJobThatAsksForTheRelaunchOnceAndIsAudited() throws Exception {
        ApiTokenService.Issued issued = issue("restarter", Set.of("RESTART"));
        int before = StubRestarter.CALLS.get();
        String key = UUID.randomUUID().toString();
        HttpResponse<String> queued = post(issued.token(), "/__api/v1/app/restart", key);
        assertThat(queued.statusCode()).isEqualTo(202);
        String location = queued.headers().firstValue("Location").orElseThrow();
        assertThat(location).startsWith("/__api/v1/app/jobs/j_");
        assertThat(queued.body()).contains("\"operation\":\"platform.restart\"");

        String job = awaitJob(issued.token(), location);
        assertThat(job).contains("\"state\":\"succeeded\"", "\"restarting\":true", "\"startedAt\":",
                "\"node\":");
        assertThat(StubRestarter.CALLS.get()).isEqualTo(before + 1);
        String actor = "api:" + issued.record().id();
        assertThat(activity.tail(50)).anyMatch(line -> line.contains(SystemOperations.RESTART_REQUESTED)
                && line.contains(actor) && line.contains("via=api token=restarter issuer=app-master"));

        // Retried with its key it is the same job; a new request is refused, and so is any other job.
        HttpResponse<String> again = post(issued.token(), "/__api/v1/app/restart", key);
        assertThat(again.statusCode()).isEqualTo(202);
        assertThat(again.headers().firstValue("Idempotent-Replayed")).contains("true");
        assertThat(again.headers().firstValue("Location")).contains(location);
        for (HttpResponse<String> late : List.of(post(issued.token(), "/__api/v1/app/restart", null),
                post(token("late-backup", Set.of("MANAGE_TENANCIES")), "/__api/v1/app/sites/acme/backups", null))) {
            assertThat(late.statusCode()).as(late.body()).isEqualTo(503);
            assertThat(late.body()).contains("\"code\":\"job.shutting-down\"", "about to restart");
        }
        assertThat(StubRestarter.CALLS.get()).isEqualTo(before + 1);
    }

    @Test
    void aRestartDryRunAnswersAtOnceAndNeitherRestartsNorAudits() throws Exception {
        ApiTokenService.Issued issued = issue("restart-dry", Set.of("RESTART"));
        int before = StubRestarter.CALLS.get();
        HttpResponse<String> dry = post(issued.token(), "/__api/v1/app/restart?dryRun=true", null);
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(dry.body()).contains("\"restarting\":false", "\"startedAt\":");
        assertThat(StubRestarter.CALLS.get()).isEqualTo(before);
        String actor = "api:" + issued.record().id();
        assertThat(activity.tail(200)).noneMatch(line -> line.contains(actor));
    }

    @Test
    void onlyTheMasterOrAWildcardPersonMayRestart() {
        RunwayUserDetails operator = new RunwayUserDetails(appUsers.findByPrincipalId("app-op").orElseThrow());
        int before = StubRestarter.CALLS.get();
        assertThatThrownBy(() -> system.restart(Caller.person(operator, null), Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "auth.forbidden");
        assertThat(StubRestarter.CALLS.get()).isEqualTo(before);

        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        assertThat(system.restart(Caller.person(master, null), Mode.APPLY).restarting()).isTrue();
        assertThat(StubRestarter.CALLS.get()).isEqualTo(before + 1);
        assertThat(activity.tail(20)).anyMatch(line -> line.contains(SystemOperations.RESTART_REQUESTED)
                && line.contains("root") && !line.contains("via=api"));
    }

    // --- helpers ---

    /** Polls a job until it ends; returns its last record. */
    private String awaitJob(String token, String location) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (true) {
            HttpResponse<String> job = get(token, location);
            assertThat(job.statusCode()).isEqualTo(200);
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

    private HttpResponse<String> get(String token, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).GET()
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String token, String path, String idempotencyKey) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody());
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + listener.boundPort() + path);
    }
}
