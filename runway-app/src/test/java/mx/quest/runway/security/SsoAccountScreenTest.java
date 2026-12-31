package mx.quest.runway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import mx.quest.runway.console.RenderedForm;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteContextFilter;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoSecrets;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettings.Provider;
import mx.quest.runway.sso.SsoSettings.Use;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.sso.SsoTestPeople;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;

/** The sign-in providers card and the profile form of the Account screen, on both consoles, its forms posted as rendered. */
@SpringBootTest
class SsoAccountScreenTest {

    private static final String PASSWORD = "Sup3r-Secret-9";
    private static final String USED = "https://used.example.com";
    private static final String OTHER = "https://other.example.com";
    private static final String GONE = "https://gone.example.com";
    private static Path external;
    private static StorageLayout layout;
    private static String hash;

    enum Console {
        PLATFORM(SsoSettings.PLATFORM, AppSecurityConfig.APP_SECURITY_CONTEXT_KEY, "/app/login", "/__app/account",
                Realm.APPLICATION, Roles.SYSTEM_ADMIN),
        SITE("acme", TenantSecurityConfig.SITE_SECURITY_CONTEXT_KEY + "::acme", "/login", "/__admin/account", Realm.TENANT, Roles.ADMIN);

        final String id;
        final String contextKey;
        final String login;
        final String page;
        final Realm realm;
        final String role;

        Console(String id, String contextKey, String login, String page, Realm realm, String role) {
            this.id = id;
            this.contextKey = contextKey;
            this.login = login;
            this.page = page;
            this.realm = realm;
            this.role = role;
        }

