package mx.quest.runway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteContextFilter;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.FakeProvider;
import mx.quest.runway.sso.ProvenIdentity;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoSecrets;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.sso.SsoTestPeople;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.SignInSettings;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import mx.quest.runway.twofactor.TwoFactorStore;
import mx.quest.runway.twofactor.TwoFactorTestCodes;

/** Signing in through a provider, by both real security chains and a provider on this machine that can lie. */
@SpringBootTest
class SsoSignInTest {

    private static final String PASSWORD = "Sup3r-Secret-9";
    private static final FakeProvider PROVIDER = new FakeProvider();
    private static Path external;
    private static StorageLayout layout;
    private static String hash;

    enum Console {
        PLATFORM(SsoSettings.PLATFORM, "/app/login", "/__app", "/__app/account", AccountRef.platform("operator-1"),
                Realm.APPLICATION, Roles.SYSTEM_OPERATOR),
        SITE("acme", "/login", "/__admin", "/__admin/account", AccountRef.siteUser("acme", "acme-admin"), Realm.TENANT,
                Roles.OPERATOR);

        final String id;
        final String login;
        final String home;
        final String accountPage;
        final AccountRef account;
        final Realm realm;
        final String role;

        Console(String id, String login, String home, String accountPage, AccountRef account, Realm realm, String role) {
            this.id = id;
            this.login = login;
            this.home = home;
            this.accountPage = accountPage;
            this.account = account;
            this.realm = realm;
            this.role = role;
        }
    }

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-sso");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        layout = StorageLayout.from(props);
        for (String[] site : new String[][] {{"acme", "localhost"}, {"beta", "beta.test"}}) {
            new SiteStore(layout, new YamlStore()).save(new Site(site[0], site[0], List.of(site[1]), Locale.ENGLISH,
                    List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        }
        hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PASSWORD);
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.security.secret-key", () -> "a long platform key for the tests");
        UserStore users = new UserStore(new YamlStore());
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(external.resolve("app-users.yml"), new User("operator-1", "admin", hash, "Op", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_ADMIN), List.of()));
        users.save(external.resolve("site-users.yml"), new User("boss-id", "boss", hash, "Boss", "", true, true,
                Realm.TENANT, Set.of(Roles.SUPERADMIN), List.of("acme")));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-admin", "admin", hash, "Admin", "", true,
                false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        users.save(layout.siteDir("beta").resolve("users.yml"), new User("beta-admin", "admin", hash, "Admin", "", true,
                false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
    }

    @AfterAll
    static void stop() {
        PROVIDER.close();
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SiteResolver siteResolver;
    @Autowired
    private SsoSettingsStore settings;
    @Autowired
    private SsoSecrets secrets;
    @Autowired
    private SsoLinkStore links;
    @Autowired
    private TwoFactorService twoFactor;
    @Autowired
    private TwoFactorStore codes;
    @Autowired
    private SignInSettingsStore signIn;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private SiteUserStore siteUsers;

    private MockMvc mvc;
    private MockHttpSession session;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(new SiteContextFilter(siteResolver))
                .apply(springSecurity()).build();
        session = new MockHttpSession();
        PROVIDER.claims = claims -> claims;
        PROVIDER.token = token -> token;
        PROVIDER.tokenStatus = 200;
        PROVIDER.challenge = null;
        PROVIDER.returnAddress = null;
        for (Path folder : List.of(external, layout.siteDir("acme"))) {
            Files.deleteIfExists(folder.resolve(SsoLinkStore.FILE));
            Files.deleteIfExists(folder.resolve(TwoFactorStore.FILE));
        }
        signIn.changePlatform(s -> SignInSettings.NONE);
        signIn.changeSite("acme", s -> SignInSettings.NONE);
        appUsers.list().stream().filter(u -> !Set.of("app-master", "operator-1").contains(u.principalId()))
                .forEach(u -> appUsers.delete(u.principalId()));
        siteUsers.list("acme").stream().filter(u -> !u.principalId().equals("acme-admin"))
                .forEach(u -> siteUsers.delete("acme", u.principalId()));
        appUsers.update("operator-1", u -> u.withEnabled(true));
        siteUsers.update("acme", "acme-admin", u -> u.withEnabled(true));
        use(true, false, null, false);
    }

    private void use(boolean signInHere, boolean required, String group, boolean checksSecondFactor) {
        List<SsoSettings.Use> uses = new ArrayList<>();
        for (Console console : Console.values()) {
            uses.add(new SsoSettings.Use(console.id, signInHere, required,
                    group == null ? null : new SsoSettings.Creation("groups", group, console.role), false));
        }
        settings.change(s -> new SsoSettings(List.of(new SsoSettings.Provider("idp", "Example ID", PROVIDER.issuer(),
                FakeProvider.CLIENT, secrets.sealClientSecret("idp", FakeProvider.SECRET), true, checksSecondFactor, uses))));
    }

    private SsoLinkStore.Link linkTo(AccountRef account, Realm realm) {
        return links.add(account, realm, person(), false, System.currentTimeMillis()).orElseThrow();
    }

    /** The person the provider vouches for, as the token check would give them. */
    private static ProvenIdentity person() {
        return SsoTestPeople.person(PROVIDER.issuer(), "person-1");
    }

    // ---- the browser ---------------------------------------------------------------------------------------------

    private MvcResult open(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.session(session)).andReturn();
    }

    private static String target(MvcResult result) {
        return result.getResponse().getRedirectedUrl();
    }

