package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import mx.quest.runway.twofactor.TwoFactorTestCodes;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/** The sign-in settings and the removal of somebody's second factor, over HTTP. */
@TestPropertySource(properties = "runway.security.secret-key=a long platform key for the tests")
class ApiSignInEndToEndTest extends SiteApiTestBase {

    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private TwoFactorService twoFactor;
    @Autowired
    private SignInSettingsStore settings;
    @Autowired
    private AppActivityLog activity;
    @Autowired
    private PermissionCatalog permissions;

    private String platformToken(String name, String... keys) {
        RunwayUserDetails root = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(root, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, Set.of(keys), 30,
                List.of())).token();
    }

    private HttpResponse<String> app(String token, String method, String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.boundPort()
                + "/__api/v1/app/" + path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void enrol(AccountRef account) {
        twoFactor.remove(account);
        String secret = TwoFactorTestCodes.newSecret();
        twoFactor.enable(account, secret, TwoFactorTestCodes.current(secret)).orElseThrow();
    }

    @Test
    void aSiteSetsItsOwnRulesAndCannotUndoThePlatforms() throws Exception {
        String reader = token("acme", "si-reader", "READ_SITE_SETTINGS");
        call(reader, "GET", "acme/sign-in", null, 200, "\"rememberDays\":30");
        call(reader, "PATCH", "acme/sign-in", "{\"rememberDays\":1}", 403, "CONFIGURE_SITE");
        call(reader, "GET", "beta/sign-in", null, 403, "auth.wrong-realm");
        String writer = token("acme", "si-writer", "CONFIGURE_SITE");
        call(writer, "PATCH", "acme/sign-in?dryRun=true", "{\"twoFactorRequired\":true,\"rememberDays\":7}", 200,
                "\"twoFactorRequired\":true");
        assertThat(settings.requiredOn("acme")).as("a dry run changes nothing").isFalse();
        call(writer, "PATCH", "acme/sign-in", "{\"twoFactorRequired\":true,\"rememberDays\":7}", 200,
                "\"rememberDays\":7");
        assertThat(settings.requiredOn("acme")).isTrue();
        assertThat(settings.requiredOn("beta")).isFalse();
        call(writer, "PATCH", "acme/sign-in", "{\"rememberDays\":366}", 400, "sign-in.invalid-days");
        call(writer, "PATCH", "acme/sign-in", "{\"twoFactorRequired\":null}", 400, "request.invalid-field");
        call(writer, "PATCH", "acme/sign-in", "{\"twoFactorRequiredOnSites\":false}", 400, "request.unknown-field");
        assertThat(settings.site("acme").days()).isEqualTo(7);

        String platform = platformToken("si-platform", "CONFIGURE_PLATFORM");
        assertThat(app(platform, "PATCH", "sign-in", "{\"twoFactorRequiredOnSites\":true}").statusCode()).isEqualTo(200);
        call(writer, "PATCH", "acme/sign-in", "{\"twoFactorRequired\":false,\"rememberDays\":null}", 200,
                "\"requiredByPlatform\":true");
        assertThat(settings.requiredOn("acme")).isTrue();
        assertThat(settings.site("acme").days()).isEqualTo(30);
        assertThat(app(platform, "PATCH", "sign-in", "{\"twoFactorRequiredOnSites\":false}").statusCode()).isEqualTo(200);
        assertThat(activity.tail(50)).anyMatch(line -> line.contains("platform.sign-in-changed"));
        assertThat(app(platformToken("si-blind", "VIEW_AUDIT"), "GET", "sign-in", null).statusCode()).isEqualTo(403);
    }

    @Test
    void aSiteUsersSecondFactorIsRemovedOnlyByWhoMaySetTheirPassword() throws Exception {
        siteUsers.save("acme", new User("acme-op", "op", siteUsers.findByPrincipalId("acme", "acme-admin").orElseThrow()
                .passwordHash(), "Op", "", true, false, Realm.TENANT, Set.of(Roles.OPERATOR), List.of()));
        AccountRef op = AccountRef.siteUser("acme", "acme-op");
        AccountRef issuer = AccountRef.siteUser("acme", "acme-admin");
        enrol(op);
        enrol(issuer);
        String weak = token("acme", "tf-weak", "MANAGE_USERS");
        call(weak, "GET", "acme/users/acme-op", null, 200, "\"twoFactor\":true");
        call(weak, "DELETE", "acme/users/acme-op/two-factor", null, 403, "SET_SITE_CREDENTIALS");
        String token = token("acme", "tf-remover", "MANAGE_USERS", "SET_SITE_CREDENTIALS");
        call(token, "DELETE", "acme/users/acme-admin/two-factor", null, 403, "user.beyond-authority");
        call(token, "DELETE", "acme/users/acme-op/two-factor?dryRun=true", null, 200, "acme-op");
        assertThat(twoFactor.status(op)).isPresent();
        call(token, "DELETE", "acme/users/acme-op/two-factor", null, 200, "\"twoFactor\":false");
        assertThat(twoFactor.status(op)).isEmpty();
        assertThat(twoFactor.status(issuer)).as("the issuer keeps theirs").isPresent();
        call(token, "DELETE", "acme/users/acme-op/two-factor", null, 409, "user.no-two-factor");
        call(token, "DELETE", "acme/users/nobody/two-factor", null, 404, "user.not-found");
        org.mockito.Mockito.verify(siteLog).auditNow(org.mockito.ArgumentMatchers.eq("acme"),
                org.mockito.ArgumentMatchers.startsWith("api:"), org.mockito.ArgumentMatchers.eq("user.two-factor-removed"),
                org.mockito.ArgumentMatchers.contains("op"));
    }

    @Test
    void theSuperadminsOwnIsNeverRemovedAndADeletedAccountLeavesNothing() throws Exception {
        AccountRef root = AccountRef.platform("app-master");
        AccountRef gone = AccountRef.platform("app-gone");
        enrol(root);
        appUsers.save(new User("app-gone", "gone", "x", "Gone", "", true, false, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        enrol(gone);
        String token = platformToken("tf-platform", "MANAGE_APP_USERS", "SET_CREDENTIALS");
        HttpResponse<String> refused = app(token, "DELETE", "users/app-master/two-factor", null);
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(refused.body()).contains("user.beyond-authority");
        assertThat(twoFactor.status(root)).isPresent();
        assertThat(app(token, "DELETE", "users/app-gone", null)).satisfies(answer -> {
            assertThat(answer.statusCode()).isEqualTo(200);
            assertThat(answer.body()).as("the user as they were").contains("\"twoFactor\":true");
        });
        assertThat(twoFactor.status(gone)).isEmpty();
    }

    @Test
    void repairingADamagedFileIsRecordedAndADryRunSaysItWillBeReadable() throws Exception {
        String writer = token("acme", "si-repair", "CONFIGURE_SITE");
        String platform = platformToken("si-repair-app", "CONFIGURE_PLATFORM");
        Path own = layout.external().resolve(SignInSettingsStore.FILE);
        Path site = layout.siteDir("acme").resolve(SignInSettingsStore.FILE);
        try {
            Files.writeString(own, "x: {{{ damaged");
            Files.writeString(site, "x: {{{ damaged");
            call(writer, "GET", "acme/sign-in", null, 200, "\"readable\":false");
            call(writer, "PATCH", "acme/sign-in?dryRun=true", "{}", 200, "\"readable\":true");
            call(writer, "PATCH", "acme/sign-in", "{}", 200, "\"readable\":true");
            org.mockito.Mockito.verify(siteLog).auditNow(org.mockito.ArgumentMatchers.eq("acme"),
                    org.mockito.ArgumentMatchers.startsWith("api:"),
                    org.mockito.ArgumentMatchers.eq("site.sign-in-changed"),
                    org.mockito.ArgumentMatchers.contains("replaced=damaged-file"));
            assertThat(app(platform, "PATCH", "sign-in?dryRun=true", "{}").body()).contains("\"readable\":true");
            assertThat(app(platform, "GET", "sign-in", null).body()).contains("\"readable\":false");
            assertThat(app(platform, "PATCH", "sign-in", "{\"twoFactorRequired\":true}").body())
                    .contains("\"readable\":true");
            assertThat(activity.tail(50)).anyMatch(line -> line.contains("platform.sign-in-changed")
                    && line.contains("replaced=damaged-file"));
        } finally {
            Files.deleteIfExists(own);
            Files.deleteIfExists(site);
        }
    }

    @Test
    void whoMayNotChangeThePlatformsLearnsNothingFromTheBody() throws Exception {
        HttpResponse<String> answer = app(platformToken("si-reads", "READ_SETTINGS"), "PATCH", "sign-in", "{\"x\":1}");
        assertThat(answer.statusCode()).isEqualTo(403);
    }

    @Test
    void aPlatformUsersSecondFactorIsRemoved() throws Exception {
        AccountRef lost = AccountRef.platform("app-lost");
        appUsers.save(new User("app-lost", "lost", "x", "Lost", "", true, false, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        enrol(lost);
        HttpResponse<String> weak = app(platformToken("tf-app-weak", "MANAGE_APP_USERS"), "DELETE",
                "users/app-lost/two-factor", null);
        assertThat(weak.statusCode()).isEqualTo(403);
        assertThat(weak.body()).contains("SET_CREDENTIALS");
        assertThat(twoFactor.status(lost)).isPresent();
        String token = platformToken("tf-app", "MANAGE_APP_USERS", "SET_CREDENTIALS");
        assertThat(app(token, "DELETE", "users/app-lost/two-factor", null).statusCode()).isEqualTo(200);
        assertThat(twoFactor.status(lost)).isEmpty();
        assertThat(app(token, "DELETE", "users/app-lost/two-factor", null).statusCode()).isEqualTo(409);
        assertThat(activity.tail(50)).anyMatch(line -> line.contains("appuser.two-factor-removed") && line.contains("lost"));
    }

    /** With every key of the site a token may act on its issuer too, and then only this rule stands. */
    @Test
    void aTokenWithEveryKeyStillDoesNotRemoveItsIssuersOwn() throws Exception {
        AccountRef issuer = AccountRef.siteUser("acme", "acme-admin");
        enrol(issuer);
        String token = token("acme", "tf-all", permissions.all().stream().filter(p -> p.realm() == Realm.TENANT)
                .map(Permission::key).toArray(String[]::new));
        call(token, "DELETE", "acme/users/acme-admin/two-factor", null, 403, "user.own-two-factor");
        assertThat(twoFactor.status(issuer)).isPresent();
    }

    /** Over the real server: the container, not the application, writes this cookie. */
    @Test
    void noScriptCanReadTheSessionCookie() {
        assertThat(visit("acme", "/login").text().lines().filter(line -> line.toLowerCase().startsWith("set-cookie: jsessionid")))
                .hasSize(1).allMatch(line -> line.contains("HttpOnly"));
    }
}