        AccountRef account() {
            return new AccountRef(this == PLATFORM ? null : id, "me");
        }
    }

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-sso-account");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        layout = StorageLayout.from(props);
        new SiteStore(layout, new YamlStore()).save(new Site("acme", "Acme", List.of("localhost"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PASSWORD);
        new UserStore(new YamlStore()).save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root",
                "", true, true, Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.security.secret-key", () -> "a long platform key for the tests");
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
        for (Path folder : List.of(external, layout.siteDir("acme"))) {
            Files.deleteIfExists(folder.resolve(SsoLinkStore.FILE));
        }
        Files.deleteIfExists(external.resolve(SsoSettingsStore.FILE));
        providers(false);
    }

    /** USED and OTHER are used on both consoles; USED makes them refuse passwords when {@code required}. */
    private void providers(boolean required) {
        List<Provider> all = new ArrayList<>();
        for (String issuer : List.of(USED, OTHER)) {
            String id = issuer.equals(USED) ? "used" : "other";
            all.add(new Provider(id, id, issuer, "c", secrets.sealClientSecret(id, "s"), true, false,
                    List.of(new Use(SsoSettings.PLATFORM, true, required && issuer.equals(USED), null, false),
                            new Use("acme", true, required && issuer.equals(USED), null, false))));
        }
        settings.change(now -> new SsoSettings(all));
    }

    private User me(Console console, String passwordHash) {
        User me = new User("me", "me", passwordHash, "Me", "me@example.com", true, false, console.realm,
                Set.of(console.role), List.of());
        if (console == Console.PLATFORM) {
            appUsers.save(me);
        } else {
            siteUsers.save("acme", me);
        }
        return me;
    }

    private User stored(Console console) {
        return (console == Console.PLATFORM ? appUsers.findByPrincipalId("me") : siteUsers.findByPrincipalId("acme", "me"))
                .orElseThrow();
    }

    private String link(Console console, String issuer) {
        return links.add(console.account(), console.realm, SsoTestPeople.person(issuer, "me"), false,
                System.currentTimeMillis()).orElseThrow().id();
    }

    /** Signs {@code user} in, through the link with that id or, for {@code null}, with a password. */
    private void signIn(Console console, User user, String linkId) {
        RunwayUserDetails person = new RunwayUserDetails(user, "", linkId == null ? null : new SsoSession("used", linkId,
                System.currentTimeMillis() + SsoSession.LONGEST.toMillis()));
        session.setAttribute(console.contextKey, new SecurityContextImpl(
                UsernamePasswordAuthenticationToken.authenticated(person, null, person.getAuthorities())));
    }

    private Document page(String address) throws Exception {
        MvcResult answer = mvc.perform(get(address).session(session)).andReturn();
        assertThat(answer.getResponse().getStatus()).as(address).isEqualTo(200);
        return Jsoup.parse(answer.getResponse().getContentAsString());
    }

    private MvcResult send(RenderedForm form) throws Exception {
        return mvc.perform(form.send().session(session)).andReturn();
    }

    private MvcResult unlink(Console console, String linkId) throws Exception {
        return send(RenderedForm.of(page(console.page), "form:has(input[name=link][value=" + linkId + "])"));
    }

    private List<String> linked(Console console) {
        return links.of(console.account(), console.realm).stream().map(SsoLinkStore.Link::id).toList();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void theLastWayInStaysAlsoForWhoHasAPasswordThatIsNotTaken(Console console) throws Exception {
        providers(true);
        String used = link(console, USED);
        String dead = link(console, GONE);
        signIn(console, me(console, hash), used);
        assertThat((String) unlink(console, used).getFlashMap().get("error")).startsWith("Nothing else would let you in");
        assertThat(linked(console)).containsExactly(used, dead);
        assertThat(unlink(console, dead).getFlashMap().get("flash")).as("a link nobody can use goes").isNotNull();
        String other = link(console, OTHER);
        assertThat(unlink(console, other).getFlashMap().get("flash")).isNotNull();
        providers(false); // the password is taken again
        assertThat(unlink(console, used).getResponse().getRedirectedUrl()).isEqualTo(console.login + "?logout");
        assertThat(linked(console)).isEmpty();
    }

    /** A site superadmin's links are one set: unlinking on a site that takes the password must not close another one. */
    @Test
    void aSuperadminDoesNotUnlinkTheOnlyWayInToAnotherOfTheirSites() throws Exception {
        for (String id : List.of("rosas", "others")) {
            new SiteStore(layout, new YamlStore()).save(new Site(id, "Site " + id, List.of(id + ".test"), Locale.ENGLISH,
                    List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        }
        settings.change(now -> new SsoSettings(List.of(new Provider("used", "used", USED, "c",
                secrets.sealClientSecret("used", "s"), true, false, List.of(new Use("rosas", true, true, null, false),
                        new Use("others", true, true, null, false), new Use("deleted", true, true, null, false))))));
        AccountRef account = AccountRef.platform("rosa");
        try {
            for (List<String> sites : List.of(List.of("acme", "rosas"), List.of("*"), List.of("acme", "deleted"),
                    List.of("acme"))) {
                User rosa = new User("rosa", "rosa", hash, "Rosa", "", true, true, Realm.TENANT, Set.of(Roles.SUPERADMIN),
                        sites);
                new UserStore(new YamlStore()).save(external.resolve("site-users.yml"), rosa);
                String link = links.add(account, Realm.TENANT, SsoTestPeople.person(USED, "rosa"), false,
                        System.currentTimeMillis()).orElseThrow().id();
                signIn(Console.SITE, rosa, null);
                MvcResult answer = unlink(Console.SITE, link);
                if (sites.contains("rosas") || sites.contains("*")) {
                    assertThat((String) answer.getFlashMap().get("error")).as(sites.toString())
                            .startsWith("You could not sign in to Site ").contains("any more");
                    assertThat(links.of(account, Realm.TENANT)).hasSize(1);
                    links.remove(account, Realm.TENANT, link);
                } else {
                    assertThat(answer.getFlashMap().get("flash")).as(sites.toString()).isNotNull();
                    assertThat(links.of(account, Realm.TENANT)).isEmpty();
                }
            }
        } finally {
            Files.deleteIfExists(external.resolve("site-users.yml"));
        }
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void withoutAPasswordALinkThatIsNotInUseIsNoWayIn(Console console) throws Exception {
        String used = link(console, USED);
        link(console, GONE);
        signIn(console, me(console, ""), used);
        assertThat(unlink(console, used).getFlashMap().get("error")).isNotNull();
        assertThat(linked(console)).hasSize(2);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void unlinkingTheSessionsOwnLinkSaysThatItEndsAndLeadsToTheSignInPage(Console console) throws Exception {
        String used = link(console, USED);
        String other = link(console, OTHER);
        signIn(console, me(console, hash), used);
        assertThat(page(console.page).select("form:has(input[value=" + used + "]) button").attr("data-confirm"))
                .contains("this session ends");
        assertThat(page(console.page).select("form:has(input[value=" + other + "]) button").attr("data-confirm"))
                .doesNotContain("this session ends");
        assertThat(unlink(console, other).getResponse().getRedirectedUrl()).isEqualTo(console.page + "#sso");
        assertThat(unlink(console, used).getResponse().getRedirectedUrl()).isEqualTo(console.login + "?logout");
        assertThat(page(console.login + "?logout").getElementById("lg-logout")).isNotNull();
        assertThat(mvc.perform(get(console.page).session(session)).andReturn().getResponse().getStatus()).isEqualTo(302);
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void withoutAPasswordTheNameIsSavedAndTheAddressIsNotOfferedForChange(Console console) throws Exception {
        signIn(console, me(console, ""), link(console, USED));
        Document page = page(console.page);
        assertThat(page.getElementById("ac-email").hasAttr("readonly")).isTrue();
        assertThat(page.getElementById("ac-email-hint").text()).contains("administrator");
        assertThat(send(RenderedForm.of(page, "#ac-profile-form").type("displayName", "New name")).getFlashMap()
                .get("flash")).isNotNull();
        assertThat(stored(console).displayName()).isEqualTo("New name");
        assertThat((String) send(RenderedForm.of(page, "#ac-profile-form").type("recoveryEmail", "x@example.com"))
                .getFlashMap().get("error")).contains("an administrator changes this for you").doesNotContain("15 minutes");
        assertThat(stored(console).recoveryEmail()).isEqualTo("me@example.com");
    }

    @Test
    void withAPasswordTheAddressCanBeChanged() throws Exception {
        signIn(Console.SITE, me(Console.SITE, hash), null);
        assertThat(page("/__admin/account").getElementById("ac-email").hasAttr("readonly")).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void linksThatCannotBeReadAreSaidAsSuchAndNothingIsOffered(Console console) throws Exception {
        signIn(console, me(console, hash), null);
        assertThat(page(console.page).getElementById("ac-sso-form")).isNotNull();
        String link = link(console, USED);
        RenderedForm unlink = RenderedForm.of(page(console.page), "form:has(input[name=link])");
        assertThat(unlink.value("link")).isEqualTo(link);
        Files.writeString((console == Console.PLATFORM ? external : layout.siteDir("acme")).resolve(SsoLinkStore.FILE),
                "links: {{{ damaged");
        Document page = page(console.page);
        assertThat(page.getElementById("ac-sso-problem").text()).startsWith("The stored links to sign-in providers");
        assertThat(page.getElementById("ac-sso-form")).isNull();
        assertThat((String) send(unlink).getFlashMap().get("error")).startsWith("The stored links to sign-in providers");
    }

    @ParameterizedTest
    @EnumSource(Console.class)
    void anAddressAloneDoesNotSayThatAnAccountWasLinked(Console console) throws Exception {
        signIn(console, me(console, hash), null);
        assertThat(page(console.page + "?sso-linked=").getElementById("ac-sso-linked")).isNull();
        links.add(console.account(), console.realm, SsoTestPeople.person(USED, "me"), false,
                System.currentTimeMillis() - 3_600_000);
        assertThat(page(console.page + "?sso-linked=").getElementById("ac-sso-linked")).isNull();
        link(console, OTHER);
        assertThat(page(console.page + "?sso-linked=").getElementById("ac-sso-linked")).isNotNull();
    }
}
