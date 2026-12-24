package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.SearchEngines;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * The search-engines switch in the site console: the Site config form shows and saves it (needs {@code
 * CONFIGURE_SITE}, refuses an unknown value, writes the audit line), the home's card and the top bar's badge show a
 * hidden site, and a site manager's restore form offers the choice.
 */
@SpringBootTest
class SiteSearchEnginesScreenTest {

    private static final String PW = "Search-Screen-9";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-search-screen");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        new SiteStore(layout, yaml).save(new Site("acme", "Acme", List.of("localhost"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        UserStore users = new UserStore(yaml);
        Path acmeUsers = layout.siteDir("acme").resolve("users.yml");
        users.save(acmeUsers, new User("acme-admin", "admin", hash, "Admin", "", true, false, Realm.TENANT,
                Set.of(Roles.ADMIN), List.of()));
        users.save(acmeUsers, new User("acme-op", "op", hash, "Op", "", true, false, Realm.TENANT,
                Set.of(Roles.OPERATOR), List.of()));
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true,
                true, Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SiteResolver siteResolver;
    @Autowired
    private SiteStore sites;
    @MockitoSpyBean
    private SiteLogService siteLog;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        sites.save(sites.find("acme").orElseThrow().withSearchEngines(SearchEngines.VISIBLE));
        sites.evict("acme");
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(new SiteContextFilter(siteResolver))
                .apply(springSecurity()).build();
    }

    @Test
    void theFormShowsTheSettingAndSavesIt() throws Exception {
        MockHttpSession admin = session("admin");
        String form = page(admin, "/__admin/config");
        assertThat(form).contains("action=\"/__admin/config/search-engines\"", "name=\"searchEngines\"",
                "value=\"visible\" id=\"cfg-search-visible\" checked");

        mvc.perform(post("/__admin/config/search-engines").session(admin).with(csrf())
                        .param("searchEngines", "hidden"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attribute("flash",
                        "Saved: search engines are asked not to index this site. It applies from the next request."));
        assertThat(setting()).isEqualTo(SearchEngines.HIDDEN);
        verify(siteLog).auditNow(eq("acme"), eq("admin"), eq("site.search-engines-changed"), contains("hidden"));
        assertThat(page(admin, "/__admin/config")).contains("value=\"hidden\" id=\"cfg-search-hidden\" checked");
    }

    @Test
    void anUnknownValueIsRefusedAndNothingChanges() throws Exception {
        mvc.perform(post("/__admin/config/search-engines").session(session("admin")).with(csrf())
                        .param("searchEngines", "invisible"))
                .andExpect(flash().attributeExists("error"));
        assertThat(setting()).isEqualTo(SearchEngines.VISIBLE);
    }

    @Test
    void itNeedsConfigureSite() throws Exception {
        mvc.perform(post("/__admin/config/search-engines").session(session("op")).with(csrf())
                        .param("searchEngines", "hidden"))
                .andExpect(status().isForbidden());
        assertThat(setting()).isEqualTo(SearchEngines.VISIBLE);
    }

    @Test
    void theHomeAndTheTopBarShowAHiddenSite() throws Exception {
        MockHttpSession admin = session("admin");
        String visible = page(admin, "/__admin");
        assertThat(visible).contains("id=\"home-search-state\">Visible<", "Search engines may index this site.")
                .doesNotContain("id=\"tb-search-hidden\"");

        sites.save(sites.find("acme").orElseThrow().withSearchEngines(SearchEngines.HIDDEN));
        sites.evict("acme");
        String hidden = page(admin, "/__admin");
        assertThat(hidden).contains("Hidden<", "Search engines are asked not to index this site.",
                "id=\"tb-search-hidden\"", "hidden from search engines");
        assertThat(page(admin, "/__admin/pages")).as("the badge is on every screen")
                .contains("id=\"tb-search-hidden\"");
    }

    @Test
    void theRestoreFormsOfferTheChoice() throws Exception {
        String backups = page(session("admin"), "/__admin/backups");
        assertThat(backups).contains("name=\"searchEngines\"", "value=\"from-backup\" selected", "value=\"keep\"");
    }

    private SearchEngines setting() {
        sites.evict("acme");
        return sites.find("acme").orElseThrow().searchEngines();
    }

    private String page(MockHttpSession session, String path) throws Exception {
        return mvc.perform(get(path).session(session)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
    }

    private MockHttpSession session(String username) throws Exception {
        MvcResult result = mvc.perform(formLogin("/login").user(username).password(PW)).andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }
}
