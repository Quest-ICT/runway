package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import mx.quest.runway.api.token.ApiToken;
import mx.quest.runway.api.token.ApiTokenFormat;
import mx.quest.runway.api.token.ApiTokenStore;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** The API tokens screens on both consoles: who may open them, issue, one-time view. */
@SpringBootTest
class ApiTokensScreenTest {

    private static final String PW = "Screen-Pass-7";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-token-screens");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        new SiteStore(layout, yaml).save(new Site("acme", "Acme", List.of("localhost"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        UserStore users = new UserStore(yaml);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(external.resolve("app-users.yml"), new User("app-op", "operator", hash, "Op", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-admin", "acmeadmin", hash, "A", "",
                true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        users.save(layout.siteDir("acme").resolve("users.yml"), new User("acme-op", "acmeop", hash, "O", "",
                true, false, Realm.TENANT, Set.of(Roles.OPERATOR), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SiteResolver siteResolver;
    @Autowired
    private ApiTokenStore store;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(new SiteContextFilter(siteResolver))
                .apply(springSecurity()).build();
    }

    @Test
    void theMasterSeesTheScreenWithCapabilitiesAndTheLoopbackAddress() throws Exception {
        String html = mvc.perform(get("/__app/api-tokens").session(app("root")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("Issue a token", "RESTORE_SITES", "SET_CREDENTIALS", "MANAGE_PLUGINS",
                "Installs code into the server", "http://127.0.0.1:", "/__api/v1/app");
    }

    @Test
    void issuingRedirectsWithTheTokenAndStoresOnlyItsHash() throws Exception {
        MvcResult result = mvc.perform(post("/__app/api-tokens").session(app("root")).with(csrf())
                        .param("name", "screen-issued").param("days", "30").param("preset", "site-refresh"))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/__app/api-tokens"))
                .andExpect(flash().attributeExists("issued")).andReturn();
        ApiTokensScreen.Shown shown = (ApiTokensScreen.Shown) result.getFlashMap().get("issued");
        assertThat(shown.token()).matches(ApiTokenFormat.PATTERN);

        ApiToken stored = store.all().stream().filter(t -> t.name().equals("screen-issued")).findFirst()
                .orElseThrow();
        assertThat(stored.permissions()).containsExactly("RESTORE_SITES", "VIEW_TENANCIES");
        assertThat(Files.readString(store_file())).doesNotContain(shown.token().substring(17));
    }

    @Test
    void aPlatformTokenIsOnTheNextPageOnlyAndGoneFromTheOneAfter() throws Exception {
        assertIssuedAndRotatedAreShownOnce(app("root"), "/__app/api-tokens", "seen-once", "VIEW_TENANCIES");
    }

    @Test
    void aSiteTokenIsOnTheNextPageOnlyAndGoneFromTheOneAfter() throws Exception {
        assertIssuedAndRotatedAreShownOnce(site("acmeadmin"), "/__admin/api-tokens", "seen-once-site", "EDIT_PAGES");
    }

    /** One session throughout, as in a browser: the flash travels in it, so only a second look can tell "once". */
    private void assertIssuedAndRotatedAreShownOnce(MockHttpSession session, String path, String name, String key)
            throws Exception {
        assertShownOnce(session, path, name, mvc.perform(post(path).session(session).with(csrf()).param("name", name)
                .param("permissions", key)).andExpect(redirectedUrl(path)).andReturn());
        String id = store.all().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow().id();
        assertShownOnce(session, path, name, mvc.perform(post(path + "/rotate").session(session).with(csrf())
                .param("id", id)).andExpect(redirectedUrl(path)).andReturn());
    }

    private void assertShownOnce(MockHttpSession session, String path, String name, MvcResult result)
            throws Exception {
        String token = ((ApiTokensScreen.Shown) result.getFlashMap().get("issued")).token();
        assertThat(page(session, path)).as("positive control: the page the redirect leads to shows it")
                .contains(token);
        assertThat(page(session, path)).as("a reload does not").contains(name).doesNotContain(token)
                .doesNotContain(token.substring(17));
    }

    private String page(MockHttpSession session, String path) throws Exception {
        return mvc.perform(get(path).session(session)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
    }

    @Test
    void anOrdinaryOperatorMayNotManagePlatformTokens() throws Exception {
        mvc.perform(get("/__app/api-tokens").session(app("operator"))).andExpect(status().isForbidden());
        mvc.perform(post("/__app/api-tokens").session(app("operator")).with(csrf()).param("name", "x")
                .param("permissions", "VIEW_TENANCIES")).andExpect(status().isForbidden());
    }

    @Test
    void aSiteAdminIssuesSiteTokensAndASiteOperatorMayNot() throws Exception {
        mvc.perform(get("/__admin/api-tokens").session(site("acmeop"))).andExpect(status().isForbidden());
        String html = mvc.perform(get("/__admin/api-tokens").session(site("acmeadmin")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("/__api/v1/sites/acme", "RESTORE_SITE", "EDIT_PAGES")
                .doesNotContain("RESTORE_SITES");

        mvc.perform(post("/__admin/api-tokens").session(site("acmeadmin")).with(csrf())
                        .param("name", "site-issued").param("permissions", "EDIT_PAGES"))
                .andExpect(flash().attributeExists("issued"));
        ApiToken stored = store.all().stream().filter(t -> t.name().equals("site-issued")).findFirst().orElseThrow();
        assertThat(stored.realm()).isEqualTo(Realm.TENANT);
        assertThat(stored.site()).isEqualTo("acme");
    }

    @Test
    void aKeyTheIssuerDoesNotHoldIsRefusedWithAMessage() throws Exception {
        mvc.perform(post("/__admin/api-tokens").session(site("acmeadmin")).with(csrf())
                        .param("name", "too-much").param("permissions", "RESTORE_SITES"))
                .andExpect(flash().attribute("error", "A token can hold only permissions you hold yourself."));
    }

    private Path store_file() {
        return context.getBean(StorageLayout.class).external().resolve(ApiTokenStore.FILE_NAME);
    }

    private MockHttpSession app(String username) throws Exception {
        return (MockHttpSession) mvc.perform(formLogin("/app/login").user(username).password(PW))
                .andReturn().getRequest().getSession(false);
    }

    private MockHttpSession site(String username) throws Exception {
        return (MockHttpSession) mvc.perform(formLogin("/login").user(username).password(PW))
                .andReturn().getRequest().getSession(false);
    }
}
