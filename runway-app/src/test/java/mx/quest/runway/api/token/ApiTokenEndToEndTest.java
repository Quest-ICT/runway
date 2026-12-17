package mx.quest.runway.api.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * API tokens end to end on a real Jetty: issue, the source rule,
 * the realm and site binding, the issuer re-check and suspension, revocation, the site incarnation, the throttle.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiTokenEndToEndTest {

    private static final String PW = "Secret-Pass-7";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-tokens");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        UserStore users = new UserStore(yaml);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        sites.save(new Site("acme", "Acme", List.of("localhost"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
        sites.save(new Site("temp", "Temp", List.of("temp.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
        users.save(layout.siteDir("temp").resolve("users.yml"), new User("temp-admin", "tempadmin", hash, "T", "",
                true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        sites.save(new Site("shop", "Shop", List.of("shop.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(external.resolve("app-users.yml"), new User("app-admin", "admin", hash, "Admin", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_ADMIN), List.of()));
        users.save(external.resolve("app-users.yml"), new User("app-op", "operator", hash, "Op", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-admin", "acmeadmin", hash, "A", "",
                true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-op", "acmeop", hash, "O", "",
                true, false, Realm.TENANT, Set.of(Roles.OPERATOR), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @LocalServerPort
    private int publicPort;
    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private ApiTokenStore store;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private SiteUserStore siteUsers;
    @Autowired
    private ApplicationEventPublisher events;
    @Autowired
    private mx.quest.runway.authz.AuthorizationService authorization;
    @Autowired
    private ApiTokenVerifier verifier;
    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
    private org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping handlerMapping;

    private final HttpClient client = HttpClient.newHttpClient();

    // --- issuing ---

    @Test
    void theMasterIssuesAPlatformTokenThatReadsItselfOnTheListener() throws Exception {
        ApiTokenService.Issued issued = platform("self-read", Set.of("VIEW_TENANCIES", "RESTORE_SITES"));
        assertThat(issued.token()).matches(ApiTokenFormat.PATTERN);
        assertThat(store.find(issued.record().id()).orElseThrow().hash())
                .as("only the hash is stored").isNotEqualTo(issued.token()).hasSize(64);

        HttpResponse<String> response = get(listener.boundPort(), "/__api/v1/app/token", issued.token());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"name\":\"self-read\"", "\"realm\":\"platform\"", "RESTORE_SITES",
                "VIEW_TENANCIES");
        ApiToken stored = store.find(issued.record().id()).orElseThrow();
        assertThat(response.body()).as("no secret, hash or issuer credential in the token's read of itself")
                .doesNotContain(issued.token(), stored.hash(), stored.issuerCredential(),
                        issued.token().substring(issued.token().lastIndexOf('_') + 1));
        assertThat(response.headers().allValues("Set-Cookie")).as("no session").isEmpty();
    }

    @Test
    void anIssuerCanOnlyGiveWhatItHolds() {
        RunwayUserDetails operator = app("app-op");
        assertThat(tokens.mayManage(operator, Realm.APPLICATION, null))
                .as("an ordinary operator does not manage platform tokens").isFalse();
        assertThatThrownBy(() -> tokens.issue(operator, request("op", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES"))))
                .isInstanceOf(ApiTokenException.class).hasFieldOrPropertyWithValue("code", "forbidden");

        RunwayUserDetails siteOperator = site("acme", "acme-op");
        assertThat(tokens.mayManage(siteOperator, Realm.TENANT, "acme")).isFalse();
        RunwayUserDetails siteAdmin = site("acme", "acme-admin");
        assertThat(tokens.mayManage(siteAdmin, Realm.TENANT, "acme")).as("an ADMIN-tier user of the site")
                .isTrue();
        assertThat(tokens.mayManage(siteAdmin, Realm.TENANT, "shop")).as("not another site").isFalse();
        assertThat(tokens.mayManage(app("app-master"), Realm.TENANT, "acme"))
                .as("a platform person never issues a site token").isFalse();

        assertThatThrownBy(() -> tokens.issue(app("app-master"), request("x", Realm.APPLICATION, null,
                Set.of("EDIT_PAGES"))))
                .as("a key of the other realm").isInstanceOf(ApiTokenException.class)
                .hasFieldOrPropertyWithValue("code", "permission-not-held");
        assertThatThrownBy(() -> tokens.issue(app("app-master"), request("x", Realm.APPLICATION, null,
                Set.of("NO_SUCH_KEY"))))
                .isInstanceOf(ApiTokenException.class).hasFieldOrPropertyWithValue("code", "permission-not-held");
    }

    @Test
    void namesExpiryAndRangesAreValidated() {
        RunwayUserDetails master = app("app-master");
        platform("taken-name", Set.of("VIEW_TENANCIES"));
        assertThatThrownBy(() -> tokens.issue(master, request("taken-name", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES")))).hasFieldOrPropertyWithValue("code", "name-taken");
        assertThatThrownBy(() -> tokens.issue(master, request("bad name", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES")))).hasFieldOrPropertyWithValue("code", "name-invalid");
        assertThatThrownBy(() -> tokens.issue(master, new ApiTokenService.IssueRequest("d", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES"), 0, List.of()))).hasFieldOrPropertyWithValue("code", "days-invalid");
        assertThatThrownBy(() -> tokens.issue(master, new ApiTokenService.IssueRequest("c", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES"), 30, List.of("0.0.0.0/0")))).hasFieldOrPropertyWithValue("code",
                "cidr-invalid");
        assertThatThrownBy(() -> tokens.issue(master, new ApiTokenService.IssueRequest("c2", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES"), 30, List.of("not-a-range")))).hasFieldOrPropertyWithValue("code",
                "cidr-invalid");
        assertThatThrownBy(() -> tokens.issue(master, request("none", Realm.APPLICATION, null, Set.of())))
                .hasFieldOrPropertyWithValue("code", "no-permissions");
    }

    // --- the source rule ---

    @Test
    void aTokenWithoutRangesIsRefusedOnThePublicListenerEvenFromLoopback() throws Exception {
        ApiTokenService.Issued issued = platform("loopback-only", Set.of("VIEW_TENANCIES"));
        HttpResponse<String> response = get(publicPort, "/__api/v1/app/token", issued.token());
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("\"code\":\"auth.invalid-token\"");
    }

    @Test
    void aTokenWithRangesNeedsTlsOnThePublicListener() throws Exception {
        ApiTokenService.Issued issued = tokens.issue(app("app-master"), new ApiTokenService.IssueRequest("ranged",
                Realm.APPLICATION, null, Set.of("VIEW_TENANCIES"), 30, List.of("127.0.0.1/32")));
        HttpResponse<String> response = get(publicPort, "/__api/v1/app/token", issued.token());
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("\"code\":\"auth.tls-required\"");
        assertThat(get(listener.boundPort(), "/__api/v1/app/token", issued.token()).statusCode())
                .as("the loopback listener still takes it").isEqualTo(200);
    }

    @Test
    void thePlatformApiIsNotAdvertisedOnASiteHost() throws Exception {
        // localhost serves the site 'acme', which is not the default site: no platform API there, token or not.
        String response = raw(publicPort, "GET /__api/v1/app/token HTTP/1.1\r\nHost: localhost\r\n"
                + "Connection: close\r\n\r\n");
        assertThat(response).startsWith("HTTP/1.1 404").contains("\"code\":\"not-found\"");
    }

    // --- realm and site binding ---

    @Test
    void tokensStayInTheirRealmAndSite() throws Exception {
        ApiTokenService.Issued platformToken = platform("realm-check", Set.of("VIEW_TENANCIES"));
        ApiTokenService.Issued siteToken = tokens.issue(site("acme", "acme-admin"),
                request("site-check", Realm.TENANT, "acme", Set.of("EDIT_PAGES")));
        int api = listener.boundPort();

        assertThat(get(api, "/__api/v1/sites/acme/token", siteToken.token()).statusCode()).isEqualTo(200);
        assertThat(get(api, "/__api/v1/sites/acme/token", siteToken.token()).body())
                .contains("\"realm\":\"site\"", "\"site\":\"acme\"");
        assertWrongRealm(get(api, "/__api/v1/app/token", siteToken.token()));
        assertWrongRealm(get(api, "/__api/v1/sites/shop/token", siteToken.token()));
        assertWrongRealm(get(api, "/__api/v1/sites/acme/token", platformToken.token()));
    }

    // --- the issuer re-check ---

    @Test
    void anIssuersPasswordChangeSuspendsTheTokenUntilReactivated() throws Exception {
        save(withPassword(appUsers.findByPrincipalId("app-admin").orElseThrow(), "Old-Pass-1"));
        ApiTokenService.Issued issued = tokens.issue(app("app-admin"), request("pw-change", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES")));
        int api = listener.boundPort();
        assertThat(get(api, "/__api/v1/app/token", issued.token()).statusCode()).isEqualTo(200);

        save(withPassword(appUsers.findByPrincipalId("app-admin").orElseThrow(), "New-Pass-2"));
        assertThat(get(api, "/__api/v1/app/token", issued.token()).statusCode()).isEqualTo(401);
        ApiToken suspended = store.find(issued.record().id()).orElseThrow();
        assertThat(suspended.state()).isEqualTo(ApiTokenState.SUSPENDED);
        assertThat(suspended.stateReason()).isEqualTo("issuer.password-changed");

        tokens.reactivate(app("app-master"), Realm.APPLICATION, null, issued.record().id());
        assertThat(get(api, "/__api/v1/app/token", issued.token()).statusCode())
                .as("re-stamped against the issuer's new password").isEqualTo(200);
    }

    @Test
    void aDisabledIssuerSuspendsTheToken() throws Exception {
        save(withEnabled(appUsers.findByPrincipalId("app-admin").orElseThrow(), true));
        ApiTokenService.Issued issued = tokens.issue(app("app-admin"), request("disabled", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES")));
        save(withEnabled(appUsers.findByPrincipalId("app-admin").orElseThrow(), false));
        try {
            assertThat(get(listener.boundPort(), "/__api/v1/app/token", issued.token()).statusCode()).isEqualTo(401);
            assertThat(store.find(issued.record().id()).orElseThrow().stateReason()).isEqualTo("issuer.disabled");
        } finally {
            save(withEnabled(appUsers.findByPrincipalId("app-admin").orElseThrow(), true));
        }
    }

    @Test
    void anIssuerWhoLosesAPermissionOnTheTokenSuspendsIt() throws Exception {
        ApiTokenService.Issued issued = tokens.issue(app("app-admin"), request("demoted", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES")));
        assertThat(get(listener.boundPort(), "/__api/v1/app/token", issued.token()).statusCode()).isEqualTo(200);
        User admin = appUsers.findByPrincipalId("app-admin").orElseThrow();
        save(admin.withRoles(Set.of(Roles.SYSTEM_OPERATOR)));
        try {
            assertThat(get(listener.boundPort(), "/__api/v1/app/token", issued.token()).statusCode()).isEqualTo(401);
            assertThat(store.find(issued.record().id()).orElseThrow().stateReason())
                    .isEqualTo("issuer.lost-permission");
        } finally {
            save(appUsers.findByPrincipalId("app-admin").orElseThrow().withRoles(Set.of(Roles.SYSTEM_ADMIN)));
        }
    }

    @Test
    void aDeletedIssuerSuspendsTheToken() throws Exception {
        save(new User("app-temp", "temp", appUsers.findByPrincipalId("app-admin").orElseThrow().passwordHash(), "T",
                "", true, false, Realm.APPLICATION, Set.of(Roles.SYSTEM_ADMIN), List.of()));
        ApiTokenService.Issued issued = tokens.issue(app("app-temp"), request("orphan", Realm.APPLICATION, null,
                Set.of("VIEW_TENANCIES")));
        appUsers.delete("app-temp");
        assertThat(get(listener.boundPort(), "/__api/v1/app/token", issued.token()).statusCode()).isEqualTo(401);
        assertThat(store.find(issued.record().id()).orElseThrow().stateReason()).isEqualTo("issuer.deleted");
    }

    @Test
    void everyCallAsksWhetherTheIssuerHoldsTheKeyNow() {
        mx.quest.runway.authz.TokenPrincipal fromOperator = new mx.quest.runway.authz.TokenPrincipal("t_op", "n",
                Realm.APPLICATION, null, Set.of("VIEW_TENANCIES"), app("app-op"));
        mx.quest.runway.authz.TokenPrincipal fromMaster = new mx.quest.runway.authz.TokenPrincipal("t_ma", "n",
                Realm.APPLICATION, null, Set.of("VIEW_TENANCIES"), app("app-master"));
        assertThat(authorization.tokenMayAccess(fromOperator, mx.quest.runway.authz.Permissions.VIEW_TENANCIES, null))
                .as("the key is on the token, but its issuer does not hold it").isFalse();
        assertThat(authorization.tokenMayAccess(fromMaster, mx.quest.runway.authz.Permissions.VIEW_TENANCIES, null))
                .as("positive control: the same token from an issuer who holds it").isTrue();
        assertThat(authorization.tokenMayAccess(fromMaster, mx.quest.runway.authz.Permissions.CONFIGURE_PLATFORM,
                null)).as("a key the token does not carry").isFalse();
    }

    @Test
    void aRangedTokenIsRefusedFromAnAddressOutsideItsRanges() throws Exception {
        ApiTokenService.Issued issued = tokens.issue(app("app-master"), new ApiTokenService.IssueRequest("far-ranged",
                Realm.APPLICATION, null, Set.of("VIEW_TENANCIES"), 30, List.of("10.0.0.0/8")));
        HttpResponse<String> response = get(publicPort, "/__api/v1/app/token", issued.token());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(401);
        assertThat(response.body()).contains("\"code\":\"auth.invalid-token\"").doesNotContain("tls-required");
    }

    @Test
    void noApiCallManagesTokensAndABearerCannotUseTheConsoleScreen() throws Exception {
        for (var entry : handlerMapping.getHandlerMethods().entrySet()) {
            for (String pattern : entry.getKey().getPatternValues()) {
                if (pattern.startsWith("/__api") && pattern.contains("token")) {
                    assertThat(pattern).as("only the token's read of itself").isIn("/__api/v1/app/token",
                            "/__api/v1/sites/{siteId}/token");
                    assertThat(entry.getKey().getMethodsCondition().getMethods())
                            .containsExactly(org.springframework.web.bind.annotation.RequestMethod.GET);
                }
            }
        }
        ApiTokenService.Issued issued = platform("console-knocker", Set.of("VIEW_TENANCIES"));
        int before = tokens.list(Realm.APPLICATION, null).size();
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + publicPort
                        + "/__app/api-tokens")).header("Authorization", "Bearer " + issued.token())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("name=minted&days=1&permissions=VIEW_TENANCIES")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("a bearer is not a console session").isNotEqualTo(200);
        assertThat(response.statusCode() / 100).isNotEqualTo(2);
        assertThat(tokens.list(Realm.APPLICATION, null)).hasSize(before)
                .noneMatch(token -> token.name().equals("minted"));
    }

    @Test
    void onlyTheIssuerRotatesAToken() {
        ApiTokenService.Issued issued = platform("masters-own", Set.of("VIEW_TENANCIES"));
        assertThatThrownBy(() -> tokens.rotate(app("app-admin"), Realm.APPLICATION, null, issued.record().id()))
                .isInstanceOf(ApiTokenException.class).hasFieldOrPropertyWithValue("code", "not-issuer");
        assertThat(store.find(issued.record().id()).orElseThrow().hash()).isEqualTo(issued.record().hash());
        ApiTokenService.Issued rotated = tokens.rotate(app("app-master"), Realm.APPLICATION, null,
                issued.record().id());
        assertThat(rotated.token()).isNotEqualTo(issued.token());
        assertThat(tokens.revoke(app("app-admin"), Realm.APPLICATION, null, issued.record().id()).state())
                .as("another administrator may still revoke it").isEqualTo(ApiTokenState.REVOKED);
    }

    @Test
    void aQueuedJobsTokenIsCheckedAgainWhenTheJobStarts() {
        ApiTokenService.Issued issued = platform("queued", Set.of("VIEW_TENANCIES"));
        assertThat(verifier.recheck(issued.record().id()).tokenId()).isEqualTo(issued.record().id());
        tokens.revoke(app("app-master"), Realm.APPLICATION, null, issued.record().id());
        assertThatThrownBy(() -> verifier.recheck(issued.record().id()))
                .isInstanceOf(mx.quest.runway.api.ApiException.class)
                .hasFieldOrPropertyWithValue("code", "auth.invalid-token");
    }

    // --- revocation, expiry, site lifecycle ---

    @Test
    void aRevokedTokenStopsAtOnce() throws Exception {
        ApiTokenService.Issued issued = platform("to-revoke", Set.of("VIEW_TENANCIES"));
        tokens.revoke(app("app-master"), Realm.APPLICATION, null, issued.record().id());
        assertThat(get(listener.boundPort(), "/__api/v1/app/token", issued.token()).statusCode()).isEqualTo(401);
    }

    @Test
    void anExpiredTokenIsRefused() throws Exception {
        ApiTokenService.Issued issued = platform("to-expire", Set.of("VIEW_TENANCIES"));
        store.update(all -> all.stream().map(t -> !t.id().equals(issued.record().id()) ? t
                : new ApiToken(t.id(), t.name(), t.realm(), t.site(), t.siteIncarnation(), t.permissions(),
                t.issuer(), t.issuerCredential(), t.hash(), t.created(), "2020-01-01T00:00:00Z", t.cidrs(),
                t.state(), t.stateReason())).toList());
        assertThat(get(listener.boundPort(), "/__api/v1/app/token", issued.token()).statusCode()).isEqualTo(401);
    }

    @Test
    void aRotatedTokensOldStringStopsWorking() throws Exception {
        ApiTokenService.Issued issued = platform("to-rotate", Set.of("VIEW_TENANCIES"));
        ApiTokenService.Issued rotated = tokens.rotate(app("app-master"), Realm.APPLICATION, null,
                issued.record().id());
        assertThat(rotated.record().id()).isEqualTo(issued.record().id());
        assertThat(get(listener.boundPort(), "/__api/v1/app/token", issued.token()).statusCode()).isEqualTo(401);
        assertThat(get(listener.boundPort(), "/__api/v1/app/token", rotated.token()).statusCode()).isEqualTo(200);
    }

    @Test
    void deletingASiteRevokesItsTokensAndAReCreatedSiteNeverHonoursThem() throws Exception {
        ApiTokenService.Issued issued = tokens.issue(site("temp", "temp-admin"),
                request("lifecycle", Realm.TENANT, "temp", Set.of("EDIT_PAGES")));
        int api = listener.boundPort();
        assertThat(get(api, "/__api/v1/sites/temp/token", issued.token()).statusCode()).isEqualTo(200);

        // A re-creation alone (a new incarnation) is enough to refuse the old token...
        events.publishEvent(new SiteChangedEvent("temp", SiteChangedEvent.Kind.CREATED));
        assertThat(get(api, "/__api/v1/sites/temp/token", issued.token()).statusCode()).isEqualTo(401);
        // ...and a deletion revokes it for good.
        events.publishEvent(new SiteChangedEvent("temp", SiteChangedEvent.Kind.DELETED));
        assertThat(store.find(issued.record().id()).orElseThrow().state()).isEqualTo(ApiTokenState.REVOKED);
        events.publishEvent(new SiteChangedEvent("temp", SiteChangedEvent.Kind.CREATED));
    }

    // --- bad secrets ---

    @Test
    void badSecretsAreThrottledPerTokenAndAddressWithoutLockingTheToken() throws Exception {
        ApiTokenService.Issued issued = platform("throttle", Set.of("VIEW_TENANCIES"));
        String wrong = issued.token().substring(0, issued.token().length() - 1)
                + (issued.token().endsWith("0") ? "1" : "0");
        int api = listener.boundPort();
        for (int i = 0; i < ApiTokenVerifier.MAX_FAILURES; i++) {
            assertThat(get(api, "/__api/v1/app/token", wrong).statusCode()).isEqualTo(401);
        }
        assertThat(get(api, "/__api/v1/app/token", issued.token()).statusCode())
                .as("this address is throttled for this token, even with the right secret").isEqualTo(401);
        assertThat(store.find(issued.record().id()).orElseThrow().state())
                .as("never a lock on the token itself").isEqualTo(ApiTokenState.ACTIVE);
    }

    @Test
    void aMalformedHeaderOrTokenIsTheSameRefusal() throws Exception {
        int api = listener.boundPort();
        for (String header : List.of("Bearer nope", "Bearer rwt_short_abc", "Basic cm9vdDpwdw==")) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + api + "/__api/v1/app/token"))
                    .header("Authorization", header).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(header).isEqualTo(401);
            assertThat(response.body()).as(header).contains("\"code\":\"auth.invalid-token\"");
        }
    }

    @Test
    void noPersonMayTakeATokensIdentity() {
        assertThatThrownBy(() -> new User("api-7Hq2mXv9Rk4p", "x", "", "", "", true, false, Realm.APPLICATION,
                Set.of(), List.of())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reserved");
    }

    // --- helpers ---

    private ApiTokenService.Issued platform(String name, Set<String> keys) {
        return tokens.issue(app("app-master"), request(name, Realm.APPLICATION, null, keys));
    }

    private static ApiTokenService.IssueRequest request(String name, Realm realm, String siteId, Set<String> keys) {
        return new ApiTokenService.IssueRequest(name, realm, siteId, keys, 30, List.of());
    }

    private RunwayUserDetails app(String principalId) {
        return new RunwayUserDetails(appUsers.findByPrincipalId(principalId).orElseThrow());
    }

    private RunwayUserDetails site(String siteId, String principalId) {
        return new RunwayUserDetails(siteUsers.findByPrincipalId(siteId, principalId).orElseThrow());
    }

    private void save(User user) {
        appUsers.save(user);
    }

    private static User withPassword(User u, String password) {
        return new User(u.principalId(), u.username(), PasswordEncoders.argon2id(PasswordStrength.STANDARD)
                .encode(password), u.displayName(), u.recoveryEmail(), u.enabled(), u.master(), u.realm(), u.roles(),
                u.sites());
    }

    private static User withEnabled(User u, boolean enabled) {
        return new User(u.principalId(), u.username(), u.passwordHash(), u.displayName(), u.recoveryEmail(), enabled,
                u.master(), u.realm(), u.roles(), u.sites());
    }

    private static void assertWrongRealm(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("\"code\":\"auth.wrong-realm\"");
    }

    private HttpResponse<String> get(int port, String path, String token) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String raw(int port, String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
