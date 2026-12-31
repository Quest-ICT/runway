package mx.quest.runway.api.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.users.AppUserOperations;
import mx.quest.runway.ops.users.PlatformPermissionOperations;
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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Platform users and their roles and permissions over HTTP on the loopback listener: the capability and the
 * credentials capability, the bounded reach (never the pinned superadmin, never an account holding more than the
 * token), what a token may hand out, the pinned superadmin's guards, dry runs, audit lines, and the realm guard.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiAppUsersEndToEndTest {

    private static final String PW = "Secret-Pass-7";
    private static final Pattern ID = Pattern.compile("\"id\":\"([^\"]+)\"");

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-appusers");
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
        users.save(external.resolve("app-users.yml"), new User("app-admin", "admin", hash, "Admin", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_ADMIN), List.of()));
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
    private PasswordEncoder passwords;
    @Autowired
    private AppUserOperations operations;
    @Autowired
    private PlatformPermissionOperations permissions;
    @Autowired
    private mx.quest.runway.authz.GrantStore grants;

    private final HttpClient client = HttpClient.newHttpClient();

    private static final String USERS = "/__api/v1/app/users";

    @Test
    void everythingNeedsTheCapabilityAndCredentialsNeedTheirOwn() throws Exception {
        assertThat(get(token("u-blind", Set.of("VIEW_AUDIT", "CONFIGURE_PLATFORM")), USERS).statusCode())
                .isEqualTo(403);
        String manager = token("u-manager", Set.of("MANAGE_APP_USERS"));
        assertThat(get(manager, USERS).statusCode()).isEqualTo(200);
        HttpResponse<String> create = post(manager, USERS, newUser("needs-creds", "SYSTEMOPERATOR"));
        assertThat(create.statusCode()).isEqualTo(403);
        assertThat(create.body()).contains("SET_CREDENTIALS");
        assertThat(appUsers.findByUsername("needs-creds")).isEmpty();
    }

    @Test
    void aTokenCreatesAnOperatorAndTheConsoleSeesIt() throws Exception {
        ApiTokenService.Issued issued = issue("u-creator", Set.of("MANAGE_APP_USERS", "SET_CREDENTIALS"));
        HttpResponse<String> dry = post(issued.token(), USERS + "?dryRun=true", newUser("dry-op", "SYSTEMOPERATOR"));
        assertThat(dry.statusCode()).isEqualTo(201);
        assertThat(appUsers.findByUsername("dry-op")).as("a dry run stores nothing").isEmpty();

        HttpResponse<String> created = post(issued.token(), USERS, newUser("api-op", "SYSTEMOPERATOR"));
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.body()).contains("\"username\":\"api-op\"", "\"tier\":\"SYSTEMOPERATOR\"",
                "\"pinned\":false", "\"manageable\":true").doesNotContain("Op-Pass");
        User stored = appUsers.findByUsername("api-op").orElseThrow();
        assertThat(passwords.matches("Op-Pass-12345", stored.passwordHash())).isTrue();
        assertThat(activity.tail(50)).anyMatch(line -> line.contains("appuser.created")
                && line.contains("api:" + issued.record().id()) && line.contains("api-op (SYSTEMOPERATOR)"));

        HttpResponse<String> again = post(issued.token(), USERS, newUser("API-OP", "SYSTEMOPERATOR"));
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(again.body()).contains("user.username-taken");

        HttpResponse<String> likeAToken = post(issued.token(), USERS, newUser("API:7Hq2mXv9Rk4p", "SYSTEMOPERATOR"));
        assertThat(likeAToken.statusCode()).as("the audit log writes tokens that way").isEqualTo(400);
        assertThat(likeAToken.body()).contains("user.invalid-username");
        HttpResponse<String> likeTheServer = post(issued.token(), USERS, newUser("cli", "SYSTEMOPERATOR"));
        assertThat(likeTheServer.statusCode()).isEqualTo(400);
        assertThat(likeTheServer.body()).contains("user.invalid-username", "nor be `system` or `cli`");

        HttpResponse<String> superadmin = post(issued.token(), USERS, newUser("second-root", "SYSTEMSUPERADMIN"));
        assertThat(superadmin.statusCode()).isEqualTo(400);
        assertThat(superadmin.body()).contains("user.invalid-tier");

        HttpResponse<String> admin = post(issued.token(), USERS, newUser("api-admin", "SYSTEMADMIN"));
        assertThat(admin.statusCode()).as("a narrow token cannot make an administrator").isEqualTo(403);
        assertThat(admin.body()).contains("user.tier-not-allowed");
    }

    @Test
    void aTokenNeverReachesThePinnedSuperadminOrAnAccountHoldingMore() throws Exception {
        String token = token("u-reach", Set.of("MANAGE_APP_USERS", "SET_CREDENTIALS"));
        for (String target : List.of("app-master", "app-admin")) {
            HttpResponse<String> edit = patch(token, USERS + "/" + target, "{\"displayName\":\"Taken over\"}");
            assertThat(edit.statusCode()).as(target).isEqualTo(403);
            assertThat(edit.body()).contains("user.beyond-authority");
            assertThat(post(token, USERS + "/" + target + "/reset-password", "{\"password\":\"Owned-123456\"}")
                    .statusCode()).as(target).isEqualTo(403);
            assertThat(delete(token, USERS + "/" + target).statusCode()).as(target).isEqualTo(403);
        }
        assertThat(appUsers.findByPrincipalId("app-master").orElseThrow().displayName()).isEqualTo("Root");
        HttpResponse<String> list = get(token, USERS);
        assertThat(list.body()).contains("\"id\":\"app-master\"", "\"pinned\":true");
    }

    @Test
    void anOperatorIsChangedSuspendedResumedGivenAPasswordAndDeleted() throws Exception {
        ApiTokenService.Issued issued = issue("u-lifecycle", Set.of("MANAGE_APP_USERS", "SET_CREDENTIALS"));
        String token = issued.token();
        String id = id(post(token, USERS, newUser("cycle-op", "SYSTEMOPERATOR")).body());

        HttpResponse<String> edited = patch(token, USERS + "/" + id,
                "{\"displayName\":\"Cycle\",\"email\":\"cycle@example.test\"}");
        assertThat(edited.statusCode()).isEqualTo(200);
        assertThat(edited.body()).contains("\"displayName\":\"Cycle\"", "\"email\":\"cycle@example.test\"");

        assertThat(post(token, USERS + "/" + id + "/suspend", null).body()).contains("\"enabled\":false");
        assertThat(appUsers.findByPrincipalId(id).orElseThrow().enabled()).isFalse();
        assertThat(post(token, USERS + "/" + id + "/resume", null).body()).contains("\"enabled\":true");

        HttpResponse<String> reset = post(token, USERS + "/" + id + "/reset-password",
                "{\"password\":\"New-Pass-98765\"}");
        assertThat(reset.statusCode()).isEqualTo(200);
        assertThat(passwords.matches("New-Pass-98765", appUsers.findByPrincipalId(id).orElseThrow().passwordHash()))
                .isTrue();

        HttpResponse<String> dryDelete = delete(token, USERS + "/" + id + "?dryRun=true");
        assertThat(dryDelete.statusCode()).isEqualTo(200);
        assertThat(appUsers.findByPrincipalId(id)).isPresent();
        assertThat(delete(token, USERS + "/" + id).statusCode()).isEqualTo(200);
        assertThat(appUsers.findByPrincipalId(id)).isEmpty();
        String actor = "api:" + issued.record().id();
        for (String action : List.of("appuser.updated", "appuser.suspended", "appuser.resumed",
                "appuser.password-reset", "appuser.deleted")) {
            assertThat(activity.tail(100)).as(action).anyMatch(line -> line.contains(action) && line.contains(actor));
        }
    }

    @Test
    void changingARecoveryAddressNeedsTheCredentialsCapability() throws Exception {
        String creator = token("u-addr-creator", Set.of("MANAGE_APP_USERS", "SET_CREDENTIALS"));
        String id = id(post(creator, USERS, newUser("addr-op", "SYSTEMOPERATOR")).body());
        String narrow = token("u-addr-narrow", Set.of("MANAGE_APP_USERS"));
        assertThat(patch(narrow, USERS + "/" + id, "{\"displayName\":\"Fine\"}").statusCode()).isEqualTo(200);
        HttpResponse<String> email = patch(narrow, USERS + "/" + id, "{\"email\":\"attacker@example.test\"}");
        assertThat(email.statusCode()).isEqualTo(403);
        assertThat(email.body()).contains("SET_CREDENTIALS");
        assertThat(post(narrow, USERS + "/" + id + "/reset-password", "{\"password\":\"Pw-123456789\"}")
                .statusCode()).isEqualTo(403);
    }

    @Test
    void thePinnedSuperadminKeepsItsGuardsForAPersonToo() {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        Caller person = Caller.person(master, null);
        assertThatThrownBy(() -> operations.delete(person, "app-master", Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "user.pinned-delete");
        assertThatThrownBy(() -> operations.setEnabled(person, "app-master", false, Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "user.pinned-suspend");
        assertThatThrownBy(() -> operations.edit(person, "app-master", mx.quest.runway.ops.Patch.keep(),
                mx.quest.runway.ops.Patch.keep(), mx.quest.runway.ops.Patch.of("SYSTEMOPERATOR"), Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "user.pinned-tier");

        // A wildcard administrator cannot delete their own account (nor, so, can a token delete its issuer).
        RunwayUserDetails admin = new RunwayUserDetails(appUsers.findByPrincipalId("app-admin").orElseThrow());
        // ... nor set the pinned superadmin's password or recovery address: only its Account screen does.
        assertThatThrownBy(() -> operations.resetPassword(Caller.person(admin, null), "app-master", "Taken-over-1",
                Mode.APPLY)).isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "user.pinned-credentials");
        assertThatThrownBy(() -> operations.edit(Caller.person(admin, null), "app-master",
                mx.quest.runway.ops.Patch.keep(), mx.quest.runway.ops.Patch.of("attacker@example.test"),
                mx.quest.runway.ops.Patch.keep(), Mode.APPLY)).isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "user.pinned-credentials");
        assertThat(operations.edit(Caller.person(admin, null), "app-master", mx.quest.runway.ops.Patch.of("Root"),
                mx.quest.runway.ops.Patch.keep(), mx.quest.runway.ops.Patch.keep(), Mode.DRY_RUN))
                .as("its display name stays editable").isNotNull();
        assertThatThrownBy(() -> operations.resetPassword(person, "app-master", "Own-choice-1", Mode.DRY_RUN))
                .as("not even by itself here").isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "user.pinned-credentials");
        assertThatThrownBy(() -> operations.delete(Caller.person(admin, null), "app-admin", Mode.DRY_RUN))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "user.self-delete");
        assertThat(appUsers.findByPrincipalId("app-admin")).isPresent();

        RunwayUserDetails operator = new RunwayUserDetails(appUsers.findByPrincipalId("app-op").orElseThrow());
        assertThatThrownBy(() -> operations.list(Caller.person(operator, null)))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "auth.forbidden");
    }

    @Test
    void permissionsAreBoundedByWhatTheTokenHolds() throws Exception {
        ApiTokenService.Issued issued = issue("p-manager", Set.of("MANAGE_APP_USERS", "SET_CREDENTIALS",
                "VIEW_AUDIT"));
        String token = issued.token();
        String opId = id(post(token, USERS, newUser("perm-op", "SYSTEMOPERATOR")).body());

        HttpResponse<String> matrix = get(token, "/__api/v1/app/permissions");
        assertThat(matrix.statusCode()).isEqualTo(200);
        assertThat(matrix.body()).contains("\"assignableRoles\":[", "SYSTEMADMIN", "\"grantablePermissions\":[",
                "VIEW_AUDIT").doesNotContain("\"MANAGE_PLUGINS\"");

        HttpResponse<String> role = post(token, "/__api/v1/app/roles", "{\"name\":\"auditors\"}");
        assertThat(role.statusCode()).isEqualTo(201);
        assertThat(put(token, "/__api/v1/app/roles/auditors/permissions/VIEW_AUDIT").statusCode()).isEqualTo(200);
        HttpResponse<String> beyond = put(token, "/__api/v1/app/roles/auditors/permissions/VIEW_BANDWIDTH");
        assertThat(beyond.statusCode()).isEqualTo(403);
        assertThat(beyond.body()).contains("permission.beyond-authority");

        assertThat(put(token, "/__api/v1/app/users/" + opId + "/roles/auditors").statusCode()).isEqualTo(200);
        assertThat(grants.appGrants().rolesOf(opId)).as("assigned").contains("auditors");
        HttpResponse<String> admin = put(token, "/__api/v1/app/users/" + opId + "/roles/SYSTEMADMIN");
        assertThat(admin.statusCode()).isEqualTo(403);
        assertThat(admin.body()).contains("role.beyond-authority");
        HttpResponse<String> master = put(token, "/__api/v1/app/users/app-master/permissions/VIEW_AUDIT");
        assertThat(master.statusCode()).isEqualTo(403);
        assertThat(master.body()).contains("user.beyond-authority");

        HttpResponse<String> dry = delete(token, "/__api/v1/app/users/" + opId + "/roles/auditors?dryRun=true");
        assertThat(dry.statusCode()).isEqualTo(200);
        assertThat(grants.appGrants().rolesOf(opId)).as("a dry run takes nothing away").contains("auditors");

        // A dry run refuses what the change would refuse, and changes nothing.
        assertThat(post(token, "/__api/v1/app/roles?dryRun=true", "{\"name\":\"bad name!\"}").statusCode())
                .isEqualTo(422);
        assertThat(post(token, "/__api/v1/app/roles?dryRun=true", "{\"name\":\"auditors\"}").statusCode())
                .as("a taken name").isEqualTo(422);
        assertThat(post(token, "/__api/v1/app/roles?dryRun=true", "{\"name\":\"fresh\"}").statusCode())
                .isIn(200, 201);
        assertThat(get(token, "/__api/v1/app/permissions").body()).doesNotContain("\"fresh\"");
        HttpResponse<String> ghost = put(token, "/__api/v1/app/users/" + opId + "/roles/ghosts?dryRun=true");
        assertThat(ghost.statusCode()).as(ghost.body()).isIn(403, 422);
        assertThat(delete(token, "/__api/v1/app/users/" + opId + "/roles/auditors").statusCode()).isEqualTo(200);
        assertThat(delete(token, "/__api/v1/app/roles/auditors").statusCode()).isEqualTo(200);
        String actor = "api:" + issued.record().id();
        for (String action : List.of("permissions.role-created", "permissions.role-permission-granted",
                "permissions.role-assigned", "permissions.role-revoked", "permissions.role-deleted")) {
            assertThat(activity.tail(100)).as(action).anyMatch(line -> line.contains(action) && line.contains(actor));
        }
        String encoded = URLEncoder.encode("no|such", StandardCharsets.UTF_8);
        assertThat(put(token, "/__api/v1/app/users/" + opId + "/permissions/" + encoded).statusCode())
                .isEqualTo(422);
    }

    /**
     * The bound that counts for an ordinary user: every key they hold, whichever way they came by it, must be on the
     * token. Otherwise a token that may set credentials would sign in as someone who may do more.
     */
    @Test
    void aTokenReachesAnOperatorOnlyWhileItHoldsEveryKeyTheyHold() throws Exception {
        RunwayUserDetails root = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        Caller person = Caller.person(root, null);
        String narrow = token("r-narrow", Set.of("MANAGE_APP_USERS", "SET_CREDENTIALS", "VIEW_AUDIT"));
        String wide = token("r-wide", Set.of("MANAGE_APP_USERS", "SET_CREDENTIALS", "VIEW_AUDIT", "MANAGE_SITE_HOSTS"));
        String direct = id(post(narrow, USERS, newUser("reach-direct", "SYSTEMOPERATOR")).body());
        String viaRole = id(post(narrow, USERS, newUser("reach-role", "SYSTEMOPERATOR")).body());
        permissions.grantPermission(person, direct, "MANAGE_SITE_HOSTS", Mode.APPLY);
        permissions.createRole(person, "reach-base", List.of(), Mode.APPLY);
        permissions.createRole(person, "reach-hosts", List.of("reach-base"), Mode.APPLY);
        permissions.grantToRole(person, "reach-base", "MANAGE_SITE_HOSTS", Mode.APPLY);
        permissions.assignRole(person, viaRole, "reach-hosts", Mode.APPLY); // the key comes through an inherited role

        for (String id : List.of(direct, viaRole)) {
            User before = appUsers.findByPrincipalId(id).orElseThrow();
            String user = USERS + "/" + id;
            for (HttpResponse<String> refused : List.of(
                    patch(narrow, user, "{\"displayName\":\"Mine\"}"),
                    post(narrow, user + "/reset-password", "{\"password\":\"Taken-over-1\"}"),
                    post(narrow, user + "/suspend", "{}"),
                    delete(narrow, user),
                    put(narrow, user + "/permissions/VIEW_AUDIT"),
                    put(narrow, user + "/roles/reach-base"))) {
                assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
                assertThat(refused.body()).contains("user.beyond-authority");
            }
            assertThat(appUsers.findByPrincipalId(id)).contains(before);
            assertThat(post(wide, user + "/reset-password", "{\"password\":\"Agreed-new-1\"}").statusCode())
                    .as("a token that holds the key too reaches them").isEqualTo(200);
        }
    }

    /** A change of a role reaches everyone who holds it, so it is refused while one of them is beyond the token. */
    @Test
    void aTokenChangesARoleOnlyWhileEveryHolderIsWithinItsReach() throws Exception {
        Caller person = Caller.person(new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow()),
                null);
        String token = token("r-roles", Set.of("MANAGE_APP_USERS", "SET_CREDENTIALS", "VIEW_AUDIT"));
        String roles = "/__api/v1/app/roles/";
        for (String name : List.of("shared", "shared-parent", "shared-child")) {
            assertThat(post(token, "/__api/v1/app/roles", "{\"name\":\"" + name + "\"}").statusCode()).isEqualTo(201);
        }
        assertThat(put(token, roles + "shared/permissions/VIEW_AUDIT").statusCode()).isEqualTo(200);
        assertThat(put(token, roles + "shared-child/inherits/shared").statusCode()).isEqualTo(200);
        assertThat(put(token, roles + "shared/inherits/shared-parent").statusCode()).isEqualTo(200);
        String holder = id(post(token, USERS, newUser("role-holder", "SYSTEMOPERATOR")).body());
        permissions.assignRole(person, holder, "shared-child", Mode.APPLY); // holds `shared` through `shared-child`
        permissions.grantPermission(person, holder, "VIEW_BANDWIDTH", Mode.APPLY); // and more than the token

        for (String query : List.of("?dryRun=true", "")) {
            for (HttpResponse<String> refused : List.of(
                    delete(token, roles + "shared/permissions/VIEW_AUDIT" + query),
                    put(token, roles + "shared/permissions/VIEW_AUDIT" + query),
                    delete(token, roles + "shared/inherits/shared-parent" + query),
                    put(token, roles + "shared/inherits/shared-parent" + query),
                    delete(token, roles + "shared-child" + query),
                    delete(token, roles + "SYSTEMOPERATOR/permissions/VIEW_AUDIT" + query))) {
                assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
                assertThat(refused.body()).contains("role.beyond-authority", "role-holder");
            }
        }
        permissions.revokePermission(person, holder, "VIEW_BANDWIDTH", Mode.APPLY);
        assertThat(delete(token, roles + "shared/permissions/VIEW_AUDIT").statusCode())
                .as("every holder is within reach again").isEqualTo(200);
        permissions.revokeRole(person, holder, "shared-child", Mode.APPLY);
        for (String name : List.of("shared-child", "shared", "shared-parent")) {
            permissions.deleteRole(person, name, Mode.APPLY);
        }
    }

    /** A permission can be planted on no name that is not a role, nor wait in the file for a role of that name. */
    @Test
    void aRoleThatDoesNotExistTakesNoPermissionAndANewOneStartsWithNone() throws Exception {
        String token = token("r-ghost", Set.of("MANAGE_APP_USERS", "VIEW_AUDIT"));
        var before = grants.appGrants();
        for (String query : List.of("?dryRun=true", "")) {
            HttpResponse<String> put = put(token, "/__api/v1/app/roles/ghost/permissions/VIEW_AUDIT" + query);
            assertThat(put.statusCode()).as(put.body()).isEqualTo(422);
            assertThat(put.body()).contains("permissions.invalid", "no such role");
            assertThat(delete(token, "/__api/v1/app/roles/ghost/permissions/VIEW_AUDIT" + query).statusCode())
                    .isEqualTo(422);
        }
        assertThat(grants.appGrants()).isEqualTo(before);

        grants.updateAppGrants(file -> file.withRoleGrant("late", "VIEW_AUDIT").withUserRole("app-op", "late"));
        assertThat(post(token, "/__api/v1/app/roles?dryRun=true", "{\"name\":\"late\"}").statusCode()).isEqualTo(201);
        assertThat(grants.appGrants().roleGrantsOf("late")).as("a dry run cleans nothing").isNotEmpty();
        assertThat(post(token, "/__api/v1/app/roles", "{\"name\":\"late\"}").statusCode()).isEqualTo(201);
        assertThat(grants.appGrants().roleGrantsOf("late")).isEmpty();
        assertThat(grants.appGrants().rolesOf("app-op")).doesNotContain("late");
        assertThat(delete(token, "/__api/v1/app/roles/late").statusCode()).isEqualTo(200);
    }

    @Test
    void aSiteCallerReachesNone() throws Exception {
        RunwayUserDetails siteAdmin = new RunwayUserDetails(siteUsers.findByPrincipalId("acme", "acme-admin")
                .orElseThrow());
        String siteToken = tokens.issue(siteAdmin, new ApiTokenService.IssueRequest("site-appusers", Realm.TENANT,
                "acme", Set.of("MANAGE_USERS"), 30, List.of())).token();
        assertThat(get(siteToken, USERS).statusCode()).isEqualTo(403);
        assertThat(get(siteToken, "/__api/v1/app/permissions").statusCode()).isEqualTo(403);
        assertThatThrownBy(() -> permissions.view(Caller.person(siteAdmin, "acme")))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "auth.wrong-realm");
    }

    // --- helpers ---

    private static String newUser(String username, String tier) {
        return "{\"username\":\"" + username + "\",\"password\":\"Op-Pass-12345\",\"tier\":\"" + tier + "\"}";
    }

    private static String id(String body) {
        Matcher m = ID.matcher(body);
        assertThat(m.find()).as(body).isTrue();
        return m.group(1);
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
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token).GET());
    }

    private HttpResponse<String> post(String token, String path, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token);
        return send(json == null ? b.POST(HttpRequest.BodyPublishers.noBody())
                : b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    private HttpResponse<String> put(String token, String path) throws Exception {
        return send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token)
                .PUT(HttpRequest.BodyPublishers.noBody()));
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
