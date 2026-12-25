package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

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
import mx.quest.runway.log.LogKind;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.TenantMasterStore;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Site superadmins over HTTP on the loopback listener: the extra
 * {@code SET_CREDENTIALS} on every call that hands out a sign-in, the sole-superadmin guard, the site audit lines and
 * that no answer carries a password or a hash.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiSiteSuperadminsEndToEndTest {

    private static final String BASE = "/__api/v1/app/site-superadmins";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-superadmins");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        for (String id : List.of("alpha", "bravo", "charlie")) {
            sites.save(new Site(id, id, List.of(id + ".test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                    SiteStatus.ACTIVE));
        }
        new UserStore(yaml).save(external.resolve("app-users.yml"), new User("app-master", "root",
                PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Secret-Pass-7"), "Root", "", true, true,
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
    private TenantMasterStore masters;
    @Autowired
    private AppActivityLog activity;
    @MockitoSpyBean
    private SiteLogService siteLog;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void readingNeedsManageTenantMastersOrViewTenancies() throws Exception {
        assertCode(send(token("sa-blind", "VIEW_AUDIT"), "GET", BASE, null), 403, "auth.forbidden");
        assertThat(send(token("sa-viewer", "VIEW_TENANCIES"), "GET", BASE, null).statusCode()).isEqualTo(200);
    }

    @Test
    void creatingOneNeedsSetCredentialsAndIsLoggedOnTheSite() throws Exception {
        assertCode(send(token("sa-no-cred", "MANAGE_TENANT_MASTERS"), "POST", BASE, create("nocred", "alpha")), 403,
                "SET_CREDENTIALS");
        assertThat(masters.findByUsername("nocred")).isEmpty();

        ApiTokenService.Issued issued = issue("sa-creator", "MANAGE_TENANT_MASTERS", "SET_CREDENTIALS");
        HttpResponse<String> created = send(issued.token(), "POST", BASE, create("boss1", "alpha"));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        assertThat(created.body()).contains("\"username\":\"boss1\"", "\"sites\":[\"alpha\"]", "\"enabled\":true")
                .doesNotContain("Pw-", "password", "$argon2");
        assertThat(masters.findByUsername("boss1")).isPresent();
        String actor = "api:" + issued.record().id();
        assertThat(activity.tail(50)).anyMatch(line -> line.contains("master.created") && line.contains(actor));
        assertSiteAudit("alpha", "master.assigned", "boss1");
    }

    @Test
    void createRefusalsCarryStableCodes() throws Exception {
        String token = token("sa-codes", "MANAGE_TENANT_MASTERS", "SET_CREDENTIALS");
        assertThat(send(token, "POST", BASE, create("dup", "alpha")).statusCode()).isEqualTo(201);
        assertCode(send(token, "POST", BASE, create("dup", "bravo")), 409, "user.username-taken");
        assertCode(send(token, "POST", BASE, create("nosite", "nope")), 422, "site.not-found");
        assertCode(send(token, "POST", BASE, "{\"username\":\"bademail\",\"password\":\"Pw-1\",\"siteId\":\"alpha\","
                + "\"email\":\"not-an-address\"}"), 400, "user.invalid-email");
        assertCode(send(token, "POST", BASE, "{\"username\":\"nopw\",\"siteId\":\"alpha\"}"), 400,
                "user.invalid-password");
        assertThat(send(token, "POST", BASE + "?dryRun=true", create("dryboss", "alpha")).statusCode())
                .isEqualTo(201);
        assertThat(masters.findByUsername("dryboss")).isEmpty();
    }

    @Test
    void assigningNeedsSetCredentialsAndASiteNeverLosesItsLastSuperadmin() throws Exception {
        String full = token("sa-assign", "MANAGE_TENANT_MASTERS", "SET_CREDENTIALS");
        String id = idOf(send(full, "POST", BASE, create("roamer", "bravo")));
        assertCode(send(token("sa-assign-blind", "MANAGE_TENANT_MASTERS"), "POST", BASE + "/" + id + "/assign",
                "{\"siteId\":\"charlie\"}"), 403, "SET_CREDENTIALS");

        HttpResponse<String> assigned = send(full, "POST", BASE + "/" + id + "/assign", "{\"siteId\":\"charlie\"}");
        assertThat(assigned.body()).contains("\"sites\":[\"bravo\",\"charlie\"]");
        assertSiteAudit("charlie", "master.assigned", "roamer");

        assertCode(send(full, "POST", BASE + "/" + id + "/unassign", "{\"siteId\":\"charlie\"}"), 409,
                "superadmin.sole");
        String other = idOf(send(full, "POST", BASE, create("keeper", "charlie")));
        assertThat(send(full, "POST", BASE + "/" + id + "/unassign", "{\"siteId\":\"charlie\"}").body())
                .contains("\"sites\":[\"bravo\"]");
        assertSiteAudit("charlie", "master.unassigned", "roamer");
        assertCode(send(full, "DELETE", BASE + "/" + id, null), 409, "superadmin.sole");
        assertThat(other).isNotBlank();
    }

    @Test
    void aPasswordResetNeedsSetCredentialsAndIsLoggedOnEverySite() throws Exception {
        String full = token("sa-reset", "MANAGE_TENANT_MASTERS", "SET_CREDENTIALS");
        String id = idOf(send(full, "POST", BASE, create("resetme", "alpha")));
        String before = masters.findByPrincipalId(id).orElseThrow().passwordHash();
        assertCode(send(token("sa-reset-blind", "MANAGE_TENANT_MASTERS"), "POST", BASE + "/" + id + "/reset-password",
                "{\"password\":\"New-Pass-9\"}"), 403, "SET_CREDENTIALS");
        HttpResponse<String> reset = send(full, "POST", BASE + "/" + id + "/reset-password",
                "{\"password\":\"New-Pass-9\"}");
        assertThat(reset.statusCode()).isEqualTo(200);
        assertThat(reset.body()).doesNotContain("New-Pass-9", "$argon2");
        assertThat(masters.findByPrincipalId(id).orElseThrow().passwordHash()).isNotEqualTo(before);
        assertSiteAudit("alpha", "master.password-reset", "resetme");
    }

    @Test
    void aRefusalForTheMissingCredentialsKeyChangesNothing() throws Exception {
        String id = idOf(send(token("sa-keep-full", "MANAGE_TENANT_MASTERS", "SET_CREDENTIALS"), "POST", BASE,
                create("untouched", "alpha")));
        User before = masters.findByPrincipalId(id).orElseThrow();
        String blind = token("sa-keep-blind", "MANAGE_TENANT_MASTERS");
        assertCode(send(blind, "POST", BASE + "/" + id + "/reset-password", "{\"password\":\"New-Pass-9\"}"), 403,
                "SET_CREDENTIALS");
        assertThat(masters.findByPrincipalId(id)).as("after the refused reset").contains(before);
        assertCode(send(blind, "POST", BASE + "/" + id + "/assign", "{\"siteId\":\"bravo\"}"), 403,
                "SET_CREDENTIALS");
        assertThat(masters.findByPrincipalId(id)).as("after the refused assignment").contains(before);
        assertCode(send(blind, "PATCH", BASE + "/" + id, "{\"email\":\"me@evil.test\"}"), 403, "SET_CREDENTIALS");
        assertThat(masters.findByPrincipalId(id)).as("after the refused address").contains(before);
    }

    @Test
    void disablingAndEditingNeedOnlyManageTenantMasters() throws Exception {
        String id = idOf(send(token("sa-maker", "MANAGE_TENANT_MASTERS", "SET_CREDENTIALS"), "POST", BASE,
                "{\"username\":\"quiet\",\"password\":\"Pw-1\",\"siteId\":\"alpha\",\"email\":\"q@example.com\"}"));
        String manager = token("sa-manager", "MANAGE_TENANT_MASTERS");
        assertThat(send(manager, "POST", BASE + "/" + id + "/disable?dryRun=true", "").body())
                .contains("\"enabled\":false");
        assertThat(masters.findByPrincipalId(id).orElseThrow().enabled()).isTrue();
        assertThat(send(manager, "POST", BASE + "/" + id + "/disable", "").body()).contains("\"enabled\":false");
        assertThat(masters.findByPrincipalId(id).orElseThrow().enabled()).isFalse();
        assertThat(send(manager, "POST", BASE + "/" + id + "/enable", "").body()).contains("\"enabled\":true");

        HttpResponse<String> renamed = send(manager, "PATCH", BASE + "/" + id, "{\"displayName\":\"Quiet One\"}");
        assertThat(renamed.body()).contains("\"displayName\":\"Quiet One\"", "\"email\":\"q@example.com\"");
        assertCode(send(manager, "PATCH", BASE + "/" + id, "{\"email\":\"nope\"}"), 400, "user.invalid-email");
        assertCode(send(manager, "GET", BASE + "/no-such-id", null), 404, "superadmin.not-found");
    }

    // --- helpers ---

    /** The line was written with {@code auditNow}, not queued, and is in the site's file without waiting for it. */
    private void assertSiteAudit(String site, String action, String detail) {
        verify(siteLog).auditNow(eq(site), anyString(), eq(action), contains(detail + " via=api"));
        assertThat(siteLog.tail(site, LogKind.AUDIT, 50)).anyMatch(line -> line.contains(action)
                && line.contains(detail + " via=api"));
    }

    private static String create(String username, String siteId) {
        return "{\"username\":\"" + username + "\",\"password\":\"Pw-" + username + "\",\"siteId\":\"" + siteId
                + "\"}";
    }

    private static String idOf(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return response.body().replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
    }

    private static void assertCode(HttpResponse<String> response, int status, String text) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains(text);
    }

    private ApiTokenService.Issued issue(String name, String... keys) {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(master, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, Set.of(keys), 30,
                List.of()));
    }

    private String token(String name, String... keys) {
        return issue(name, keys).token();
    }

    private HttpResponse<String> send(String token, String method, String path, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.boundPort()
                + path)).header("Authorization", "Bearer " + token);
        if (json == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(json));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
