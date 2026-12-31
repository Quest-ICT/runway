package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import mx.quest.runway.platform.PlatformSettings;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.SsoTestSessions;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteContextFilter;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettings.Creation;
import mx.quest.runway.sso.SsoSettings.Provider;
import mx.quest.runway.sso.SsoSettings.Use;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.sso.SsoTestPeople;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.SignInSettings;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import mx.quest.runway.twofactor.TwoFactorTestCodes;

/**
 * The forms of the sign-in settings, and the removal of somebody's second factor and provider links in the three lists of
 * accounts, posted as the pages render them.
 */
@SpringBootTest
class SignInFormsTest {

    private static final String PW = "Sign-In-Forms-9";
    private static Path external;
    private static StorageLayout layout;

    /** The lists of accounts: who opens each, and somebody in it. */
    enum Accounts {
        PLATFORM("/app/login", "root", "/__app/users", "app-master", AccountRef.platform("app-op"), Realm.APPLICATION),
        SUPERADMINS("/app/login", "root", "/__app/masters", null, AccountRef.platform("boss"), Realm.TENANT),
        SITE("/login", "admin", "/__admin/users", "acme-admin", AccountRef.siteUser("acme", "acme-op"), Realm.TENANT);

        final String login;
        final String who;
        final String page;
        final String self;
        final AccountRef somebody;
        final Realm realm;

