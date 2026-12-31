package mx.quest.runway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteContextFilter;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.SignInSettings;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import mx.quest.runway.twofactor.TwoFactorStore;
import mx.quest.runway.twofactor.TwoFactorTestCodes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * The second step of the sign-in through both real security chains: nobody is signed in before the code, and none of the
 * ways around it works.
 */
@SpringBootTest
class SecondFactorSignInTest {

    private static final String PASSWORD = "Sup3r-Secret-9";
    private static Path external;
    private static StorageLayout layout;
    private static String hash;

    /** The two consoles and the account that signs in to each. */
    enum Console {
        PLATFORM("/app/login", "/__app", AccountRef.platform("app-master")),
        SITE("/login", "/__admin", AccountRef.siteUser("acme", "acme-admin"));

        final String login;
        final String home;
        final AccountRef account;

        Console(String login, String home, AccountRef account) {
            this.login = login;
            this.home = home;
            this.account = account;
        }
    }

    static final class CountingGate implements LoginAttemptGate {
        final AtomicInteger failures = new AtomicInteger();
        final AtomicInteger successes = new AtomicInteger();
        volatile boolean locked;
        /** Runs between the check of the pending sign-in and the check of the code, where another request could act. */
        volatile Runnable meanwhile = () -> { };

        @Override
        public boolean isLocked(String clientIp) {
            meanwhile.run();
            return locked;
        }

        @Override
        public void recordFailure(String clientIp) {
            failures.incrementAndGet();
        }

        @Override
        public void recordSuccess(String clientIp) {
            successes.incrementAndGet();
        }
    }

