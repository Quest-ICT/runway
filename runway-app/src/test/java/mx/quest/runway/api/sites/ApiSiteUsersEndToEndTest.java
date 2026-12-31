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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.log.SiteLogService;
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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * A site's users, roles, permissions and dashboard over HTTP on the loopback listener: the verbs' keys, {@code SET_SITE_CREDENTIALS} for a token, the bounded-authority rule for a
 * token (it reaches and hands out only what it holds), the issuer's own account, site binding, dry runs and audit.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiSiteUsersEndToEndTest {

    private static final String PW = "Secret-Pass-7";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-site-users");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        UserStore users = new UserStore(yaml);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        for (String id : List.of("acme", "beta")) {
            sites.save(new Site(id, id, List.of(id + ".test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                    SiteStatus.ACTIVE));
            Path file = layout.siteDir(id).resolve("users.yml");
            users.save(file, new User(id + "-admin", id + "admin", hash, "A", "", true, false, Realm.TENANT,
                    Set.of(Roles.ADMIN), List.of()));
            users.save(file, new User(id + "-op", id + "op", hash, "O", "", true, false, Realm.TENANT,
                    Set.of(Roles.OPERATOR), List.of()));
        }
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private SiteUserStore siteUsers;
    @Autowired
    private PermissionCatalog catalog;
    @Autowired
    private PasswordEncoder passwords;
    @Autowired
    private StorageLayout layout;
    @MockitoSpyBean
    private SiteLogService siteLog;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void aTokenCreatesAUserWithItsCredentialsKeyAndTheLineSaysWhichToken() throws Exception {
        String token = token("acme", "creator", "MANAGE_USERS", "SET_SITE_CREDENTIALS");
        HttpResponse<String> dry = send(token, "POST", "/__api/v1/sites/acme/users?dryRun=true",
                "{\"username\":\"dryone\",\"password\":\"Pw-123456\",\"tier\":\"OPERATOR\"}");
        assertCode(dry, 201, "\"username\":\"dryone\"");
        assertThat(siteUsers.findByUsername("acme", "dryone")).isEmpty();

        HttpResponse<String> created = send(token, "POST", "/__api/v1/sites/acme/users",
                "{\"username\":\"newbie\",\"password\":\"Pw-123456\",\"tier\":\"OPERATOR\",\"email\":\"n@example.com\"}");
        assertCode(created, 201, "\"tier\":\"OPERATOR\"");
        assertThat(created.body()).doesNotContain("Pw-123456", "passwordHash", "$argon2");
        User stored = siteUsers.findByUsername("acme", "newbie").orElseThrow();
        assertThat(passwords.matches("Pw-123456", stored.passwordHash())).isTrue();
        verify(siteLog).auditNow(eq("acme"), anyString(), eq("user.created"), contains("via=api token=creator"));

        assertCode(send(token, "POST", "/__api/v1/sites/acme/users",
                "{\"username\":\"NEWBIE\",\"password\":\"Pw-123456\",\"tier\":\"OPERATOR\"}"), 409,
                "user.username-taken");
        assertCode(send(token, "POST", "/__api/v1/sites/acme/users",
                "{\"username\":\"x\",\"password\":\"Pw-123456\",\"tier\":\"ROOT\"}"), 400, "user.invalid-tier");
        for (String query : List.of("?dryRun=true", "")) {
            assertCode(send(token, "POST", "/__api/v1/sites/acme/users" + query,
                    "{\"username\":\"Api:7Hq2mXv9Rk4p\",\"password\":\"Pw-123456\",\"tier\":\"OPERATOR\"}"), 400,
                    "user.invalid-username");
            assertCode(send(token, "POST", "/__api/v1/sites/acme/users" + query,
                    "{\"username\":\"System\",\"password\":\"Pw-123456\",\"tier\":\"OPERATOR\"}"), 400,
                    "nor be `system` or `cli`");
        }

        HttpResponse<String> list = send(token, "GET", "/__api/v1/sites/acme/users", null);
        assertCode(list, 200, "\"username\":\"newbie\"");
        assertThat(list.body()).contains("\"username\":\"acmeadmin\"").doesNotContain("passwordHash");

        assertCode(send(token, "POST", "/__api/v1/sites/acme/users/" + stored.principalId() + "/reset-password",
                "{\"password\":\"Pw-654321\"}"), 200, "newbie");
        assertThat(passwords.matches("Pw-654321", siteUsers.findByPrincipalId("acme", stored.principalId())
                .orElseThrow().passwordHash())).isTrue();
        verify(siteLog).auditNow(eq("acme"), anyString(), eq("user.password-reset"), contains("newbie via=api"));
    }

    @Test
    void creatingOrSettingAPasswordNeedsTheCredentialsKey() throws Exception {
        String token = token("acme", "no-creds", "MANAGE_USERS");
        assertCode(send(token, "POST", "/__api/v1/sites/acme/users",
                "{\"username\":\"nocreds\",\"password\":\"Pw-123456\",\"tier\":\"OPERATOR\"}"), 403,
                "SET_SITE_CREDENTIALS");
        assertCode(send(token, "POST", "/__api/v1/sites/acme/users/acme-op/reset-password",
                "{\"password\":\"Pw-123456\"}"), 403, "SET_SITE_CREDENTIALS");
        assertCode(send(token("acme", "reader", "VIEW_SITE_INSIGHTS"), "GET", "/__api/v1/sites/acme/users", null), 403,
                "MANAGE_USERS or DELETE_USERS");
        // a recovery address receives password-reset links: changing it is setting a credential
        assertCode(send(token, "PATCH", "/__api/v1/sites/acme/users/acme-op", "{\"email\":\"me@evil.test\"}"), 403,
                "SET_SITE_CREDENTIALS");
        assertThat(siteUsers.findByPrincipalId("acme", "acme-op").orElseThrow().recoveryEmail()).isEmpty();
        assertCode(send(token, "PATCH", "/__api/v1/sites/acme/users/acme-op", "{\"displayName\":\"O\"}"), 200,
                "\"displayName\":\"O\"");
    }

    @Test
    void aRefusalForTheMissingCredentialsKeyChangesNothing() throws Exception {
        siteUsers.save("acme", new User("acme-still", "acmestill", passwords.encode(PW), "S", "", true, false,
                Realm.TENANT, Set.of(Roles.OPERATOR), List.of()));
        User before = siteUsers.findByPrincipalId("acme", "acme-still").orElseThrow();
        String token = token("acme", "no-creds-still", "MANAGE_USERS");
        assertCode(send(token, "POST", "/__api/v1/sites/acme/users/acme-still/reset-password",
                "{\"password\":\"Pw-123456\"}"), 403, "SET_SITE_CREDENTIALS");
        assertThat(siteUsers.findByPrincipalId("acme", "acme-still")).as("after the refused reset").contains(before);
        assertCode(send(token, "PATCH", "/__api/v1/sites/acme/users/acme-still", "{\"email\":\"me@evil.test\"}"), 403,
                "SET_SITE_CREDENTIALS");
        assertThat(siteUsers.findByPrincipalId("acme", "acme-still")).as("after the refused address")
                .contains(before);
        assertCode(send(token, "POST", "/__api/v1/sites/acme/users",
                "{\"username\":\"unborn\",\"password\":\"Pw-123456\",\"tier\":\"OPERATOR\"}"), 403,
                "SET_SITE_CREDENTIALS");
        assertThat(siteUsers.findByUsername("acme", "unborn")).isEmpty();
    }

    /** An unsalted digest of a request that carries a password would let whoever reads the folder guess it. */
    @Test
    void aKeyedPasswordResetLeavesNothingOnDiskDerivedFromThePassword() throws Exception {
        siteUsers.save("acme", new User("acme-keyed", "acmekeyed", passwords.encode(PW), "K", "", true, false,
                Realm.TENANT, Set.of(Roles.OPERATOR), List.of()));
        String token = token("acme", "keyed-reset", "MANAGE_USERS", "SET_SITE_CREDENTIALS");
        String path = "/__api/v1/sites/acme/users/acme-keyed/reset-password";
        String body = "{\"password\":\"Pw-Guessable-1\"}";
        HttpRequest keyed = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "keyed-reset-1").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        assertCode(client.send(keyed, HttpResponse.BodyHandlers.ofString()), 200, "acmekeyed");
        assertThat(passwords.matches("Pw-Guessable-1", siteUsers.findByPrincipalId("acme", "acme-keyed").orElseThrow()
                .passwordHash())).isTrue();

        String stored = everyFileUnder(layout.external());
        assertThat(stored).as("positive control: the record of this very request, its password masked")
                .contains(sha256("{\"body\":{\"password\":\"***\"},\"mode\":\"APPLY\"}"));
        assertThat(stored).doesNotContain("Pw-Guessable-1")
                .doesNotContain(sha256("{\"body\":" + body + ",\"mode\":\"APPLY\"}"))
                .doesNotContain(sha256(body)).doesNotContain(sha256("Pw-Guessable-1"));
    }

    @Test
    void aNarrowTokenReachesNoAdministratorAndGrantsNoAdministratorTier() throws Exception {
        String token = token("acme", "narrow", "MANAGE_USERS", "DELETE_USERS", "SET_SITE_CREDENTIALS");
        assertCode(send(token, "POST", "/__api/v1/sites/acme/users",
                "{\"username\":\"boss2\",\"password\":\"Pw-123456\",\"tier\":\"ADMIN\"}"), 403,
                "user.tier-not-allowed");
        assertCode(send(token, "POST", "/__api/v1/sites/acme/users/acme-admin/reset-password",
                "{\"password\":\"Taken-Over-1\"}"), 403, "user.beyond-authority");
        assertCode(send(token, "POST", "/__api/v1/sites/acme/users/acme-admin/suspend", null), 403,
                "user.beyond-authority");
        assertCode(send(token, "DELETE", "/__api/v1/sites/acme/users/acme-admin", null), 403,
                "user.beyond-authority");
        assertCode(send(token, "PATCH", "/__api/v1/sites/acme/users/acme-op", "{\"tier\":\"ADMIN\"}"), 403,
                "user.tier-not-allowed");
        assertThat(passwords.matches(PW, siteUsers.findByPrincipalId("acme", "acme-admin").orElseThrow()
                .passwordHash())).isTrue();
        assertThat(send(token, "GET", "/__api/v1/sites/acme/users/acme-admin", null).body())
                .contains("\"manageable\":false");
        assertThat(send(token, "GET", "/__api/v1/sites/acme/users/acme-op", null).body())
                .contains("\"manageable\":true");
    }

    @Test
    void aTokenHoldingEveryKeyMakesAnAdministratorButNeverTouchesItsIssuer() throws Exception {
        // Every grantable key plus the credentials capability is still not an administrator's reach: an administrator
        // also passes the site capabilities (restore, full backups, roles, logs), which this token was not given.
        Set<String> grantable = new HashSet<>();
        for (Permission permission : catalog.grantable(Realm.TENANT)) {
            grantable.add(permission.key());
        }
        grantable.add("SET_SITE_CREDENTIALS");
        String almost = token("beta", "almost", grantable.toArray(String[]::new));
        siteUsers.save("beta", new User("beta-admin2", "betaadmin2", passwords.encode(PW), "A2", "", true, false,
                Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        assertCode(send(almost, "POST", "/__api/v1/sites/beta/users",
                "{\"username\":\"boss1\",\"password\":\"Pw-123456\",\"tier\":\"ADMIN\"}"), 403,
                "user.tier-not-allowed");
        assertCode(send(almost, "POST", "/__api/v1/sites/beta/users/beta-admin2/reset-password",
                "{\"password\":\"Taken-Over-1\"}"), 403, "user.beyond-authority");
        assertCode(send(almost, "PATCH", "/__api/v1/sites/beta/users/beta-admin2", "{\"email\":\"x@example.com\"}"),
                403, "user.beyond-authority");
        assertThat(passwords.matches(PW, siteUsers.findByPrincipalId("beta", "beta-admin2").orElseThrow()
                .passwordHash())).isTrue();

        Set<String> all = new HashSet<>();
        for (Permission permission : catalog.all()) {
            if (permission.realm() == Realm.TENANT) {
                all.add(permission.key());
            }
        }
        String token = token("beta", "wide", all.toArray(String[]::new));
        assertCode(send(token, "POST", "/__api/v1/sites/beta/users",
                "{\"username\":\"boss2\",\"password\":\"Pw-123456\",\"tier\":\"ADMIN\"}"), 201, "\"tier\":\"ADMIN\"");
        assertCode(send(token, "POST", "/__api/v1/sites/beta/users/beta-admin/reset-password",
                "{\"password\":\"Taken-Over-1\"}"), 403, "user.issuer-password");
        assertCode(send(token, "POST", "/__api/v1/sites/beta/users/beta-admin/suspend", null), 409,
                "user.self-suspend");
        assertCode(send(token, "PATCH", "/__api/v1/sites/beta/users/beta-admin", "{\"tier\":\"OPERATOR\"}"), 409,
                "user.self-tier");
        assertCode(send(token, "PATCH", "/__api/v1/sites/beta/users/beta-admin", "{\"email\":\"me@evil.test\"}"),
                403, "user.issuer-password");
        assertThat(siteUsers.findByPrincipalId("beta", "beta-admin").orElseThrow().enabled()).isTrue();
    }

    @Test
    void editSuspendResumeAndDeleteWithDryRunsAndSiteBinding() throws Exception {
        String token = token("beta", "keeper", "MANAGE_USERS", "DELETE_USERS");
        String id = siteUsers.findByUsername("beta", "betaop").orElseThrow().principalId();
        assertCode(send(token, "PATCH", "/__api/v1/sites/beta/users/" + id, "{\"displayName\":\"Opal\"}"), 200,
                "\"displayName\":\"Opal\"");
        assertCode(send(token, "PATCH", "/__api/v1/sites/beta/users/" + id, "{\"nickname\":\"x\"}"), 400,
                "request.unknown-field");
        assertCode(send(token, "POST", "/__api/v1/sites/beta/users/" + id + "/suspend?dryRun=true", null), 200,
                "\"enabled\":false");
        assertThat(siteUsers.findByPrincipalId("beta", id).orElseThrow().enabled()).isTrue();
        assertCode(send(token, "POST", "/__api/v1/sites/beta/users/" + id + "/suspend", null), 200,
                "\"enabled\":false");
        assertCode(send(token, "POST", "/__api/v1/sites/beta/users/" + id + "/resume", null), 200,
                "\"enabled\":true");
        assertCode(send(token, "GET", "/__api/v1/sites/beta/users/nobody", null), 404, "user.not-found");
        assertCode(send(token, "GET", "/__api/v1/sites/acme/users", null), 403, "auth.wrong-realm");
        assertCode(send(token, "POST", "/__api/v1/sites/acme/users/acme-op/suspend", null), 403, "auth.wrong-realm");

        String gone = token("beta", "deleter", "MANAGE_USERS", "DELETE_USERS", "SET_SITE_CREDENTIALS");
        send(gone, "POST", "/__api/v1/sites/beta/users",
                "{\"username\":\"temp\",\"password\":\"Pw-123456\",\"tier\":\"OPERATOR\"}");
        String temp = siteUsers.findByUsername("beta", "temp").orElseThrow().principalId();
        assertCode(send(token("beta", "no-delete", "MANAGE_USERS"), "DELETE", "/__api/v1/sites/beta/users/" + temp,
                null), 403, "DELETE_USERS");
        assertCode(send(gone, "DELETE", "/__api/v1/sites/beta/users/" + temp, null), 200, "temp");
        assertThat(siteUsers.findByPrincipalId("beta", temp)).isEmpty();
        verify(siteLog).auditNow(eq("beta"), anyString(), eq("user.deleted"), contains("temp via=api token=deleter"));
    }

    @Test
    void theDashboardCountsTheSitesPagesAndUsers() throws Exception {
        HttpResponse<String> dashboard = send(token("beta", "glance", "VIEW_SITE_INSIGHTS"), "GET",
                "/__api/v1/sites/beta/dashboard", null);
        assertCode(dashboard, 200, "\"users\":");
        assertThat(dashboard.body()).contains("\"pages\":", "\"cards\":");
        assertCode(send(token("beta", "glance2", "VIEW_SITE_INSIGHTS"), "GET", "/__api/v1/sites/acme/dashboard",
                null), 403, "auth.wrong-realm");
    }

    @Test
    void rolesAndPermissionsNeedManageRolesAndHandOutOnlyWhatTheTokenHolds() throws Exception {
        assertCode(send(token("acme", "no-roles", "MANAGE_USERS"), "GET", "/__api/v1/sites/acme/permissions", null),
                403, "MANAGE_ROLES");
        String token = token("acme", "roler", "MANAGE_ROLES", "MANAGE_USERS", "VIEW_SITE_INSIGHTS");
        assertCode(send(token, "GET", "/__api/v1/sites/acme/permissions", null), 200, "\"grantablePermissions\"");

        assertCode(send(token, "POST", "/__api/v1/sites/acme/roles", "{\"name\":\"editors\"}"), 201,
                "\"name\":\"editors\"");
        assertCode(send(token, "POST", "/__api/v1/sites/acme/roles", "{\"name\":\"bad name\"}"), 422,
                "permissions.invalid");
        assertCode(send(token, "PUT", "/__api/v1/sites/acme/roles/editors/permissions/VIEW_SITE_INSIGHTS", null), 200,
                "VIEW_SITE_INSIGHTS");
        assertCode(send(token, "PUT", "/__api/v1/sites/acme/roles/editors/permissions/DELETE_USERS", null), 403,
                "permission.beyond-authority");
        assertCode(send(token, "PUT", "/__api/v1/sites/acme/roles/editors/permissions/MANAGE_ROLES", null), 422,
                "permissions.invalid");
        assertCode(send(token, "PUT", "/__api/v1/sites/acme/roles/editors/permissions/NO_SUCH_KEY", null), 422,
                "permission.not-found");

        assertCode(send(token, "PUT", "/__api/v1/sites/acme/users/acme-op/roles/editors?dryRun=true", null), 200,
                "\"username\":\"acmeop\"");
        assertThat(send(token, "GET", "/__api/v1/sites/acme/permissions", null).body())
                .doesNotContain("\"roles\":[\"OPERATOR\",\"editors\"]");
        assertCode(send(token, "PUT", "/__api/v1/sites/acme/users/acme-op/roles/editors", null), 200,
                "\"roles\":[\"OPERATOR\",\"editors\"]");
        verify(siteLog).auditNow(eq("acme"), anyString(), eq("permissions.role-assigned"),
                contains("user=acme-op role=editors via=api token=roler"));
        assertCode(send(token, "PUT", "/__api/v1/sites/acme/users/acme-op/roles/ADMIN", null), 403,
                "role.beyond-authority");
        assertCode(send(token, "PUT", "/__api/v1/sites/acme/users/acme-admin/permissions/VIEW_SITE_INSIGHTS", null),
                403, "user.beyond-authority");

        assertCode(send(token, "POST", "/__api/v1/sites/acme/roles", "{\"name\":\"writers\"}"), 201, "writers");
        assertCode(send(token, "PUT", "/__api/v1/sites/acme/roles/writers/inherits/editors", null), 200,
                "\"inherits\":[\"editors\"]");
        assertCode(send(token, "PUT", "/__api/v1/sites/acme/roles/editors/inherits/writers", null), 409,
                "permissions.conflict");
        assertCode(send(token, "DELETE", "/__api/v1/sites/acme/roles/writers/inherits/editors", null), 200, "writers");
        assertCode(send(token, "DELETE", "/__api/v1/sites/acme/roles/writers", null), 200, "editors");
        assertCode(send(token, "DELETE", "/__api/v1/sites/acme/users/acme-op/roles/editors", null), 200,
                "\"roles\":[\"OPERATOR\"]");
    }

    /** A change of a role reaches everyone who holds it, so it is refused while one of them is beyond the token. */
    @Test
    void aRoleIsChangedOnlyWhileEveryHolderIsWithinTheTokensReach() throws Exception {
        String full = token("beta", "roles-wide", "MANAGE_ROLES", "VIEW_SITE_INSIGHTS", "MANAGE_USERS", "DELETE_USERS");
        String narrow = token("beta", "roles-short", "MANAGE_ROLES", "VIEW_SITE_INSIGHTS");
        String roles = "/__api/v1/sites/beta/roles";
        assertCode(send(narrow, "POST", roles, "{\"name\":\"shared\"}"), 201, "shared");
        assertCode(send(narrow, "PUT", roles + "/shared/permissions/VIEW_SITE_INSIGHTS", null), 200, "shared");
        assertCode(send(full, "PUT", "/__api/v1/sites/beta/users/beta-op/roles/shared", null), 200, "shared");
        assertCode(send(full, "PUT", "/__api/v1/sites/beta/users/beta-op/permissions/DELETE_USERS", null), 200,
                "DELETE_USERS");
        assertCode(send(narrow, "DELETE", roles + "/shared/permissions/VIEW_SITE_INSIGHTS", null), 403,
                "role.beyond-authority");
        assertCode(send(narrow, "DELETE", roles + "/shared?dryRun=true", null), 403, "role.beyond-authority");
        assertCode(send(narrow, "PUT", roles + "/OPERATOR/permissions/VIEW_SITE_INSIGHTS", null), 403,
                "role.beyond-authority");
        assertCode(send(narrow, "POST", roles, "{\"name\":\"base\"}"), 201, "base");
        assertCode(send(narrow, "PUT", roles + "/shared/inherits/base", null), 403, "role.beyond-authority");
        assertCode(send(full, "PUT", roles + "/shared/inherits/base", null), 200, "base");
        assertCode(send(narrow, "DELETE", roles + "/shared/inherits/base", null), 403, "role.beyond-authority");
        assertCode(send(full, "DELETE", roles + "/shared/permissions/VIEW_SITE_INSIGHTS", null), 200, "shared");
        assertCode(send(full, "DELETE", roles + "/shared", null), 200, "grantablePermissions");
        assertCode(send(full, "DELETE", roles + "/base", null), 200, "grantablePermissions");
        assertCode(send(full, "DELETE", "/__api/v1/sites/beta/users/beta-op/permissions/DELETE_USERS", null), 200,
                "beta-op");
        assertCode(send(full, "PUT", roles + "/ghost/permissions/VIEW_SITE_INSIGHTS", null), 422, "no such role");
    }

    @Test
    void roleWritesNeedManageRolesAndARefusalChangesNothing() throws Exception {
        String full = token("acme", "roles-full", "MANAGE_ROLES", "VIEW_SITE_INSIGHTS", "MANAGE_USERS");
        assertCode(send(full, "POST", "/__api/v1/sites/acme/roles", "{\"name\":\"keepers\"}"), 201, "keepers");
        assertCode(send(full, "PUT", "/__api/v1/sites/acme/roles/keepers/permissions/VIEW_SITE_INSIGHTS", null), 200,
                "keepers");
        String noRoles = token("acme", "roles-none", "MANAGE_USERS", "VIEW_SITE_INSIGHTS");
        assertCode(send(noRoles, "POST", "/__api/v1/sites/acme/roles", "{\"name\":\"sneaky\"}"), 403, "MANAGE_ROLES");
        assertCode(send(noRoles, "PUT", "/__api/v1/sites/acme/users/acme-op/roles/keepers", null), 403, "MANAGE_ROLES");
        assertCode(send(noRoles, "DELETE", "/__api/v1/sites/acme/roles/keepers", null), 403, "MANAGE_ROLES");
        String after = send(full, "GET", "/__api/v1/sites/acme/permissions", null).body();
        assertThat(after).contains("\"name\":\"keepers\"").doesNotContain("sneaky")
                .doesNotContain("\"roles\":[\"OPERATOR\",\"keepers\"]");

        // deleting a role takes its keys from its holders: a token takes away only what it holds
        String narrow = token("acme", "roles-narrow", "MANAGE_ROLES");
        assertCode(send(narrow, "DELETE", "/__api/v1/sites/acme/roles/keepers", null), 403, "role.beyond-authority");
        assertThat(send(full, "GET", "/__api/v1/sites/acme/permissions", null).body()).contains("\"name\":\"keepers\"");
        assertCode(send(full, "DELETE", "/__api/v1/sites/acme/roles/keepers", null), 200, "grantablePermissions");
        assertThat(send(full, "GET", "/__api/v1/sites/acme/permissions", null).body())
                .doesNotContain("\"name\":\"keepers\"");
    }

    // --- helpers ---

    private static String everyFileUnder(Path folder) throws IOException {
        StringBuilder all = new StringBuilder();
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                all.append(Files.readString(file, StandardCharsets.ISO_8859_1)).append('\n');
            }
        }
        return all.toString();
    }

    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private String token(String site, String name, String... keys) {
        RunwayUserDetails admin = new RunwayUserDetails(siteUsers.findByPrincipalId(site, site + "-admin")
                .orElseThrow());
        return tokens.issue(admin, new ApiTokenService.IssueRequest(name, Realm.TENANT, site, Set.of(keys), 30,
                List.of())).token();
    }

    private static void assertCode(HttpResponse<String> response, int status, String text) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains(text);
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