        Accounts(String login, String who, String page, String self, AccountRef somebody, Realm realm) {
            this.login = login;
            this.who = who;
            this.page = page;
            this.self = self;
            this.somebody = somebody;
            this.realm = realm;
        }
    }

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-sign-in-forms");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        layout = StorageLayout.from(props);
        new SiteStore(layout, new YamlStore()).save(new Site("acme", "Acme", List.of("localhost"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        new SiteStore(layout, new YamlStore()).save(new Site("beta", "Beta", List.of("beta.test"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        UserStore users = new UserStore(new YamlStore());
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(external.resolve("app-users.yml"), new User("app-op", "op", hash, "Op", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        users.save(external.resolve("site-users.yml"), new User("boss", "boss", hash, "Boss", "", true, true, Realm.TENANT,
                Set.of(Roles.SUPERADMIN), List.of("acme")));
        Path site = layout.siteDir("acme").resolve("users.yml");
        users.save(site, new User("acme-admin", "admin", hash, "Admin", "", true, false, Realm.TENANT, Set.of(Roles.ADMIN),
                List.of()));
        users.save(site, new User("acme-op", "op", hash, "Op", "", true, false, Realm.TENANT, Set.of(Roles.OPERATOR),
                List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.security.secret-key", () -> "a long platform key for the tests");
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SiteResolver siteResolver;
    @Autowired
    private SignInSettingsStore signIn;
    @Autowired
    private SsoSettingsStore providers;
    @Autowired
    private SsoLinkStore links;
    @Autowired
    private TwoFactorService twoFactor;
    @Autowired
    private PlatformSettingsStore platform;
    private MockMvc mvc;
    private MockHttpSession session;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(new SiteContextFilter(siteResolver))
                .apply(springSecurity()).build();
        for (Path folder : List.of(external, layout.siteDir("acme"))) {
            Files.deleteIfExists(folder.resolve(SsoLinkStore.FILE));
        }
        for (AccountRef account : List.of(AccountRef.platform("app-master"), AccountRef.siteUser("acme", "acme-admin"))) {
            twoFactor.remove(account);
        }
        signIn.changePlatform(now -> SignInSettings.NONE);
        signIn.changeSite("acme", now -> SignInSettings.NONE);
    }

    private void signIn(String login, String who) throws Exception {
        session = (MockHttpSession) mvc.perform(formLogin(login).user(who).password(PW)).andReturn().getRequest()
                .getSession(false);
    }

    private Document page(String address) throws Exception {
        MvcResult answer = mvc.perform(get(address).session(session)).andReturn();
        assertThat(answer.getResponse().getStatus()).as(address).isEqualTo(200);
        return Jsoup.parse(answer.getResponse().getContentAsString());
    }

    private void send(RenderedForm form) throws Exception {
        MvcResult answer = mvc.perform(form.send().session(session)).andReturn();
        assertThat(answer.getFlashMap().get("flash")).as("error: " + answer.getFlashMap().get("error")).isNotNull();
    }

    @Test
    void thePlatformsSignInSettings() throws Exception {
        signIn("/app/login", "root");
        signIn.changePlatform(now -> new SignInSettings(false, 12, true));
        send(RenderedForm.of(page("/__app/settings"), "#ps-signin-form"));
        assertThat(signIn.platform()).isEqualTo(new SignInSettings(false, 12, true));
        send(RenderedForm.of(page("/__app/settings"), "#ps-signin-form").untick("requiredOnSites"));
        assertThat(signIn.platform().requiredOnSites()).isFalse();
        assertThat(signIn.platform().required()).isFalse();
        send(RenderedForm.of(page("/__app/settings"), "#ps-signin-form").tick("required").type("rememberDays", "3"));
        assertThat(signIn.platform()).isEqualTo(new SignInSettings(true, 3, false));
    }

    @Test
    void aSitesSignInSettings() throws Exception {
        signIn("/login", "admin");
        send(RenderedForm.of(page("/__admin/config"), "#cfg-signin-form").type("rememberDays", "5"));
        assertThat(signIn.site("acme").days()).isEqualTo(5);
        assertThat(signIn.site("acme").required()).isFalse();
        send(RenderedForm.of(page("/__admin/config"), "#cfg-signin-form").tick("required"));
        assertThat(signIn.site("acme").required()).isTrue();
        SignInSettings before = signIn.site("acme");
        send(RenderedForm.of(page("/__admin/config"), "#cfg-signin-form"));
        assertThat(signIn.site("acme")).isEqualTo(before);
    }

    @Test
    void aSiteManagerSeesWhatThePlatformSet() throws Exception {
        signIn("/login", "admin");
        assertThat(page("/__admin/config").getElementById("cfg-sso")).isNull();
        try {
            for (boolean refused : new boolean[] {false, true}) {
                providers.change(now -> new SsoSettings(List.of(new Provider("idp", "Example ID", "https://login.example.com",
                        "c", "x", true, false, List.of(new Use("acme", true, refused, new Creation("groups", "staff",
                        Roles.OPERATOR), false))))));
                if (!refused) {
                    assertThat(page("/__admin/config").getElementById("cfg-sso").text()).contains("Example ID", "makes accounts")
                            .doesNotContain("staff", "refuses passwords");
                }
            }
            assertThat(mvc.perform(get("/__admin/config").session(session)).andReturn().getResponse().getRedirectedUrl())
                    .as("whoever came in with a password is out").endsWith("/login");
            AccountRef admin = AccountRef.siteUser("acme", "acme-admin");
            String link = links.add(admin, Realm.TENANT, SsoTestPeople.person("https://login.example.com", "me"), false, 1)
                    .orElseThrow().id();
            session = SsoTestSessions.onSite("acme", new UserStore(new YamlStore()).findByPrincipalId(
                    layout.siteDir("acme").resolve("users.yml"), "acme-admin").orElseThrow(), "idp", link);
            assertThat(page("/__admin/config").getElementById("cfg-sso").text()).contains("Example ID", "refuses passwords");
        } finally {
            providers.change(now -> SsoSettings.NONE);
        }
    }

    @ParameterizedTest
    @EnumSource(Accounts.class)
    void somebodysSecondFactorAndLinksAreRemovedAndNotOnesOwn(Accounts list) throws Exception {
        signIn(list.login, list.who);
        links.add(list.somebody, list.realm, SsoTestPeople.person("https://login.example.com", "p"), false, 1);
        String secret = TwoFactorTestCodes.newSecret();
        twoFactor.enable(list.somebody, secret, TwoFactorTestCodes.current(secret)).orElseThrow();
        if (list.self != null) {
            links.add(new AccountRef(list.somebody.siteId(), list.self), list.realm,
                    SsoTestPeople.person("https://login.example.com", "me"), false, 1);
        }
        Document page = page(list.page);
        String remove = "form[action$=/remove-provider-links]";
        assertThat(page.select(remove)).as("not on one's own row").hasSize(1);
        send(RenderedForm.of(page, remove));
        assertThat(links.of(list.somebody, list.realm)).isEmpty();
        send(RenderedForm.of(page, "form[action$=/remove-two-factor]"));
        assertThat(twoFactor.status(list.somebody)).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Accounts.class)
    void aListSaysWhenTheLinksCannotBeRead(Accounts list) throws Exception {
        signIn(list.login, list.who);
        assertThat(page(list.page).getElementById("op-links-unreadable")).isNull();
        Files.writeString((list.somebody.siteId() == null ? external : layout.siteDir("acme")).resolve(SsoLinkStore.FILE),
                "links: {{{ damaged");
        assertThat(page(list.page).getElementById("op-links-unreadable")).isNotNull();
    }

    @Test
    void aSiteThatRefusesPasswordsStillLeadsToAReset() throws Exception {
        platform.update(previous -> PlatformSettings.EMPTY.withSmtp(new PlatformSettings.Smtp("smtp.example.com", 587, false,
                null, null, "noreply@example.com", true, false)));
        providers.change(now -> new SsoSettings(List.of(new Provider("idp", "Example ID", "https://login.example.com", "c",
                "x", true, false, List.of(new Use("beta", true, true, null, false))))));
        try {
            Document page = Jsoup.parse(mvc.perform(get("http://beta.test/login")).andReturn().getResponse()
                    .getContentAsString());
            assertThat(page.getElementById("lg-form")).as("no password form").isNull();
            assertThat(page.select("#lg-forgot a").attr("href")).isEqualTo("/forgot-password");
        } finally {
            providers.change(now -> SsoSettings.NONE);
            platform.update(previous -> PlatformSettings.EMPTY);
        }
    }

    @Test
    void aWrongCodeOnTheConfirmationCardIsSaidWithItsApostrophe() throws Exception {
        signIn("/app/login", "root");
        AccountRef root = AccountRef.platform("app-master");
        // Turned on from the session itself, which therefore stays.
        quietly(RenderedForm.of(page("/__app/account"), "#ac-2f-start-form"));
        String secret = page("/__app/account").getElementById("ac-2f-secret").text().replace(" ", "");
        quietly(RenderedForm.of(page("/__app/account"), "#ac-2f-on-form").type("currentPassword", PW)
                .type("code", TwoFactorTestCodes.current(secret)));
        assertThat(twoFactor.status(root)).isPresent();
        MvcResult answer = mvc.perform(post("/__app/account/confirm").session(session).with(csrf())
                .param("code", TwoFactorTestCodes.wrong(secret)).param("back", "/__app/users")).andReturn();
        assertThat((String) answer.getFlashMap().get("error")).contains("the phone's clock");
    }

    /** Sends a form that answers without a word when it worked. */
    private void quietly(RenderedForm form) throws Exception {
        assertThat(mvc.perform(form.send().session(session)).andReturn().getFlashMap().get("error")).isNull();
    }
}
