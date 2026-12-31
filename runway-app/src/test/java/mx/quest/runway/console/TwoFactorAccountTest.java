package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** A person's own second factor, through the rendered Account screen of both consoles. */
@SpringBootTest
class TwoFactorAccountTest {

    private static final String PASSWORD = "Sup3r-Secret-9";
    private static Path external;
    private static StorageLayout layout;

    enum Console {
        PLATFORM("/app/login", "/__app", AccountRef.platform("app-master")),
        SITE("/login", "/__admin", AccountRef.siteUser("acme", "acme-admin")),
        SUPERADMIN("/login", "/__admin", AccountRef.platform("site-master"));

        final String login;
        final String home;
        final AccountRef account;

        Console(String login, String home, AccountRef account) {
            this.login = login;
            this.home = home;
            this.account = account;
        }

        String user() {
            return this == SUPERADMIN ? "boss" : "admin";
        }
    }

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-2f-account");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        layout = StorageLayout.from(props);
        new SiteStore(layout, new YamlStore()).save(new Site("acme", "Acme", List.of("localhost"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PASSWORD);
        UserStore users = new UserStore(new YamlStore());
        users.save(external.resolve("app-users.yml"), new User("app-master", "admin", hash, "Admin", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(external.resolve("site-users.yml"), new User("site-master", "boss", hash, "Boss", "", true, true,
                Realm.TENANT, Set.of(Roles.SUPERADMIN), List.of("acme")));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-admin", "admin", hash, "Admin", "", true,
                false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.security.secret-key", () -> "a long platform key for the tests");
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

    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(new SiteContextFilter(siteResolver))
                .apply(springSecurity()).build();
        Files.deleteIfExists(external.resolve(TwoFactorStore.FILE));
        Files.deleteIfExists(layout.siteDir("acme").resolve(TwoFactorStore.FILE));
        settings.changePlatform(s -> SignInSettings.NONE);
    }

    private MockHttpSession signIn(Console console) throws Exception {
        MockHttpSession session = new MockHttpSession();
        MockHttpServletResponse answer = send(session, console.login, "username", console.user(), "password", PASSWORD);
        assertThat(answer.getRedirectedUrl()).isEqualTo(console.home);
        return session;
    }

    private MockHttpServletResponse send(MockHttpSession session, String path, String... fields) throws Exception {
        var request = post(path).session(session).with(csrf());
        for (int i = 0; i < fields.length; i += 2) {
            request.param(fields[i], fields[i + 1]);
        }
        return mvc.perform(request).andReturn().getResponse();
    }

    private String page(MockHttpSession session, Console console) throws Exception {
        MockHttpServletResponse answer =
                mvc.perform(get(console.home + "/account").session(session)).andReturn().getResponse();
        return answer.getStatus() == 200 ? answer.getContentAsString() : null;
    }

    private static String secretOn(String page) {
        Matcher secret = Pattern.compile("id=\"ac-2f-secret\"[^>]*>([A-Z2-7]{32})<").matcher(page);
        assertThat(secret.find()).as("the secret is shown").isTrue();
        return secret.group(1);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void aPersonTurnsItOnAndOffWithPasswordAndCode(Console console) throws Exception {
        MockHttpSession elsewhere = signIn(console);
        MockHttpSession session = signIn(console);
        String base = console.home + "/account/two-factor/";
        assertThat(page(session, console)).contains("id=\"ac-2f-start\"").doesNotContain("id=\"ac-2f-setup\"", "ac-2f-active");

        send(session, base + "start");
        String setup = page(session, console);
        assertThat(setup).contains("<svg", "action=\"" + base + "on\"");
        String secret = secretOn(setup);
        assertThat(secretOn(page(session, console))).as("a reload keeps the secret").isEqualTo(secret);
        assertThat(java.util.Collections.list(session.getAttributeNames()).stream()
                .map(n -> String.valueOf(session.getAttribute(n)))).noneMatch(v -> v.contains(secret));

        send(session, base + "on", "currentPassword", "wrong", "code", TwoFactorTestCodes.current(secret));
        send(session, base + "on", "currentPassword", PASSWORD, "code", TwoFactorTestCodes.wrong(secret));
        assertThat(twoFactor.status(console.account)).isEmpty();
        send(session, base + "on", "currentPassword", PASSWORD, "code", TwoFactorTestCodes.current(secret));
        assertThat(twoFactor.status(console.account)).isPresent();

        assertThat(page(elsewhere, console)).as("another session is signed out").isNull();
        String on = page(session, console);
        Matcher shown = Pattern.compile("<code[^>]*>([A-Z2-7]{4}(?:-[A-Z2-7]{4}){3})</code>").matcher(on);
        assertThat(shown.results().count()).isEqualTo(10);
        assertThat(on).contains("id=\"ac-2f-active\"").doesNotContain("id=\"ac-2f-off\"", secret);
        assertThat(page(session, console)).as("shown once").doesNotContain("id=\"ac-2f-new\"");

        TwoFactorTestCodes.forgetUsedCodes(store, console.account);
        send(session, base + "off", "currentPassword", "wrong", "code", TwoFactorTestCodes.current(secret));
        send(session, base + "off", "currentPassword", PASSWORD, "code", TwoFactorTestCodes.wrong(secret));
        assertThat(twoFactor.status(console.account)).isPresent();
        settings.changePlatform(s -> new SignInSettings(true, null, true));
        send(session, base + "off", "currentPassword", PASSWORD, "code", TwoFactorTestCodes.current(secret));
        assertThat(twoFactor.status(console.account)).as("required here").isPresent();
        assertThat(page(session, console)).contains("ac-2f-required").doesNotContain("id=\"ac-2f-off-form\"");
        settings.changePlatform(s -> SignInSettings.NONE);
        send(session, base + "off", "currentPassword", PASSWORD, "code", TwoFactorTestCodes.current(secret));
        assertThat(twoFactor.status(console.account)).isEmpty();
        assertThat(page(session, console)).as("this session stays").contains("id=\"ac-2f-start\"");
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void removingItEndsTheSessionsMadeUnderIt(Console console) throws Exception {
        MockHttpSession session = signIn(console);
        String base = console.home + "/account/two-factor/";
        send(session, base + "start");
        String secret = secretOn(page(session, console));
        send(session, base + "on", "currentPassword", PASSWORD, "code", TwoFactorTestCodes.current(secret));
        assertThat(page(session, console)).isNotNull();
        twoFactor.remove(console.account);
        assertThat(page(session, console)).isNull();
    }

    /** The only way to a new phone where the console requires a second factor. */
    @ParameterizedTest
    @EnumSource(Console.class)
    void aPersonMovesToAnotherPhoneAlsoWhereItIsRequired(Console console) throws Exception {
        MockHttpSession session = signIn(console);
        String base = console.home + "/account/two-factor/";
        send(session, base + "start");
        String old = secretOn(page(session, console));
        send(session, base + "on", "currentPassword", PASSWORD, "code", TwoFactorTestCodes.current(old));
        String recovery = twoFactor.newRecoveryCodes(console.account).orElseThrow().get(0);
        settings.changePlatform(s -> new SignInSettings(true, null, true));

        send(session, base + "move", "currentPassword", PASSWORD, "code", TwoFactorTestCodes.wrong(old));
        assertThat(page(session, console)).doesNotContain("<svg");
        send(session, base + "move", "currentPassword", PASSWORD, "code", recovery);
        String next = secretOn(page(session, console));
        assertThat(next).isNotEqualTo(old);
        String before = twoFactor.enrolmentId(console.account);
        send(session, base + "on", "currentPassword", PASSWORD, "code", TwoFactorTestCodes.current(next));
        assertThat(twoFactor.enrolmentId(console.account)).isNotEmpty().isNotEqualTo(before);
        assertThat(page(session, console)).as("this session stays, and shows the new codes").contains("id=\"ac-2f-new\"",
                "id=\"ac-2f-active\"");
        TwoFactorTestCodes.forgetUsedCodes(store, console.account);
        assertThat(twoFactor.verify(console.account, TwoFactorTestCodes.current(next)).result().ok()).isTrue();
    }
}
