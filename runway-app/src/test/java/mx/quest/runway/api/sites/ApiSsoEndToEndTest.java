package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.users.SiteUserOperations;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.FakeProvider;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoSecrets;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.sso.SsoTestPeople;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.TwoFactorStore;

/** The sign-in providers and the removal of somebody's links, over HTTP. */
@TestPropertySource(properties = "runway.security.secret-key=a long platform key for the tests")
class ApiSsoEndToEndTest extends SiteApiTestBase {

    private static final String PROVIDER = "{\"name\":\"Example ID\",\"issuer\":\"https://login.example.com\","
            + "\"clientId\":\"runway\",\"clientSecret\":\"very-secret\"}";

    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private SsoSettingsStore settings;
    @Autowired
    private SsoSecrets secrets;
    @Autowired
    private SsoLinkStore links;
    @Autowired
    private AppActivityLog activity;
    @Autowired
    private TenantMasterStore masters;
    @Autowired
    private SiteUserOperations operations;

    @BeforeEach
    void none() {
        settings.change(now -> SsoSettings.NONE);
    }

    private String platformToken(String name, String... keys) {
        RunwayUserDetails root = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(root, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, Set.of(keys), 30,
                List.of())).token();
    }

    private String app(String token, String method, String path, String body, int status, String contains) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.boundPort()
                + "/__api/v1/app/" + path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> answer = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(answer.statusCode()).as(method + " " + path + ": " + answer.body()).isEqualTo(status);
        assertThat(answer.body()).contains(contains).doesNotContain("very-secret", "ENC(");
        return answer.body();
    }

    @Test
    void aProviderIsAddedChangedAndRemovedAndItsSecretNeverShown() throws Exception {
        String token = platformToken("sso-writer", "CONFIGURE_PLATFORM", "SET_CREDENTIALS", "VIEW_TENANCIES");
        app(token, "PUT", "sso/idp?dryRun=true", PROVIDER, 200, "\"enabled\":true");
        assertThat(settings.current().providers()).isEmpty();
        app(token, "PUT", "sso/idp", PROVIDER, 200, "\"clientSecretSet\":true");
        assertThat(secrets.clientSecret(settings.current().provider("idp").orElseThrow())).contains("very-secret");
        app(token, "PUT", "sso/idp", "{\"name\":\"Other name\"}", 200, "\"clientSecretSet\":true");
        app(token, "PUT", "sso/idp", "{\"issuer\":\"https://evil.example.com\"}", 400, "\"clientSecret\"");
        app(token, "PUT", "sso/idp", "{\"issuer\":\"http://login.example.com\",\"clientSecret\":\"x\"}", 400, "\"issuer\"");
        app(token, "PUT", "sso/idp", "{\"clientSecret\":null}", 400, "request.invalid-field");
        app(token, "PUT", "sso/Not_An_Id", PROVIDER, 400, "sso.invalid");
        assertThat(settings.current().provider("idp").orElseThrow().issuer()).isEqualTo("https://login.example.com");
        app(token, "PUT", "sso/idp/platform", "{\"signIn\":true,\"required\":true}", 200, "\"required\":true");
        app(token, "PUT", "sso/idp/sites/acme", "{\"signIn\":true,\"plugins\":true}", 200, "\"siteId\":\"acme\"");
        app(token, "PUT", "sso/idp/sites/nowhere", "{\"signIn\":true}", 404, "site.not-found");
        app(token, "PUT", "sso/idp/sites/acme", "{\"required\":true}", 400, "sso.invalid");
        app(token, "PUT", "sso/idp/platform", "{\"signIn\":true,\"plugins\":true}", 400, "sso.invalid");
        app(token, "PUT", "sso/idp/sites/acme", "{}", 200, "\"siteId\":null");
        assertThat(settings.current().provider("idp").orElseThrow().use("acme")).isEmpty();
        assertThat(settings.current().requiredOn(SsoSettings.PLATFORM)).isTrue();
        app(platformToken("sso-reader", "READ_SETTINGS"), "GET", "sso", null, 200, "Other name");
        app(token, "DELETE", "sso/idp", null, 200, "Other name");
        app(token, "GET", "sso/idp", null, 404, "sso.not-found");
        assertThat(settings.current().requiredOn(SsoSettings.PLATFORM)).isFalse();
        assertThat(activity.tail(50)).anyMatch(line -> line.contains("platform.sso-provider-saved"))
                .noneMatch(line -> line.contains("very-secret"));
    }

    @Test
    void whoMayNotMakeAccountsCannotWriteOrMoveARuleThatDoes() throws Exception {
        String weak = platformToken("sso-weak", "CONFIGURE_PLATFORM", "SET_CREDENTIALS");
        String rule = "{\"signIn\":true,\"create\":{\"claim\":\"groups\",\"value\":\"staff\",\"role\":\"%s\"}}";
        app(platformToken("sso-weaker", "CONFIGURE_PLATFORM"), "PUT", "sso/idp", PROVIDER, 403, "SET_CREDENTIALS");
        app(platformToken("sso-other", "MANAGE_APP_USERS", "SET_CREDENTIALS"), "PUT", "sso/idp", PROVIDER, 403, "CONFIGURE_PLATFORM");
        app(weak, "PUT", "sso/idp", PROVIDER, 200, "");
        app(weak, "PUT", "sso/idp/platform", rule.formatted("SYSTEMOPERATOR"), 403, "MANAGE_APP_USERS");
        app(weak, "PUT", "sso/idp/sites/acme", rule.formatted("OPERATOR"), 403, "MANAGE_TENANT_MASTERS");
        String users = platformToken("sso-users", "CONFIGURE_PLATFORM", "SET_CREDENTIALS", "MANAGE_APP_USERS");
        app(users, "PUT", "sso/idp/platform", rule.formatted("SYSTEMADMIN"), 403, "\"create.role\"");
        app(users, "PUT", "sso/idp/platform", rule.formatted("SYSTEMSUPERADMIN"), 400, "sso.invalid");
        app(users, "PUT", "sso/idp/platform", rule.formatted("ADMIN"), 400, "sso.invalid");
        String sites = platformToken("sso-sites", "CONFIGURE_PLATFORM", "SET_CREDENTIALS", "MANAGE_TENANT_MASTERS",
                "VIEW_TENANCIES");
        app(sites, "PUT", "sso/idp/sites/acme", rule.formatted("SUPERADMIN"), 400, "sso.invalid");
        app(sites, "PUT", "sso/idp/sites/acme", rule.formatted("ADMIN"), 200, "\"value\":\"staff\"");
        // Another issuer behind the same rule makes accounts for people of the editor's choice.
        app(weak, "PUT", "sso/idp", "{\"issuer\":\"https://evil.example.com\",\"clientSecret\":\"x\"}", 403, "MANAGE_TENANT_MASTERS");
        app(weak, "PUT", "sso/idp", "{\"clientId\":\"other\",\"clientSecret\":\"x\"}", 403, "MANAGE_TENANT_MASTERS");
        assertThat(settings.current().provider("idp").orElseThrow().issuer()).isEqualTo("https://login.example.com");
    }

    @Test
    void theCheckSaysWhatIsWrong() throws Exception {
        String token = platformToken("sso-check", "CONFIGURE_PLATFORM", "SET_CREDENTIALS");
        try (FakeProvider provider = new FakeProvider()) {
            app(token, "PUT", "sso/idp", PROVIDER.replace("https://login.example.com", provider.issuer()), 200, "");
            app(token, "POST", "sso/idp/check", null, 200, "\"usable\":true");
            provider.published = java.util.Map.of();
            app(token, "POST", "sso/idp/check", null, 200, "no RS256 or ES256 key");
        }
        app(token, "POST", "sso/idp/check", null, 200, "\"usable\":false");
        app(token, "POST", "sso/nobody/check", null, 404, "sso.not-found");
    }

    @Test
    void linksAreRemovedByWhoMaySetThePasswordAndGoWithTheAccount() throws Exception {
        siteUsers.save("acme", new User("acme-op", "op", "x", "Op", "", true, false, Realm.TENANT, Set.of(Roles.OPERATOR),
                List.of()));
        AccountRef op = AccountRef.siteUser("acme", "acme-op");
        links.add(op, Realm.TENANT, SsoTestPeople.person("https://login.example.com", "p1"), false, 1);
        call(token("acme", "pl-weak", "MANAGE_USERS"), "DELETE", "acme/users/acme-op/provider-links", null, 403,
                "SET_SITE_CREDENTIALS");
        String token = token("acme", "pl-remover", "MANAGE_USERS", "SET_SITE_CREDENTIALS", "DELETE_USERS");
        call(token, "GET", "acme/users/acme-op", null, 200, "\"providerLinked\":true");
        call(token, "DELETE", "acme/users/acme-op/provider-links?dryRun=true", null, 200, "acme-op");
        assertThat(links.of(op, Realm.TENANT)).hasSize(1);
        call(token, "DELETE", "acme/users/acme-op/provider-links", null, 200, "\"providerLinked\":false");
        call(token, "DELETE", "acme/users/acme-op/provider-links", null, 409, "user.no-provider-link");
        links.add(op, Realm.TENANT, SsoTestPeople.person("https://login.example.com", "p1"), false, 1);
        call(token, "DELETE", "acme/users/acme-op", null, 200, "\"providerLinked\":true"); // as they were
        assertThat(links.of(op, Realm.TENANT)).isEmpty();

        appUsers.save(new User("app-gone", "gone", "x", "Gone", "", true, false, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        AccountRef gone = AccountRef.platform("app-gone");
        links.add(gone, Realm.APPLICATION, SsoTestPeople.person("https://login.example.com", "p2"), false, 1);
        String platform = platformToken("pl-platform", "MANAGE_APP_USERS", "SET_CREDENTIALS");
        app(platform, "DELETE", "users/app-gone/provider-links", null, 200, "\"providerLinked\":false");
        links.add(gone, Realm.APPLICATION, SsoTestPeople.person("https://login.example.com", "p2"), false, 1);
        app(platform, "DELETE", "users/app-gone", null, 200, "\"providerLinked\":true");
        assertThat(links.of(gone, Realm.APPLICATION)).isEmpty();

        masters.save(new User("boss-gone", "boss", "x", "Boss", "", true, true, Realm.TENANT, Set.of(Roles.SUPERADMIN),
                List.of()));
        AccountRef boss = AccountRef.platform("boss-gone");
        links.add(boss, Realm.TENANT, SsoTestPeople.person("https://login.example.com", "p3"), false, 1);
        app(platformToken("pl-masters", "MANAGE_TENANT_MASTERS"), "DELETE", "site-superadmins/boss-gone", null, 200,
                "\"providerLinked\":true");
        assertThat(links.of(boss, Realm.TENANT)).isEmpty();
    }

    /** A token acts for its issuer: their own way in is theirs to remove, on the Account screen. */
    @Test
    void nobodyRemovesTheirOwnLinksHere() throws Exception {
        AccountRef issuer = AccountRef.siteUser("acme", "acme-admin");
        links.add(issuer, Realm.TENANT, SsoTestPeople.person("https://login.example.com", "own"), false, 1);
        call(token("acme", "pl-own", "MANAGE_USERS", "SET_SITE_CREDENTIALS"), "DELETE",
                "acme/users/acme-admin/provider-links", null, 403, "");
        assertThat(links.of(issuer, Realm.TENANT)).hasSize(1);
        links.forget(issuer, Realm.TENANT);
        RunwayUserDetails person = new RunwayUserDetails(siteUsers.findByPrincipalId("acme", "acme-admin").orElseThrow());
        assertThatThrownBy(() -> operations.removeProviderLinks(Caller.person(person, "acme"), "acme", "acme-admin",
                Mode.DRY_RUN)).hasMessageContaining("Account screen");
    }

    @Test
    void whichSitesUseAProviderIsOnlyForWhoMayListSites() throws Exception {
        String writer = platformToken("sso-blind", "CONFIGURE_PLATFORM", "SET_CREDENTIALS");
        app(writer, "PUT", "sso/idp", PROVIDER, 200, "\"siteCount\":0");
        app(writer, "PUT", "sso/idp/platform", "{\"signIn\":true}", 200, "\"siteId\":null");
        for (String call : List.of("sso/idp/sites/acme?dryRun=true", "sso/idp/sites/acme")) {
            assertThat(app(writer, "PUT", call, "{\"signIn\":true}", 200, "\"siteCount\":1")).doesNotContain("acme");
        }
        String reader = platformToken("sso-reads", "READ_SETTINGS");
        for (String call : List.of("sso", "sso/idp")) {
            assertThat(app(reader, "GET", call, null, 200, "\"siteCount\":1")).contains("\"siteId\":null")
                    .doesNotContain("acme");
        }
        app(platformToken("sso-lists", "READ_SETTINGS", "VIEW_TENANCIES"), "GET", "sso", null, 200, "\"siteId\":\"acme\"");
        assertThat(app(writer, "DELETE", "sso/idp?dryRun=true", null, 200, "\"siteCount\":1")).doesNotContain("acme");
    }

    @Test
    void aRefusalNamesTheFieldAndDoesNotAdviseWhatWouldResetIt() throws Exception {
        String token = platformToken("sso-fields", "CONFIGURE_PLATFORM", "SET_CREDENTIALS", "MANAGE_APP_USERS");
        app(token, "PUT", "sso/idp", PROVIDER, 200, "");
        for (String console : List.of("platform", "sites/acme")) {
            String use = "sso/idp/" + console;
            assertThat(app(token, "PUT", use, "{\"signIn\":true,\"required\":null}", 400, "\"field\":\"required\""))
                    .contains("a field left out is not kept").doesNotContain("Leave the field out");
            app(token, "PUT", use, "{\"signIn\":true,\"create\":{\"claim\":\"groups\",\"value\":\"staff\"}}", 400,
                    "\"field\":\"create.role\"");
            app(token, "PUT", use, "{\"signIn\":true,\"create\":{\"claim\":\"groups\",\"role\":\"OPERATOR\"}}", 400,
                    "\"field\":\"create.");
            app(token, "PUT", use, "{\"signIn\":true,\"create\":{\"claim\":null}}", 400, "\"field\":\"create.claim\"");
            assertThat(app(token, "PUT", use, "{\"signIn\":true,\"create\":{\"value\":5}}", 400,
                    "'create.value' must be a string.")).contains("\"field\":\"create.value\"");
        }
        String none = platformToken("sso-none", "READ_SETTINGS");
        app(none, "PUT", "sso/idp", "{\"x\":1}", 403, "CONFIGURE_PLATFORM");
        app(none, "PUT", "sso/idp/platform", "{\"x\":1}", 403, "CONFIGURE_PLATFORM");
    }

    @Test
    void settingsAndLinksThatCannotBeReadAreSaidAndADryRunAgreesWithTheCall() throws Exception {
        String token = platformToken("sso-damaged", "CONFIGURE_PLATFORM", "SET_CREDENTIALS", "MANAGE_APP_USERS",
                "MANAGE_TENANT_MASTERS");
        appUsers.save(new User("app-stuck", "stuck", "x", "Stuck", "", true, false, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        masters.save(new User("boss-stuck", "stuck", "x", "Boss", "", true, true, Realm.TENANT, Set.of(Roles.SUPERADMIN),
                List.of()));
        siteUsers.save("acme", new User("acme-stuck", "stuck", "x", "Op", "", true, false, Realm.TENANT,
                Set.of(Roles.OPERATOR), List.of()));
        List<Path> damaged = List.of(layout.external().resolve(SsoSettingsStore.FILE),
                layout.external().resolve(SsoLinkStore.FILE), layout.external().resolve(TwoFactorStore.FILE),
                layout.siteDir("acme").resolve(SsoLinkStore.FILE), layout.siteDir("acme").resolve(TwoFactorStore.FILE));
        try {
            for (Path file : damaged) {
                Files.writeString(file, "x: {{{ damaged");
            }
            app(token, "GET", "sso", null, 409, "sso.not-stored");
            app(token, "GET", "sso/idp", null, 409, "sso.not-stored");
            app(token, "POST", "sso/idp/check", null, 409, "sso.not-stored");
            String site = token("acme", "damaged-users", "MANAGE_USERS", "SET_SITE_CREDENTIALS");
            for (String mode : List.of("?dryRun=true", "")) {
                app(token, "PUT", "sso/idp" + mode, PROVIDER, 409, "sso.not-stored");
                app(token, "DELETE", "sso/idp" + mode, null, 409, "sso.not-stored");
                app(token, "DELETE", "users/app-stuck/two-factor" + mode, null, 503, "user.two-factor-unreadable");
                app(token, "DELETE", "users/app-stuck/provider-links" + mode, null, 503, "user.provider-links-unreadable");
                app(token, "DELETE", "site-superadmins/boss-stuck/two-factor" + mode, null, 503, "user.two-factor-unreadable");
                app(token, "DELETE", "site-superadmins/boss-stuck/provider-links" + mode, null, 503,
                        "user.provider-links-unreadable");
                call(site, "DELETE", "acme/users/acme-stuck/two-factor" + mode, null, 503, "user.two-factor-unreadable");
                call(site, "DELETE", "acme/users/acme-stuck/provider-links" + mode, null, 503,
                        "user.provider-links-unreadable");
            }
        } finally {
            for (Path file : damaged) {
                Files.deleteIfExists(file);
            }
        }
    }

    @Test
    void aSitesSignInSaysWhatThePlatformSetForIt() throws Exception {
        String token = platformToken("sso-shown", "CONFIGURE_PLATFORM", "SET_CREDENTIALS", "MANAGE_TENANT_MASTERS");
        String site = token("acme", "sso-seen", "READ_SITE_SETTINGS");
        app(token, "PUT", "sso/idp", PROVIDER, 200, "");
        call(site, "GET", "acme/sign-in", null, 200, "\"providers\":[],\"passwordsRefused\":false");
        app(token, "PUT", "sso/idp/sites/acme", "{\"signIn\":true,\"required\":true,\"create\":{\"claim\":\"groups\","
                + "\"value\":\"staff\",\"role\":\"OPERATOR\"}}", 200, "");
        var shown = call(site, "GET", "acme/sign-in", null, 200, "\"passwordsRefused\":true");
        assertThat(shown.at("/providers/0/name").asString()).isEqualTo("Example ID");
        assertThat(shown.at("/providers/0/createsAccounts").asBoolean()).isTrue();
        assertThat(shown.toString()).as("whom the rule admits is the platform's").doesNotContain("staff");
    }
}