    @TestConfiguration
    static class Beans {
        @Bean
        @Primary
        CountingGate secondFactorTestGate() {
            return new CountingGate();
        }
    }

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-2f");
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
        accounts();
    }

    private static void accounts() {
        UserStore users = new UserStore(new YamlStore());
        users.save(external.resolve("app-users.yml"), new User("app-master", "admin", hash, "Admin", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(external.resolve("site-users.yml"), new User("boss-id", "boss", hash, "Boss", "", true, true,
                Realm.TENANT, Set.of(Roles.SUPERADMIN), List.of("acme", "beta")));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-admin", "admin", hash, "Admin", "", true,
                false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SiteResolver siteResolver;
    @Autowired
    private TwoFactorService twoFactor;
    @Autowired
    private TwoFactorStore store;
    @Autowired
    private SignInSettingsStore settings;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private SiteUserStore siteUsers;
    @Autowired
    private mx.quest.runway.recovery.RecoveryTokenStore recovery;
    @Autowired
    private CountingGate gate;
    @MockitoSpyBean
    private SignInNotices notices;

    private MockMvc mvc;
    private MockHttpSession session;
    private final Map<Console, String> secrets = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(new SiteContextFilter(siteResolver))
                .apply(springSecurity()).build();
        session = new MockHttpSession();
        gate.failures.set(0);
        gate.successes.set(0);
        gate.locked = false;
        gate.meanwhile = () -> { };
        for (Console console : Console.values()) {
            Files.deleteIfExists(file(console));
        }
        settings.changePlatform(s -> SignInSettings.NONE);
        settings.changeSite("acme", s -> SignInSettings.NONE);
        appUsers.update("app-master", u -> u.withPasswordHash(hash));
        siteUsers.update("acme", "acme-admin", u -> u.withPasswordHash(hash).withEnabled(true));
    }

    private static Path file(Console console) {
        return (console == Console.PLATFORM ? external : layout.siteDir("acme")).resolve(TwoFactorStore.FILE);
    }

    private List<String> enrol(Console console) {
        String secret = TwoFactorTestCodes.newSecret();
        secrets.put(console, secret);
        List<String> codes = twoFactor.enable(console.account, secret, TwoFactorTestCodes.current(secret)).orElseThrow();
        TwoFactorTestCodes.forgetUsedCodes(store, console.account);
        return codes;
    }

    private String code(Console console) {
        return TwoFactorTestCodes.current(secrets.get(console));
    }

    private String wrong(Console console) {
        return TwoFactorTestCodes.wrong(secrets.get(console));
    }

    private MvcResult send(MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = mvc.perform(request.session(session)).andReturn();
        session = (MockHttpSession) result.getRequest().getSession(); // as a browser: the same one, whatever its id
        return result;
    }

    private String password(Console console) throws Exception {
        return send(post(console.login).param("username", "admin").param("password", PASSWORD).with(csrf()))
                .getResponse().getRedirectedUrl();
    }

    private String code(Console console, String code) throws Exception {
        return send(post(console.login).param("code", code).with(csrf())).getResponse().getRedirectedUrl();
    }

    private boolean signedIn(Console console) throws Exception {
        MvcResult home = send(get(console.home + "/account"));
        return home.getResponse().getStatus() == 200;
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void withoutASecondFactorNothingChanges(Console console) throws Exception {
        assertThat(password(console)).isEqualTo(console.home);
        assertThat(signedIn(console)).isTrue();
        assertThat(gate.successes).hasValue(1);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void afterThePasswordNobodyIsSignedInUntilTheCode(Console console) throws Exception {
        enrol(console);
        String before = session.getId();
        assertThat(password(console)).isEqualTo(console.login);
        assertThat(session.getId()).isNotEqualTo(before);
        assertThat(signedIn(console)).isFalse();
        assertThat(java.util.Collections.list(session.getAttributeNames())).noneMatch(n -> n.contains("SECURITY_CONTEXT"));
        assertThat(send(get("/actuator/prometheus")).getResponse().getStatus()).isNotEqualTo(200);
        assertThat(gate.successes).as("a right password alone must not clear the lockout").hasValue(0);
        String page = send(get(console.login)).getResponse().getContentAsString();
        assertThat(page).contains("name=\"code\"", "remember-browser").doesNotContain("name=\"password\"", "<svg");

        String half = session.getId();
        assertThat(code(console, code(console))).isEqualTo(console.home);
        assertThat(session.getId()).isNotEqualTo(half);
        assertThat(signedIn(console)).isTrue();
        assertThat(send(get("/actuator/prometheus")).getResponse().getStatus() == 200).isEqualTo(console == Console.PLATFORM);
        assertThat(gate.successes).hasValue(1);
        assertThat(send(get(console.login)).getResponse().getContentAsString()).contains("name=\"password\"");
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aWrongCodeCountsAsAFailedSignInAndTheFifthAsksForThePasswordAgain(Console console) throws Exception {
        enrol(console);
        password(console);
        for (int i = 1; i <= 4; i++) {
            assertThat(code(console, wrong(console))).isEqualTo(console.login + "?code=wrong");
        }
        assertThat(code(console, wrong(console))).isEqualTo(console.login + "?expired");
        assertThat(gate.failures).hasValue(5);
        assertThat(code(console, code(console))).as("a code without its password").isEqualTo(console.login + "?expired");
        assertThat(signedIn(console)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aLockedAddressIsNotAskedAnyFurther(Console console) throws Exception {
        enrol(console);
        password(console);
        gate.locked = true;
        assertThat(code(console, code(console))).isEqualTo(console.login + "?locked");
        assertThat(signedIn(console)).isFalse();
        gate.locked = false;
        assertThat(code(console, code(console))).isEqualTo(console.home);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aRecoveryCodeSignsInOnce(Console console) throws Exception {
        String recovery = enrol(console).get(0);
        password(console);
        assertThat(code(console, recovery)).isEqualTo(console.home);
        session = new MockHttpSession();
        password(console);
        assertThat(code(console, recovery)).isEqualTo(console.login + "?code=wrong");
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aNewPasswordOrASuspensionEndsAHalfDoneSignIn(Console console) throws Exception {
        enrol(console);
        password(console);
        if (console == Console.PLATFORM) {
            appUsers.update("app-master", u -> u.withPasswordHash(hash + "x"));
        } else {
            siteUsers.update("acme", "acme-admin", u -> u.withEnabled(false));
        }
        assertThat(code(console, code(console))).isEqualTo(console.login + "?expired");
        assertThat(signedIn(console)).isFalse();
    }

    @Test
    void aHalfDoneSignInCountsOnItsOwnConsoleOnly() throws Exception {
        enrol(Console.PLATFORM);
        enrol(Console.SITE);
        password(Console.PLATFORM);
        assertThat(code(Console.SITE, code(Console.SITE))).isEqualTo("/login?expired");
        assertThat(code(Console.PLATFORM, code(Console.SITE))).isEqualTo("/app/login?code=wrong");
        assertThat(signedIn(Console.SITE)).isFalse();
        assertThat(signedIn(Console.PLATFORM)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void anotherSpellingOfThePathIsTheSameStep(Console console) throws Exception {
        enrol(console);
        password(console);
        String spelled = console.login.replace("login", "%6Cogin");
        MvcResult result = send(post(java.net.URI.create(spelled)).param("code", wrong(console)).with(csrf()));
        assertThat(result.getResponse().getRedirectedUrl()).isEqualTo(console.login + "?code=wrong");
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void startingAgainDropsTheHalfDoneSignIn(Console console) throws Exception {
        enrol(console);
        password(console);
        assertThat(send(post(console.login).param("restart", "1").with(csrf())).getResponse().getRedirectedUrl())
                .isEqualTo(console.login);
        assertThat(send(get(console.login)).getResponse().getContentAsString()).contains("name=\"password\"");
        assertThat(code(console, code(console))).isEqualTo(console.login + "?expired");
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aRememberedBrowserIsNotAskedUntilTheDaysAreOverOrThePasswordChanges(Console console) throws Exception {
        enrol(console);
        password(console);
        MvcResult done = send(post(console.login).param("code", code(console)).param("remember-browser", "1").with(csrf()));
        Cookie cookie = java.util.Arrays.stream(done.getResponse().getCookies())
                .filter(c -> c.getName().startsWith("runway_2f_")).findFirst().orElseThrow();
        assertThat(cookie.isHttpOnly()).isTrue();
        assertThat(cookie.getMaxAge()).isEqualTo(30 * 86_400);
        assertThat(Files.readString(file(console))).doesNotContain(cookie.getValue());

        assertThat(passwordWith(console, cookie)).isEqualTo(console.home);
        assertThat(signedIn(console)).isTrue();
        assertThat(passwordWith(console, new Cookie(cookie.getName(), "A".repeat(52)))).isEqualTo(console.login);
        Console other = console == Console.SITE ? Console.PLATFORM : Console.SITE;
        enrol(other);
        String otherName = other == Console.SITE ? "runway_2f_site_acme" : "runway_2f_app";
        assertThat(passwordWith(other, new Cookie(otherName, cookie.getValue()))).isEqualTo(other.login);

        days(console, 0);
        assertThat(passwordWith(console, cookie)).as("0 days applies at once").isEqualTo(console.login);
        days(console, 30);
        String again = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PASSWORD);
        if (console == Console.PLATFORM) {
            appUsers.update("app-master", u -> u.withPasswordHash(again));
        } else {
            siteUsers.update("acme", "acme-admin", u -> u.withPasswordHash(again));
        }
        assertThat(passwordWith(console, cookie)).as("a new password").isEqualTo(console.login);
    }

    private void days(Console console, int days) throws IOException {
        if (console == Console.PLATFORM) {
            settings.changePlatform(s -> new SignInSettings(null, days, null));
        } else {
            settings.changeSite("acme", s -> new SignInSettings(null, days, null));
        }
    }

    private String passwordWith(Console console, Cookie cookie) throws Exception {
        session = new MockHttpSession();
        return send(post(console.login).param("username", "admin").param("password", PASSWORD).cookie(cookie)
                .with(csrf())).getResponse().getRedirectedUrl();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void whereItIsRequiredItIsSetUpBeforeAnythingElse(Console console) throws Exception {
        settings.changePlatform(s -> new SignInSettings(true, null, true));
        assertThat(password(console)).isEqualTo(console.login);
        assertThat(signedIn(console)).isFalse();
        String page = send(get(console.login)).getResponse().getContentAsString();
        assertThat(page).contains("<svg", "name=\"code\"");
        String secret = page.replaceAll("(?s).*id=\"lc-secret\"[^>]*>([A-Z2-7]+)<.*", "$1");
        assertThat(code(console, TwoFactorTestCodes.wrong(secret))).isEqualTo(console.login + "?code=wrong");
        assertThat(twoFactor.status(console.account)).isEmpty();
        assertThat(code(console, TwoFactorTestCodes.current(secret))).isEqualTo(console.home + "/account#two-factor");
        assertThat(signedIn(console)).isTrue();
        assertThat(twoFactor.status(console.account)).isPresent();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aDamagedFileRefusesTheSignIn(Console console) throws Exception {
        enrol(console);
        Files.writeString(file(console), "accounts: [{");
        assertThat(password(console)).isEqualTo(console.login + "?unavailable");
        assertThat(signedIn(console)).isFalse();
        assertThat(send(get(console.login + "?unavailable")).getResponse().getContentAsString()).contains("lg-unavailable", "cannot be checked on this server");
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aCodeWithoutTheFormsTokenIsRefused(Console console) throws Exception {
        enrol(console);
        password(console);
        MvcResult result = send(post(console.login).param("code", code(console)));
        assertThat(result.getResponse().getRedirectedUrl()).isNull();
        assertThat(signedIn(console)).isFalse();
    }

    /** Ending one's own half-done sign-in at the right moment must not hide the guess from the lockout and the journal. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aGuessCountsEvenIfItsSignInIsEndedMeanwhile(Console console) throws Exception {
        enrol(console);
        password(console);
        gate.meanwhile = () -> java.util.Collections.list(session.getAttributeNames()).stream()
                .filter(n -> n.startsWith("RUNWAY_PENDING_SIGN_IN")).forEach(session::removeAttribute);
        assertThat(code(console, wrong(console))).isEqualTo(console.login + "?expired");
        assertThat(gate.failures).hasValue(1);
        assertThat(signedIn(console)).isFalse();
    }

    /** What an administrator of one site could write into its backup: the platform superadmin's id, as a superadmin. */
    @Test
    void aSitesFileCannotReachThePlatformsSecondFactors() throws Exception {
        Path file = layout.siteDir("acme").resolve("users.yml");
        String before = Files.readString(file);
        try {
            new UserStore(new YamlStore()).save(file, new User("app-master", "forged", hash, "F", "", true, true,
                    Realm.TENANT, Set.of(Roles.ADMIN), List.of("acme", "beta")));
            siteUsers.evictForTest("acme");
            settings.changeSite("acme", s -> new SignInSettings(true, null, null));
            assertThat(send(post("/login").param("username", "forged").param("password", PASSWORD).with(csrf()))
                    .getResponse().getRedirectedUrl()).isEqualTo("/login");
            String page = send(get("/login")).getResponse().getContentAsString();
            String secret = page.replaceAll("(?s).*id=\"lc-secret\"[^>]*>([A-Z2-7]+)<.*", "$1");
            code(Console.SITE, TwoFactorTestCodes.current(secret));
            assertThat(twoFactor.status(AccountRef.platform("app-master"))).as("the superadmin's account").isEmpty();
            assertThat(twoFactor.status(AccountRef.siteUser("acme", "app-master"))).isPresent();
            User read = siteUsers.findByPrincipalId("acme", "app-master").orElseThrow();
            assertThat(read.master()).isFalse();
            assertThat(read.sites()).isEmpty();
            assertThat(siteUsers.list("acme")).noneMatch(User::master);
        } finally {
            Files.writeString(file, before);
            siteUsers.evictForTest("acme");
        }
    }

    /** One superadmin, two sites, one session, as under a shared cookie domain. */
    @Test
    void aSuperadminsHalfDoneSignInCountsOnItsOwnSiteOnly() throws Exception {
        AccountRef boss = AccountRef.platform("boss-id");
        twoFactor.remove(boss);
        String secret = TwoFactorTestCodes.newSecret();
        twoFactor.enable(boss, secret, TwoFactorTestCodes.current(secret));
        TwoFactorTestCodes.forgetUsedCodes(store, boss);
        assertThat(send(post("/login").param("username", "boss").param("password", PASSWORD).with(csrf())).getResponse()
                .getRedirectedUrl()).isEqualTo("/login");
        MvcResult onBeta = send(post("http://beta.test/login").param("code", TwoFactorTestCodes.current(secret)).with(csrf()));
        assertThat(onBeta.getResponse().getRedirectedUrl()).isEqualTo("/login?expired");
        assertThat(send(get("http://beta.test/__admin/account")).getResponse().getStatus()).isNotEqualTo(200);
        assertThat(code(Console.SITE, TwoFactorTestCodes.current(secret))).isEqualTo("/__admin");
        assertThat(signedIn(Console.SITE)).isTrue();
        assertThat(send(get("http://beta.test/__admin/account")).getResponse().getStatus()).isNotEqualTo(200);
        twoFactor.remove(boss);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aPasswordResetByLinkStillNeedsTheCode(Console console) throws Exception {
        enrol(console);
        boolean platform = console == Console.PLATFORM;
        String token = recovery.issue(platform ? Realm.APPLICATION : Realm.TENANT, platform ? null : "acme",
                console.account.principalId(), "admin", false, java.time.Duration.ofHours(1), System.currentTimeMillis());
        MvcResult reset = send(post(platform ? "/app/reset" : "/reset").param("token", token).param("password", "Other-Pass-9")
                .param("newPassword", "Other-Pass-9").param("confirm", "Other-Pass-9").param("confirmPassword", "Other-Pass-9")
                .with(csrf()));
        assertThat(reset.getResponse().getRedirectedUrl()).isEqualTo(console.login + "?reset");
        assertThat(signedIn(console)).isFalse();
        assertThat(send(post(console.login).param("username", "admin").param("password", "Other-Pass-9").with(csrf()))
                .getResponse().getRedirectedUrl()).isEqualTo(console.login);
        assertThat(signedIn(console)).isFalse();
        assertThat(code(console, code(console))).isEqualTo(console.home);
    }

    /** What a stolen session wants is a way in that outlives it; a remembered browser gave no code either. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void changesThatGiveSomebodyAWayInNeedARecentCode(Console console) throws Exception {
        enrol(console);
        password(console);
        code(console, code(console));
        assertThat(create(console, "first")).as("right after a sign-in with a code").isTrue();
        String at = java.util.Collections.list(session.getAttributeNames()).stream()
                .filter(n -> n.startsWith("RUNWAY_CODE_GIVEN_AT")).findFirst().orElseThrow();
        session.setAttribute(at, System.currentTimeMillis() - 12 * 60_000);
        assertThat(send(get(console.home + "/users")).getResponse().getContentAsString()).as("asked again in good time")
                .contains("id=\"op-confirm\"");
        assertThat(create(console, "still")).isTrue();
        session.setAttribute(at, System.currentTimeMillis() - 16 * 60_000);
        assertThat(create(console, "second")).isFalse();
        assertThat(send(get(console.home + "/users")).getResponse().getContentAsString())
                .contains("id=\"op-confirm\"", "value=\"" + console.home + "/users\"");

        TwoFactorTestCodes.forgetUsedCodes(store, console.account);
        String confirm = console.home + "/account/confirm";
        send(post(confirm).param("code", wrong(console)).param("back", console.home + "/users").with(csrf()));
        assertThat(create(console, "third")).isFalse();
        assertThat(send(post(confirm).param("code", code(console)).param("back", "https://elsewhere.example/").with(csrf()))
                .getResponse().getRedirectedUrl()).isEqualTo(console.home + "/account");
        assertThat(create(console, "fourth")).isTrue();
        assertThat(send(get(console.home + "/users")).getResponse().getContentAsString()).doesNotContain("op-confirm-code");
    }

    private boolean create(Console console, String name) throws Exception {
        String unique = name + "-" + console.name().toLowerCase(Locale.ROOT) + System.nanoTime();
        send(post(console.home + "/%75sers/create".replace("%75", name.equals("second") ? "%75" : "u")).param("username", unique)
                .param("password", "Some-Pass-12").param("role", platformRole(console)).param("tier", platformRole(console))
                .with(csrf()));
        return console == Console.PLATFORM ? appUsers.findByUsername(unique).isPresent()
                : siteUsers.findByUsername("acme", unique).isPresent();
    }

    private static String platformRole(Console console) {
        return console == Console.PLATFORM ? "SYSTEMOPERATOR" : "OPERATOR";
    }

    // ---- whose second factor may be removed on the Users screen ---------------------------------------------------

    /** The error message a change was answered with; {@code null} for none. */
    private String refusal(MockHttpServletRequestBuilder change) throws Exception {
        return (String) send(change.with(csrf())).getFlashMap().get("error");
    }

    private String administrator(Console console) {
        User user = new User("second-admin", "second", hash, "Second", "second@example.test", true, false,
                console == Console.PLATFORM ? Realm.APPLICATION : Realm.TENANT,
                Set.of(console == Console.PLATFORM ? Roles.SYSTEM_ADMIN : Roles.ADMIN), List.of());
        if (console == Console.PLATFORM) {
            appUsers.delete("second-admin");
            appUsers.save(user);
        } else {
            siteUsers.delete("acme", "second-admin");
            siteUsers.save("acme", user);
        }
        return "second";
    }

    /**
     * On the consoles an administrator may act on everybody, so these two rules are all that keeps a borrowed session from
     * turning the second factor of its own account off here, or a platform administrator from the pinned superadmin's.
     */
    @ParameterizedTest
    @EnumSource(Console.class)
    void theUsersScreenRemovesNeitherOnesOwnNorThePinnedSuperadmins(Console console) throws Exception {
        String remove = console.home + "/users/%s/remove-two-factor";
        String name = administrator(console);
        AccountRef mine = new AccountRef(console.account.siteId(), "second-admin");
        String secret = TwoFactorTestCodes.newSecret();
        twoFactor.enable(mine, secret, TwoFactorTestCodes.current(secret)).orElseThrow();
        TwoFactorTestCodes.forgetUsedCodes(store, mine);
        enrol(console);
        send(post(console.login).param("username", name).param("password", PASSWORD).with(csrf()));
        assertThat(code(console, TwoFactorTestCodes.current(secret))).isEqualTo(console.home);

        assertThat(refusal(post(remove.formatted("second-admin")))).contains("your own two-factor sign-in off on your Account");
        assertThat(twoFactor.status(mine)).isPresent();
        String another = refusal(post(remove.formatted(console.account.principalId())));
        if (console == Console.PLATFORM) {
            assertThat(another).contains("removed only on the server");
            assertThat(twoFactor.status(console.account)).isPresent();
        } else {
            assertThat(another).as("another administrator's").isNull();
            assertThat(twoFactor.status(console.account)).isEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void theOwnerIsToldThatSomebodyRemovedTheirSecondFactor(Console console) throws Exception {
        administrator(console);
        AccountRef other = new AccountRef(console.account.siteId(), "second-admin");
        String secret = TwoFactorTestCodes.newSecret();
        twoFactor.enable(other, secret, TwoFactorTestCodes.current(secret)).orElseThrow();
        password(console);
        assertThat(refusal(post(console.home + "/users/second-admin/remove-two-factor"))).isNull();
        assertThat(twoFactor.status(other)).isEmpty();
        Mockito.verify(notices).tell(argThat(user -> user.principalId().equals("second-admin")),
                eq(SignInNotices.Kind.TURNED_OFF), eq(console == Console.PLATFORM ? "Runway" : "acme"), any());
    }

    // ---- codes typed inside a session -----------------------------------------------------------------------------

    /** Otherwise a borrowed session could guess at codes without the address ever being locked. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aWrongCodeInsideASessionCountsForItsAddressAndALockedOneIsNotAsked(Console console) throws Exception {
        enrol(console);
        password(console);
        code(console, code(console));
        TwoFactorTestCodes.forgetUsedCodes(store, console.account);
        String at = java.util.Collections.list(session.getAttributeNames()).stream()
                .filter(n -> n.startsWith("RUNWAY_CODE_GIVEN_AT")).findFirst().orElseThrow();
        session.removeAttribute(at);
        String confirm = console.home + "/account/confirm";

        assertThat(refusal(post(confirm).param("code", wrong(console)))).isNotNull();
        assertThat(gate.failures).hasValue(1);
        assertThat(refusal(post(confirm).param("code", "not a code"))).isNotNull();
        assertThat(gate.failures).as("no guess at a code").hasValue(1);
        gate.locked = true;
        assertThat(refusal(post(confirm).param("code", code(console)))).contains("Too many failed sign-in attempts");
        assertThat(create(console, "locked")).isFalse();
        gate.locked = false;
        assertThat(refusal(post(confirm).param("code", code(console)))).as("the locked one was not used up").isNull();
        assertThat(create(console, "unlocked")).isTrue();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void theOwnerIsToldOnceThatCodesAreBeingGuessedInTheirSession(Console console) throws Exception {
        String recovery = enrol(console).getFirst();
        password(console);
        code(console, code(console));
        Mockito.clearInvocations(notices);
        for (int i = 1; i <= 11; i++) {
            Mockito.verify(notices, Mockito.times(i <= 10 ? 0 : 1)).tell(argThat(u -> u.principalId()
                    .equals(console.account.principalId())), eq(SignInNotices.Kind.GUESSING),
                    eq(console == Console.PLATFORM ? "Runway" : "acme"), any());
            refusal(post(console.home + "/account/confirm").param("code", wrong(console)));
        }
        Mockito.verify(notices, Mockito.times(1)).tell(any(), any(), any(), any());
        assertThat(gate.failures).as("the eleventh is not even looked at").hasValue(10);
        assertThat(refusal(post(console.home + "/account/confirm").param("code", recovery))).isNull();
    }
}