    private static Map<String, String> query(String address) {
        Map<String, String> fields = new HashMap<>();
        for (String field : URI.create(address).getRawQuery().split("&")) {
            String[] pair = field.split("=", 2);
            fields.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return fields;
    }

    /** Goes to the provider, and returns the state it was given. */
    private String depart(Console console) throws Exception {
        String page = target(open(get(console.login).param("sso", "idp")));
        assertThat(page).startsWith(PROVIDER.issuer() + "/authorize?");
        Map<String, String> asked = query(page);
        assertThat(asked.get("redirect_uri")).isEqualTo("http://localhost" + console.login + "/sso/idp");
        expect(asked);
        return asked.get("state");
    }

    /** What a real provider keeps with the code. */
    private static void expect(Map<String, String> asked) {
        PROVIDER.nonce = asked.get("nonce");
        PROVIDER.challenge = asked.get("code_challenge");
        PROVIDER.returnAddress = asked.get("redirect_uri");
    }

    private String comeBack(Console console, String state) throws Exception {
        return target(open(get(console.login + "/sso/idp").param("state", state).param("code", "a-code")));
    }

    /** Signs in for the first time and says yes to a new account. */
    private String makeAccount(Console console) throws Exception {
        assertThat(signIn(console)).isEqualTo(console.login);
        assertThat(inside(console)).as("nothing is made without a yes").isFalse();
        String page = open(get(console.login)).getResponse().getContentAsString();
        assertThat(page).contains("ana");
        assertThat(target(open(post(console.login).with(csrf()).param("sso-create", "another tab's"))))
                .isEqualTo(console.login + "?sso-problem=expired");
        return target(open(post(console.login).with(csrf()).param("sso-create", question(page))));
    }

    private String signIn(Console console) throws Exception {
        return comeBack(console, depart(console));
    }

    private static String question(String page) {
        return org.jsoup.Jsoup.parse(page).getElementById("lg-sso-new-yes").attr("value");
    }

    private boolean inside(Console console) throws Exception {
        return open(get(console.accountPage)).getResponse().getStatus() == 200;
    }

    private String password(Console console, String name) throws Exception {
        return target(open(post(console.login).with(csrf()).param("username", name).param("password", PASSWORD)));
    }

    // ---- tests ---------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @EnumSource(Console.class)
    void aLinkedAccountGetsInAndOnlyThatOne(Console console) throws Exception {
        linkTo(console.account, console.realm);
        String before = session.getId();
        assertThat(open(get(console.login)).getResponse().getContentAsString()).contains("Example ID", "sso=idp");
        assertThat(signIn(console)).isEqualTo(console.home);
        assertThat(session.getId()).isNotEqualTo(before);
        assertThat(inside(console)).isTrue();
        assertThat(inside(console == Console.SITE ? Console.PLATFORM : Console.SITE)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void anAccountWithTheSameNameOrAddressIsNobodysWithoutALink(Console console) throws Exception {
        PROVIDER.claims = claims -> {
            claims.putAll(Map.of("preferred_username", "admin", "email", "admin@example.test", "email_verified", true));
            return claims;
        };
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=unknown");
        use(true, false, "staff", false);
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=name-taken");
        assertThat(inside(console)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void anAnswerCountsOnceInTheBrowserThatAsked(Console console) throws Exception {
        linkTo(console.account, console.realm);
        String expired = console.login + "?sso-problem=expired";
        int calls = PROVIDER.tokenRequests.get();
        assertThat(comeBack(console, "made-up")).isEqualTo(expired);
        String state = depart(console);
        MockHttpSession mine = session;
        session = new MockHttpSession(); // the attacker's link, opened by somebody else
        assertThat(comeBack(console, state)).isEqualTo(expired);
        session = mine;
        assertThat(comeBack(console, state + "x")).isEqualTo(expired);
        assertThat(PROVIDER.tokenRequests).hasValue(calls);
        assertThat(comeBack(console, state)).isEqualTo(console.home);
        assertThat(comeBack(console, state)).isEqualTo(expired);
    }

    @Test
    void anAttemptBelongsToTheConsoleItWasStartedOn() throws Exception {
        linkTo(Console.SITE.account, Realm.TENANT);
        linkTo(Console.PLATFORM.account, Realm.APPLICATION);
        String state = depart(Console.SITE);
        assertThat(comeBack(Console.PLATFORM, state)).isEqualTo("/app/login?sso-problem=expired");
        assertThat(inside(Console.PLATFORM)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aForgedOrRefusedAnswerSignsNobodyIn(Console console) throws Exception {
        linkTo(console.account, console.realm);
        PROVIDER.token = token -> FakeProvider.signed("RS256", "rsa-1", PROVIDER.standard(), FakeProvider.pair("RSA").getPrivate());
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=misconfigured");
        PROVIDER.token = token -> token;
        PROVIDER.tokenStatus = 400;
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=misconfigured");
        PROVIDER.tokenStatus = 503;
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=unavailable");
        String state = depart(console);
        assertThat(target(open(get(console.login + "/sso/idp").param("state", state).param("error", "access_denied"))))
                .isEqualTo(console.login + "?sso-problem=denied");
        assertThat(inside(console)).isFalse();
        assertThat(open(get(console.login).param("sso-problem", "denied")).getResponse().getContentAsString())
                .contains("not completed at the provider");
        assertThat(open(get(console.login).param("sso-problem", "<b>x")).getResponse().getContentAsString())
                .doesNotContain("lg-sso-problem");
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aSuspendedAccountStaysOutside(Console console) throws Exception {
        linkTo(console.account, console.realm);
        if (console == Console.PLATFORM) {
            appUsers.update("operator-1", u -> u.withEnabled(false));
        } else {
            siteUsers.update("acme", "acme-admin", u -> u.withEnabled(false));
        }
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=suspended");
        assertThat(inside(console)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void theRuleMakesOneAccountWithItsRoleAndIsAskedEveryTime(Console console) throws Exception {
        use(true, false, "directors", false);
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=not-admitted");
        use(true, false, "staff", false);
        assertThat(makeAccount(console)).isEqualTo(console.home);
        assertThat(inside(console)).isTrue();
        List<User> made = (console == Console.PLATFORM ? appUsers.list() : siteUsers.list("acme")).stream()
                .filter(u -> u.username().equals("ana")).toList();
        assertThat(made).singleElement().satisfies(user -> {
            assertThat(user.roles()).containsExactly(console.role);
            assertThat(user.passwordHash()).isEmpty();
            assertThat(user.recoveryEmail()).isEmpty();
            assertThat(user.master()).isFalse();
            assertThat(user.displayName()).isEqualTo("Ana Example");
        });
        session = new MockHttpSession();
        assertThat(signIn(console)).isEqualTo(console.home);
        assertThat(console == Console.PLATFORM ? appUsers.list() : siteUsers.list("acme")).filteredOn(u ->
                u.username().equals("ana")).hasSize(1);
        session = new MockHttpSession();
        assertThat(target(open(post(console.login).with(csrf()).param("username", "ana").param("password", ""))))
                .isEqualTo(console.login + "?error");
        PROVIDER.claims = claims -> { // taken out of the group
            claims.put("groups", List.of("editors"));
            return claims;
        };
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=not-admitted");
        assertThat(inside(console)).isFalse();
    }

    @Test
    void aRuleNeverMakesASuperadmin() throws Exception {
        settings.change(s -> new SsoSettings(s.providers().stream().map(p -> new SsoSettings.Provider(p.id(), p.name(),
                p.issuer(), p.clientId(), p.clientSecret(), true, false, List.of(
                        new SsoSettings.Use(SsoSettings.PLATFORM, true, false, new SsoSettings.Creation("groups", "staff",
                                Roles.SYSTEM_SUPERADMIN), false),
                        new SsoSettings.Use("acme", true, false, new SsoSettings.Creation("groups", "staff",
                                Roles.SUPERADMIN), false)))).toList()));
        for (Console console : Console.values()) {
            assertThat(makeAccount(console)).isEqualTo(console.login + "?sso-problem=misconfigured");
            assertThat(inside(console)).isFalse();
        }
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void whereItIsRequiredOnlyThePinnedSuperadminHasAPassword(Console console) throws Exception {
        assertThat(password(console, "admin")).isEqualTo(console.home);
        use(true, true, null, false);
        session = new MockHttpSession();
        assertThat(password(console, "admin")).isEqualTo(console.login + "?error"); // as for a wrong one
        assertThat(inside(console)).isFalse();
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=unknown-required");
        linkTo(console.account, console.realm);
        assertThat(signIn(console)).isEqualTo(console.home);
        session = new MockHttpSession();
        if (console == Console.PLATFORM) {
            assertThat(password(console, "root")).isEqualTo(console.home);
        } else {
            assertThat(password(console, "boss")).isEqualTo(console.login + "?error");
        }
        use(false, true, null, false); // the provider is not offered there: passwords are back
        session = new MockHttpSession();
        assertThat(password(console, "admin")).isEqualTo(console.home);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void runwaysOwnSecondFactorIsStillAsked(Console console) throws Exception {
        linkTo(console.account, console.realm);
        use(true, false, null, true); // whatever the provider asks for itself
        String secret = TwoFactorTestCodes.newSecret();
        twoFactor.enable(console.account, secret, TwoFactorTestCodes.current(secret)).orElseThrow();
        TwoFactorTestCodes.forgetUsedCodes(codes, console.account);
        assertThat(signIn(console)).isEqualTo(console.login);
        assertThat(inside(console)).isFalse();
        assertThat(target(open(post(console.login).with(csrf()).param("code", TwoFactorTestCodes.current(secret)))))
                .isEqualTo(console.home);
        assertThat(inside(console)).isTrue();
        links.forget(console.account, console.realm); // the session knows it came through the provider
        assertThat(inside(console)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aRequiredSecondFactorCanBeTheProviders(Console console) throws Exception {
        linkTo(console.account, console.realm);
        signIn.changePlatform(s -> new SignInSettings(true, 0, true));
        assertThat(signIn(console)).isEqualTo(console.login);
        assertThat(inside(console)).isFalse();
        session = new MockHttpSession();
        use(true, false, null, true);
        assertThat(signIn(console)).isEqualTo(console.home);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void theSessionEndsWithTheLinkOrTheProvider(Console console) throws Exception {
        SsoLinkStore.Link link = linkTo(console.account, console.realm);
        signIn(console);
        assertThat(inside(console)).isTrue();
        assertThat(links.remove(console.account, console.realm, link.id())).isTrue();
        assertThat(inside(console)).isFalse();
        linkTo(console.account, console.realm);
        signIn(console);
        assertThat(inside(console)).isTrue();
        use(false, false, null, false);
        assertThat(inside(console)).isFalse();
    }

    /** Whoever may edit the provider could otherwise become anyone who is linked. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aProviderPointedElsewhereMatchesNoOldLink(Console console) throws Exception {
        links.add(console.account, console.realm, SsoTestPeople.person("https://login.example.test", "person-1"), false, 1).orElseThrow();
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=unknown");
    }

    /** A site's files come back with a backup that a site administrator may have written. */
    @Test
    void aSitesFileCannotLeadToASuperadminOrAnotherSite() throws Exception {
        links.add(AccountRef.siteUser("acme", "boss-id"), Realm.TENANT, person(), false, 1);
        links.add(AccountRef.siteUser("acme", "operator-1"), Realm.APPLICATION, person(), false, 1);
        assertThat(signIn(Console.SITE)).isEqualTo("/login?sso-problem=unknown");
        assertThat(signIn(Console.PLATFORM)).isEqualTo("/app/login?sso-problem=unknown");
        linkTo(AccountRef.platform("boss-id"), Realm.TENANT);
        assertThat(signIn(Console.SITE)).isEqualTo("/__admin");
        assertThat(inside(Console.PLATFORM)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void linkingNeedsThePasswordJustGivenAndTheSamePerson(Console console) throws Exception {
        password(console, "admin");
        String refused = console.accountPage + "?sso-problem=expired#sso";
        assertThat(target(open(get(console.login).param("sso", "idp").param("link", "1")))).isEqualTo(refused);
        RunwayUserDetails me = new RunwayUserDetails(console == Console.PLATFORM
                ? appUsers.findByPrincipalId("operator-1").orElseThrow()
                : siteUsers.findByPrincipalId("acme", "acme-admin").orElseThrow());
        org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setSession(session);
        SsoSignIn.allowLinking(request, me, console.id, "idp");
        Map<String, String> asked = query(target(open(get(console.login).param("sso", "idp").param("link", "1"))));
        expect(asked);
        assertThat(comeBack(console, asked.get("state"))).isEqualTo(console.accountPage + "?sso-linked#sso");
        assertThat(links.of(console.account, console.realm)).singleElement().satisfies(link ->
                assertThat(link.created()).isFalse());
        session = new MockHttpSession();
        assertThat(signIn(console)).isEqualTo(console.home);
    }

    /** The whole way over the Account screen: the password, the link it then offers, the provider, and back. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void anAccountIsLinkedOnItsOwnScreenAndUnlinkedThere(Console console) throws Exception {
        password(console, "admin");
        String offer = "sso=idp&amp;link=1";
        assertThat(open(post(console.accountPage + "/sso/link").with(csrf()).param("provider", "idp")
                .param("currentPassword", "wrong")).getResponse().getRedirectedUrl()).isEqualTo(console.accountPage + "#sso");
        assertThat(open(get(console.accountPage)).getResponse().getContentAsString()).contains("Example ID").doesNotContain(offer);
        assertThat(target(open(post(console.accountPage + "/sso/link").with(csrf()).param("provider", "idp")
                .param("currentPassword", PASSWORD)))).isEqualTo(console.accountPage + "#sso");
        assertThat(open(get(console.accountPage)).getResponse().getContentAsString()).contains(offer);
        Map<String, String> asked = query(target(open(get(console.login).param("sso", "idp").param("link", "1"))));
        expect(asked);
        assertThat(comeBack(console, asked.get("state"))).isEqualTo(console.accountPage + "?sso-linked#sso");
        String id = links.of(console.account, console.realm).getFirst().id();
        assertThat(open(get(console.accountPage)).getResponse().getContentAsString()).contains(id);
        open(post(console.accountPage + "/sso/unlink").with(csrf()).param("link", id));
        assertThat(links.of(console.account, console.realm)).isEmpty();
        assertThat(inside(console)).as("the password session stays").isTrue();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void anAccountWithoutAPasswordCanProtectItselfAndKeepsItsOnlyWayIn(Console console) throws Exception {
        use(true, false, "staff", false);
        makeAccount(console);
        String page = open(get(console.accountPage)).getResponse().getContentAsString();
        assertThat(page).contains("ac-2f-start").doesNotContain("name=\"newPassword\"", "name=\"currentPassword\"");
        SsoLinkStore.Link link = links.list(console.account.siteId()).getFirst();
        open(post(console.accountPage + "/sso/unlink").with(csrf()).param("link", link.id()));
        assertThat(links.list(console.account.siteId())).hasSize(1);
        open(post(console.accountPage).with(csrf()).param("currentPassword", "").param("newPassword", "x-Long-One-9")
                .param("confirmPassword", "x-Long-One-9"));
        assertThat((console == Console.PLATFORM ? appUsers.findByPrincipalId(link.principalId())
                : siteUsers.findByPrincipalId("acme", link.principalId())).orElseThrow().passwordHash()).isEmpty();
        open(post(console.accountPage + "/two-factor/start").with(csrf()));
        String secret = org.jsoup.Jsoup.parse(open(get(console.accountPage)).getResponse().getContentAsString())
                .getElementById("ac-2f-secret").text().replace(" ", "");
        open(post(console.accountPage + "/two-factor/on").with(csrf()).param("code", TwoFactorTestCodes.current(secret)));
        assertThat(twoFactor.status(new AccountRef(console.account.siteId(), link.principalId()))).isPresent();
        assertThat(inside(console)).as("the session that turned it on stays, still through the provider").isTrue();
        links.forget(new AccountRef(console.account.siteId(), link.principalId()), console.realm);
        assertThat(inside(console)).isFalse();
    }

    // ---- what the audit found ------------------------------------------------------------------------------------

    private void alsoUse(FakeProvider other) {
        settings.change(s -> {
            List<SsoSettings.Provider> all = new ArrayList<>(s.providers());
            all.add(new SsoSettings.Provider("other", "Other ID", other.issuer(), FakeProvider.CLIENT,
                    secrets.sealClientSecret("other", FakeProvider.SECRET), true, false, java.util.Arrays.stream(Console.values())
                    .map(c -> new SsoSettings.Use(c.id, true, false, null, false)).toList()));
            return new SsoSettings(all);
        });
    }

    /** A provider sends the browser on to another one, whose answer must not then be brought to the first. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void anAnswerAtAnotherProvidersAddressGoesToNeither(Console console) throws Exception {
        linkTo(console.account, console.realm);
        try (FakeProvider hostile = new FakeProvider()) {
            alsoUse(hostile);
            Map<String, String> asked = query(target(open(get(console.login).param("sso", "other"))));
            int calls = PROVIDER.tokenRequests.get();
            assertThat(comeBack(console, asked.get("state"))).isEqualTo(console.login + "?sso-problem=misconfigured");
            assertThat(hostile.tokenRequests).hasValue(0);
            assertThat(PROVIDER.tokenRequests).hasValue(calls);
        }
        assertThat(inside(console)).isFalse();
    }

    /** Whoever left the group must not come back with something they linked before. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aRuleBindsTheAccountWhateverElseIsLinkedToIt(Console console) throws Exception {
        use(true, false, "staff", false);
        makeAccount(console);
        AccountRef mine = new AccountRef(console.account.siteId(), links.list(console.account.siteId()).getFirst().principalId());
        assertThat(links.add(mine, console.realm, SsoTestPeople.person(PROVIDER.issuer(), "private"), false, 1))
                .as("a second person at the same provider").isEmpty();
        try (FakeProvider second = new FakeProvider()) {
            alsoUse(second);
            assertThat(links.add(mine, console.realm, SsoTestPeople.person(second.issuer(), "person-1"), false, 1).orElseThrow()
                    .created()).isTrue();
            session = new MockHttpSession();
            Map<String, String> asked = query(target(open(get(console.login).param("sso", "other"))));
            second.nonce = asked.get("nonce");
            assertThat(target(open(get(console.login + "/sso/other").param("state", asked.get("state")).param("code", "c"))))
                    .isEqualTo(console.login + "?sso-problem=not-admitted");
        }
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aPasswordSessionEndsWherePasswordsAreRefused(Console console) throws Exception {
        password(console, "admin");
        assertThat(inside(console)).isTrue();
        use(true, true, null, false);
        assertThat(inside(console)).isFalse();
        if (console == Console.PLATFORM) {
            use(true, false, null, false);
            session = new MockHttpSession();
            password(console, "root");
            use(true, true, null, false);
            assertThat(inside(console)).as("the pinned superadmin stays").isTrue();
        }
    }

    /** The person never sets one up, because the provider's counts; whoever has their password must not be let through to it. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aStolenPasswordSetsUpNoSecondFactorOfALinkedAccount(Console console) throws Exception {
        signIn.changePlatform(s -> new SignInSettings(true, 0, true));
        use(true, false, null, true);
        assertThat(password(console, "admin")).as("not linked: set up as usual").isEqualTo(console.login);
        session = new MockHttpSession();
        linkTo(console.account, console.realm);
        assertThat(password(console, "admin")).isEqualTo(console.login + "?error");
        assertThat(open(get(console.login)).getResponse().getContentAsString()).doesNotContain("<svg");
        assertThat(signIn(console)).isEqualTo(console.home);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aFileThatCannotBeReadEndsNobodysSession(Console console) throws Exception {
        linkTo(console.account, console.realm);
        signIn(console);
        Path file = external.resolve(SsoSettingsStore.FILE);
        String good = Files.readString(file);
        Files.writeString(file, "providers: [");
        assertThat(inside(console)).isTrue();
        assertThat(target(open(get(console.login).param("sso", "idp")))).endsWith("sso-problem=expired");
        Files.writeString(file, good);
        assertThat(inside(console)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void theOnlyWayInIsNotUnlinked(Console console) throws Exception {
        String id = linkTo(console.account, console.realm).id();
        use(true, true, null, false);
        signIn(console);
        open(post(console.accountPage + "/sso/unlink").with(csrf()).param("link", id));
        assertThat(links.of(console.account, console.realm)).as("its password is refused here").hasSize(1);
        use(true, false, null, false);
        open(post(console.accountPage + "/sso/unlink").with(csrf()).param("link", id));
        assertThat(links.of(console.account, console.realm)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aRememberedBrowserComesBackFromTheProviderWithItsCookie(Console console) throws Exception {
        linkTo(console.account, console.realm);
        String secret = TwoFactorTestCodes.newSecret();
        twoFactor.enable(console.account, secret, TwoFactorTestCodes.current(secret)).orElseThrow();
        TwoFactorTestCodes.forgetUsedCodes(codes, console.account);
        signIn(console);
        MvcResult in = open(post(console.login).with(csrf()).param("code", TwoFactorTestCodes.current(secret))
                .param("remember-browser", "1"));
        jakarta.servlet.http.Cookie cookie = java.util.Arrays.stream(in.getResponse().getCookies())
                .filter(c -> c.getName().startsWith("runway_2f_")).findFirst().orElseThrow();
        assertThat(cookie.getAttribute("SameSite")).as("Strict stays behind when another site sends the browser").isEqualTo("Lax");
        session = new MockHttpSession();
        String state = depart(console);
        assertThat(target(open(get(console.login + "/sso/idp").param("state", state).param("code", "c").cookie(cookie))))
                .isEqualTo(console.home);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aLinkIsAllowedOnceAndTheQuestionIsAskedOfTheSameRule(Console console) throws Exception {
        password(console, "admin");
        open(post(console.accountPage + "/sso/link").with(csrf()).param("provider", "idp").param("currentPassword", PASSWORD));
        assertThat(target(open(get(console.login).param("sso", "idp").param("link", "1")))).startsWith(PROVIDER.issuer());
        assertThat(target(open(get(console.login).param("sso", "idp").param("link", "1")))).contains("sso-problem=expired");
        use(true, false, "staff", false);
        session = new MockHttpSession();
        assertThat(signIn(console)).isEqualTo(console.login);
        String question = question(open(get(console.login)).getResponse().getContentAsString());
        use(true, false, "editors", false);
        assertThat(target(open(post(console.login).with(csrf()).param("sso-create", question))))
                .isEqualTo(console.login + "?sso-problem=expired");
        assertThat(links.list(console.account.siteId())).isEmpty();
    }

    @Test
    void anUncheckedAddressAdmitsNobody() throws Exception {
        settings.change(s -> new SsoSettings(s.providers().stream().map(p -> new SsoSettings.Provider(p.id(), p.name(),
                p.issuer(), p.clientId(), p.clientSecret(), true, false, List.of(new SsoSettings.Use("acme", true, false,
                new SsoSettings.Creation("email", "ana@example.test", Roles.OPERATOR), false)))).toList()));
        assertThat(signIn(Console.SITE)).isEqualTo("/login?sso-problem=not-admitted");
        PROVIDER.claims = claims -> {
            claims.put("email_verified", true);
            return claims;
        };
        assertThat(signIn(Console.SITE)).isEqualTo("/login");
    }

    /** Otherwise whoever has an account somewhere clears the count between guesses at somebody else's password. */
    @Test
    void comingInThroughAProviderClearsNoGuessesFromThatAddress() {
        java.util.concurrent.atomic.AtomicInteger cleared = new java.util.concurrent.atomic.AtomicInteger();
        LoginAttemptEventListener listener = new LoginAttemptEventListener(new LoginAttemptGate() {
            @Override
            public boolean isLocked(String clientIp) {
                return false;
            }

            @Override
            public void recordFailure(String clientIp) {
            }

            @Override
            public void recordSuccess(String clientIp) {
                cleared.incrementAndGet();
            }
        });
        User user = appUsers.findByPrincipalId("operator-1").orElseThrow();
        for (SsoSession through : new SsoSession[] {new SsoSession("idp", "link", Long.MAX_VALUE), null}) {
            RunwayUserDetails person = new RunwayUserDetails(user, "", through);
            var token = UsernamePasswordAuthenticationToken.authenticated(person, null, person.getAuthorities());
            token.setDetails(new org.springframework.security.web.authentication.WebAuthenticationDetails("192.0.2.1", "s"));
            listener.onSuccess(new org.springframework.security.authentication.event.AuthenticationSuccessEvent(token));
            assertThat(cleared).hasValue(through == null ? 1 : 0);
        }
    }

    /** With a password from an administrator the person may unlink; what they link again still answers to the rule. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aRuleOutlivesUnlinkingByThePerson(Console console) throws Exception {
        use(true, false, "staff", false);
        makeAccount(console);
        SsoLinkStore.Link link = links.list(console.account.siteId()).getFirst();
        AccountRef mine = new AccountRef(console.account.siteId(), link.principalId());
        assertThat(links.remove(mine, console.realm, link.id())).isTrue();
        assertThat(links.add(mine, console.realm, person(), false, 1).orElseThrow().created()).isTrue();
        links.forget(mine, console.realm); // an administrator's
        assertThat(links.add(mine, console.realm, person(), false, 1).orElseThrow().created()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void madeUpCodesFromOneAddressStopReachingTheProvider(Console console) throws Exception {
        linkTo(console.account, console.realm);
        PROVIDER.tokenStatus = 400;
        for (int i = 0; i < SsoSignIn.MAX_WRONG_ANSWERS + 3; i++) {
            signIn(console);
        }
        int calls = PROVIDER.tokenRequests.get();
        PROVIDER.tokenStatus = 200;
        assertThat(signIn(console)).isEqualTo(console.login + "?sso-problem=unavailable");
        assertThat(PROVIDER.tokenRequests).hasValue(calls);
        use(true, false, null, false); // the secret typed anew
        assertThat(signIn(console)).isEqualTo(console.home);
    }

    /** With a damaged file a right password must not be told from a wrong one by an error page. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aDamagedLinksFileIsNoErrorPage(Console console) throws Exception {
        signIn.changePlatform(s -> new SignInSettings(true, 0, true));
        use(true, false, null, true);
        Path file = (console == Console.PLATFORM ? external : layout.siteDir("acme")).resolve(SsoLinkStore.FILE);
        Files.writeString(file, "links: [");
        assertThat(password(console, "admin")).isEqualTo(console.login + "?unavailable");
        Files.delete(file);
    }

    // ---- time, the cluster, and other sites ----------------------------------------------------------------------

    private static final long MINUTE = 60_000;

    private RunwayUserDetails signedIn() {
        return context().getAuthentication().getPrincipal() instanceof RunwayUserDetails person ? person : null;
    }

    private SecurityContext context() {
        return names().map(session::getAttribute).filter(SecurityContext.class::isInstance).map(SecurityContext.class::cast)
                .findFirst().orElseThrow();
    }

    private Stream<String> names() {
        return java.util.Collections.list(session.getAttributeNames()).stream();
    }

    private String attribute(String prefix) {
        return names().filter(name -> name.startsWith(prefix)).findFirst().orElseThrow();
    }

    /** Makes the signed-in person's session end then, so that no test waits for twelve hours. */
    private void endsAt(long until) {
        RunwayUserDetails now = signedIn();
        RunwayUserDetails aged = new RunwayUserDetails(now.user(), now.secondFactorId(),
                new SsoSession(now.sso().providerId(), now.sso().linkId(), until));
        context().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(aged, null, aged.getAuthorities()));
    }

    /** As if they had come from the provider so many minutes ago. */
    private void cameFromTheProvider(int minutesAgo) {
        endsAt(System.currentTimeMillis() + Duration.ofHours(12).toMillis() - minutesAgo * MINUTE);
    }

    private AccountRef enrolled(AccountRef account, String secret) {
        twoFactor.enable(account, secret, TwoFactorTestCodes.current(secret)).orElseThrow();
        TwoFactorTestCodes.forgetUsedCodes(codes, account);
        return account;
    }

    private void change(Console console, String principalId, UnaryOperator<User> how) {
        if (console == Console.PLATFORM) {
            appUsers.update(principalId, how);
        } else {
            siteUsers.update("acme", principalId, how);
        }
    }

    private void edit(UnaryOperator<SsoSettings.Provider> how) {
        settings.change(s -> new SsoSettings(s.providers().stream().map(how).toList()));
    }

    private static SsoSettings.Provider with(SsoSettings.Provider p, String issuer, String client, boolean enabled) {
        return new SsoSettings.Provider(p.id(), p.name(), issuer, client, p.clientSecret(), enabled, p.checksSecondFactor(),
                p.uses());
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aSessionThroughTheProviderLastsTwelveHoursAtMost(Console console) throws Exception {
        linkTo(console.account, console.realm);
        long before = System.currentTimeMillis();
        signIn(console);
        long twelveHours = Duration.ofHours(12).toMillis();
        assertThat(signedIn().sso().until()).isBetween(before + twelveHours, System.currentTimeMillis() + twelveHours);
        endsAt(System.currentTimeMillis() + MINUTE);
        SsoSession last = signedIn().sso();
        String name = "Name " + System.nanoTime();
        change(console, console.account.principalId(), u -> u.withProfile(name, u.recoveryEmail()));
        assertThat(inside(console)).as("in its last minute").isTrue();
        assertThat(signedIn().user().displayName()).as("the session follows the record").isEqualTo(name);
        assertThat(signedIn().sso()).as("and gains no time by it").isEqualTo(last);
        endsAt(System.currentTimeMillis() - 1);
        assertThat(inside(console)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void theSessionsEndWhenTheProviderIsPointedElsewhere(Console console) throws Exception {
        linkTo(console.account, console.realm);
        signIn(console);
        assertThat(inside(console)).isTrue();
        edit(p -> with(p, "https://login.example.test", p.clientId(), true));
        assertThat(links.of(console.account, console.realm)).hasSize(1);
        assertThat(inside(console)).isFalse();
    }

    /** Without this limit a session left open would be enough to link the borrower's own account at the provider. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void withoutAPasswordTheProviderStandsInForItForAQuarterOfAnHour(Console console) throws Exception {
        use(true, false, "staff", false);
        makeAccount(console);
        AccountRef mine = new AccountRef(console.account.siteId(), signedIn().principalId());
        String twoFactorCard = console.accountPage + "/two-factor/";
        open(post(twoFactorCard + "start").with(csrf()));
        String secret = secretShown(console);

        cameFromTheProvider(16);
        refusedForWantOfAPassword(post(twoFactorCard + "on").param("code", TwoFactorTestCodes.current(secret)));
        assertThat(twoFactor.status(mine)).isEmpty();
        refusedForWantOfAPassword(post(console.accountPage + "/sso/link").param("provider", "idp"));
        assertThat(target(open(get(console.login).param("sso", "idp").param("link", "1")))).contains("sso-problem=expired");

        cameFromTheProvider(14);
        SsoSession through = signedIn().sso();
        open(post(console.accountPage + "/sso/link").with(csrf()).param("provider", "idp"));
        assertThat(target(open(get(console.login).param("sso", "idp").param("link", "1")))).startsWith(PROVIDER.issuer());
        open(post(twoFactorCard + "on").with(csrf()).param("code", TwoFactorTestCodes.current(secret)));
        String enrolment = twoFactor.status(mine).orElseThrow().enrolmentId();
        assertThat(inside(console)).isTrue();
        assertThat(signedIn().sso()).as("the session that turned it on gains no time").isEqualTo(through);

        TwoFactorTestCodes.forgetUsedCodes(codes, mine);
        cameFromTheProvider(16);
        for (String change : List.of("off", "move", "recovery-codes")) {
            refusedForWantOfAPassword(post(twoFactorCard + change).param("code", TwoFactorTestCodes.current(secret)));
        }
        assertThat(twoFactor.status(mine).orElseThrow().enrolmentId()).isEqualTo(enrolment);
        cameFromTheProvider(14);
        open(post(twoFactorCard + "off").with(csrf()).param("code", TwoFactorTestCodes.current(secret)));
        assertThat(twoFactor.status(mine)).isEmpty();
    }

    /** The secret the Account screen shows while a second factor is being set up. */
    private String secretShown(Console console) throws Exception {
        return org.jsoup.Jsoup.parse(open(get(console.accountPage)).getResponse().getContentAsString())
                .getElementById("ac-2f-secret").text().replace(" ", "");
    }

    private void refusedForWantOfAPassword(MockHttpServletRequestBuilder change) throws Exception {
        assertThat(open(change.with(csrf())).getFlashMap().get("error")).asString().contains("Your account has no password");
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aRememberedBrowsersSessionIsStillTheProviders(Console console) throws Exception {
        linkTo(console.account, console.realm);
        rememberedBrowser(console, console.account);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void soIsThatOfAnAccountWithoutAPassword(Console console) throws Exception {
        use(true, false, "staff", false);
        makeAccount(console);
        rememberedBrowser(console, new AccountRef(console.account.siteId(), signedIn().principalId()));
    }

    private void rememberedBrowser(Console console, AccountRef account) throws Exception {
        String secret = TwoFactorTestCodes.newSecret();
        enrolled(account, secret);
        signIn(console);
        jakarta.servlet.http.Cookie cookie = java.util.Arrays.stream(open(post(console.login).with(csrf())
                .param("code", TwoFactorTestCodes.current(secret)).param("remember-browser", "1")).getResponse().getCookies())
                .filter(c -> c.getName().startsWith("runway_2f_")).findFirst().orElseThrow();
        assertThat(names()).as("the code was given just now").anyMatch(name -> name.startsWith("RUNWAY_CODE_GIVEN_AT"));

        assertThat(backWith(console, cookie)).isEqualTo(console.home);
        assertThat(signedIn().sso()).as("as through the provider without the cookie").isNotNull();
        assertThat(names()).as("this sign-in gave no code").noneMatch(name -> name.startsWith("RUNWAY_CODE_GIVEN_AT"));
        assertThat(inside(console)).isTrue();
        twoFactor.forgetBrowsers(account);
        assertThat(backWith(console, cookie)).as("forgotten").isEqualTo(console.login);
        assertThat(target(open(post(console.login).with(csrf()).param("restart", "1")))).isEqualTo(console.login);
        assertThat(inside(console)).as("the session from before").isTrue();
        links.forget(account, console.realm);
        assertThat(inside(console)).isFalse();
    }

    private String backWith(Console console, jakarta.servlet.http.Cookie cookie) throws Exception {
        String state = depart(console);
        return target(open(get(console.login + "/sso/idp").param("state", state).param("code", "c").cookie(cookie)));
    }

    /** An answer that took too long, and a password given for linking too long ago. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aSignInUnderWayLastsTenMinutes(Console console) throws Exception {
        linkTo(console.account, console.realm);
        String state = depart(console);
        startedAt(System.currentTimeMillis() - 11 * MINUTE);
        int calls = PROVIDER.tokenRequests.get();
        assertThat(comeBack(console, state)).isEqualTo(console.login + "?sso-problem=expired");
        assertThat(PROVIDER.tokenRequests).hasValue(calls);
        state = depart(console);
        startedAt(System.currentTimeMillis() - 9 * MINUTE);
        assertThat(comeBack(console, state)).isEqualTo(console.home);

        session = new MockHttpSession();
        password(console, "admin");
        allowedToLinkAt(console, System.currentTimeMillis() - 11 * MINUTE);
        assertThat(target(open(get(console.login).param("sso", "idp").param("link", "1"))))
                .isEqualTo(console.accountPage + "?sso-problem=expired#sso");
        allowedToLinkAt(console, System.currentTimeMillis() - 9 * MINUTE);
        assertThat(target(open(get(console.login).param("sso", "idp").param("link", "1")))).startsWith(PROVIDER.issuer());
    }

    private void startedAt(long at) {
        String name = attribute("RUNWAY_SSO_ATTEMPT::");
        SsoAttempt a = (SsoAttempt) session.getAttribute(name);
        session.setAttribute(name, new SsoAttempt(a.providerId(), a.issuer(), a.clientId(), a.state(), a.nonce(), a.verifier(),
                a.returnAddress(), at, a.linkFor()));
    }

    private void allowedToLinkAt(Console console, long at) throws Exception {
        open(post(console.accountPage + "/sso/link").with(csrf()).param("provider", "idp").param("currentPassword", PASSWORD));
        String name = attribute("RUNWAY_SSO_LINKING::");
        java.lang.reflect.Constructor<?> linking = session.getAttribute(name).getClass().getDeclaredConstructors()[0];
        linking.setAccessible(true);
        session.setAttribute(name, linking.newInstance(signedIn().principalId(), "idp", at));
    }

    /** On a cluster the session is stored after every request, and the next one may be another node's. */
    private void onAnotherNode() throws Exception {
        MockHttpSession there = new MockHttpSession();
        for (String name : names().toList()) {
            var bytes = new java.io.ByteArrayOutputStream();
            try (var out = new java.io.ObjectOutputStream(bytes)) {
                out.writeObject(session.getAttribute(name));
            }
            try (var in = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
                there.setAttribute(name, in.readObject());
            }
        }
        session = there;
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void everyStepMayBeAnsweredByAnotherNode(Console console) throws Exception {
        use(true, false, "staff", false);
        String state = depart(console);
        onAnotherNode();
        assertThat(comeBack(console, state)).isEqualTo(console.login);
        onAnotherNode();
        String question = question(open(get(console.login)).getResponse().getContentAsString());
        assertThat(target(open(post(console.login).with(csrf()).param("sso-create", question)))).isEqualTo(console.home);
        SsoSession through = signedIn().sso();
        onAnotherNode();
        assertThat(inside(console)).isTrue();
        assertThat(signedIn().sso()).as("still the provider's, with its end").isEqualTo(through).isNotNull();

        open(post(console.accountPage + "/two-factor/start").with(csrf()));
        onAnotherNode();
        String secret = secretShown(console);
        open(post(console.accountPage + "/two-factor/on").with(csrf()).param("code", TwoFactorTestCodes.current(secret)));
        AccountRef mine = new AccountRef(console.account.siteId(), signedIn().principalId());
        assertThat(twoFactor.status(mine)).isPresent();
        TwoFactorTestCodes.forgetUsedCodes(codes, mine);
        assertThat(signIn(console)).isEqualTo(console.login);
        onAnotherNode();
        assertThat(target(open(post(console.login).with(csrf()).param("code", TwoFactorTestCodes.current(secret)))))
                .isEqualTo(console.home);
        assertThat(signedIn().sso()).isNotNull();

        session = new MockHttpSession();
        PROVIDER.claims = claims -> {
            claims.put("sub", "person-2");
            return claims;
        };
        password(console, "admin");
        open(post(console.accountPage + "/sso/link").with(csrf()).param("provider", "idp").param("currentPassword", PASSWORD));
        onAnotherNode();
        Map<String, String> asked = query(target(open(get(console.login).param("sso", "idp").param("link", "1"))));
        expect(asked);
        onAnotherNode();
        assertThat(comeBack(console, asked.get("state"))).isEqualTo(console.accountPage + "?sso-linked#sso");
    }

    /** The one who proved their password is not the one who is signed in when the answer comes. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void anAnswerLinksNobodyButWhoAskedForIt(Console console) throws Exception {
        for (String next : new String[] {null, console == Console.PLATFORM ? "root" : "boss"}) {
            session = new MockHttpSession();
            password(console, "admin");
            open(post(console.accountPage + "/sso/link").with(csrf()).param("provider", "idp").param("currentPassword", PASSWORD));
            Map<String, String> asked = query(target(open(get(console.login).param("sso", "idp").param("link", "1"))));
            expect(asked);
            open(post(console == Console.PLATFORM ? "/app/logout" : "/logout").with(csrf()));
            assertThat(inside(console)).isFalse();
            if (next != null) {
                assertThat(password(console, next)).isEqualTo(console.home);
            }
            assertThat(attribute("RUNWAY_SSO_ATTEMPT::")).as("the browser still has it").isNotNull();
            assertThat(comeBack(console, asked.get("state"))).isEqualTo(next == null
                    ? console.login + "?sso-problem=expired" : console.accountPage + "?sso-problem=expired#sso");
            assertThat(links.list(null)).isEmpty();
            assertThat(links.list("acme")).isEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aPersonHasOneAccountOnAConsole(Console console) throws Exception {
        AccountRef other = new AccountRef(console.account.siteId(), "other-id");
        User user = new User("other-id", "other", hash, "Other", "", true, false, console.realm, Set.of(console.role), List.of());
        if (console == Console.PLATFORM) {
            appUsers.save(user);
        } else {
            siteUsers.save("acme", user);
        }
        List<AccountRef> first = console == Console.PLATFORM ? List.of(other) : List.of(other, AccountRef.platform("boss-id"));
        for (AccountRef owner : first) {
            linkTo(owner, console.realm);
            session = new MockHttpSession();
            password(console, "admin");
            open(post(console.accountPage + "/sso/link").with(csrf()).param("provider", "idp").param("currentPassword", PASSWORD));
            Map<String, String> asked = query(target(open(get(console.login).param("sso", "idp").param("link", "1"))));
            expect(asked);
            assertThat(comeBack(console, asked.get("state")))
                    .isEqualTo(console.accountPage + "?sso-problem=linked-elsewhere#sso");
            assertThat(links.of(console.account, console.realm)).isEmpty();
            assertThat(links.of(owner, console.realm)).hasSize(1);
            links.forget(owner, console.realm);
        }
    }

    private String onBeta(MockHttpServletRequestBuilder request) throws Exception {
        return target(open(request.with(sent -> {
            sent.setServerName("beta.test");
            return sent;
        })));
    }

    private void useOnBeta() {
        edit(p -> {
            List<SsoSettings.Use> uses = new ArrayList<>(p.uses());
            uses.add(new SsoSettings.Use("beta", true, false, null, false));
            return new SsoSettings.Provider(p.id(), p.name(), p.issuer(), p.clientId(), p.clientSecret(), true, false, uses);
        });
    }

    @Test
    void oneSitesProviderAndItsRuleAboutPasswordsAreNotAnotherSites() throws Exception {
        use(true, true, null, false);
        assertThat(open(get("http://beta.test/login")).getResponse().getContentAsString()).contains("name=\"password\"")
                .doesNotContain("sso=idp");
        assertThat(onBeta(get("/login").param("sso", "idp"))).isEqualTo("/login?sso-problem=expired");
        assertThat(names()).noneMatch(name -> name.startsWith("RUNWAY_SSO_ATTEMPT"));
        assertThat(onBeta(post("/login").with(csrf()).param("username", "admin").param("password", PASSWORD)))
                .isEqualTo("/__admin");
        assertThat(password(Console.SITE, "admin")).as("acme takes no password").isEqualTo("/login?error");
        useOnBeta();
        assertThat(onBeta(post("/login").with(csrf()).param("username", "admin").param("password", PASSWORD)))
                .as("nor does beta refuse one when it offers the same provider").isEqualTo("/__admin");
    }

    @Test
    void aSuperadminComesInOnlyOnTheirSitesAndAnAttemptCountsOnlyOnItsSite() throws Exception {
        useOnBeta();
        linkTo(AccountRef.platform("boss-id"), Realm.TENANT);
        Map<String, String> asked = query(onBeta(get("/login").param("sso", "idp")));
        assertThat(asked.get("redirect_uri")).isEqualTo("http://beta.test/login/sso/idp");
        expect(asked);
        assertThat(onBeta(get("/login/sso/idp").param("state", asked.get("state")).param("code", "c")))
                .isEqualTo("/login?sso-problem=unknown");
        String state = depart(Console.SITE);
        int calls = PROVIDER.tokenRequests.get();
        assertThat(onBeta(get("/login/sso/idp").param("state", state).param("code", "c"))).isEqualTo("/login?sso-problem=expired");
        assertThat(PROVIDER.tokenRequests).hasValue(calls);
        assertThat(comeBack(Console.SITE, state)).isEqualTo("/__admin");
    }

    /** The code, and what redeems it, must not go to an address that the settings were changed to since. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aProviderChangedMeanwhileGetsNoAnswer(Console console) throws Exception {
        linkTo(console.account, console.realm);
        int calls = PROVIDER.tokenRequests.get();
        try (FakeProvider elsewhere = new FakeProvider()) {
            List<UnaryOperator<SsoSettings.Provider>> changes = List.of(
                    p -> with(p, elsewhere.issuer(), p.clientId(), true),
                    p -> with(p, p.issuer(), "another-client", true),
                    p -> with(p, p.issuer(), p.clientId(), false));
            for (var change : changes) {
                use(true, false, null, false);
                String state = depart(console);
                edit(change);
                assertThat(comeBack(console, state)).isEqualTo(console.login + "?sso-problem=expired");
            }
            assertThat(elsewhere.tokenRequests).hasValue(0);
        }
        assertThat(PROVIDER.tokenRequests).hasValue(calls);
    }

    /** Whoever sees the browser's addresses must not be able to redeem the code. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void theVerifierNeverPassesThroughTheBrowser(Console console) throws Exception {
        linkTo(console.account, console.realm);
        String page = target(open(get(console.login).param("sso", "idp")));
        expect(query(page));
        assertThat(comeBack(console, query(page).get("state"))).isEqualTo(console.home);
        assertThat(PROVIDER.asked.get("code_verifier")).hasSizeGreaterThanOrEqualTo(43);
        assertThat(page).doesNotContain(PROVIDER.asked.get("code_verifier"));
    }

    /** Theirs are kept with the platform's, but as people of the sites. */
    @Test
    void theSuperadminsScreenTakesAwayTheirLinksAndTheirSecondFactor() throws Exception {
        AccountRef boss = AccountRef.platform("boss-id");
        linkTo(boss, Realm.TENANT);
        links.add(boss, Realm.APPLICATION, person(), false, 1);
        enrolled(boss, TwoFactorTestCodes.newSecret());
        password(Console.PLATFORM, "root");
        assertThat(open(post("/__app/masters/boss-id/remove-provider-links").with(csrf())).getFlashMap().get("flash")).isNotNull();
        assertThat(links.of(boss, Realm.TENANT)).isEmpty();
        assertThat(links.of(boss, Realm.APPLICATION)).as("not the platform's own of that id").hasSize(1);
        assertThat(open(post("/__app/masters/boss-id/remove-two-factor").with(csrf())).getFlashMap().get("flash")).isNotNull();
        assertThat(twoFactor.status(boss)).isEmpty();
        for (String again : List.of("remove-provider-links", "remove-two-factor")) {
            assertThat(open(post("/__app/masters/boss-id/" + again).with(csrf())).getFlashMap().get("error")).isNotNull();
        }
    }
}
