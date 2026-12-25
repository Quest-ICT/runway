package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;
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
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.SearchEngines;
import mx.quest.runway.site.Site;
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

/**
 * The search-engines setting in the platform console: the Sites list's badge and Edit dialog (which saves it and
 * writes the activity line), the home's card listing the hidden sites, and the restore forms' choice.
 */
@SpringBootTest
class AppSearchEnginesScreenTest {

    private static final Locale EN = Locale.ENGLISH;
    private static final String PW = "App-Search-Secret-9";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-app-search");
        new UserStore(new YamlStore()).save(external.resolve("app-users.yml"), new User("app-master", "admin",
                PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW), "Admin", "a@x", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        SiteStore sites = new SiteStore(StorageLayout.from(props), new YamlStore());
        for (String id : new String[] {"alpha", "bravo", "zulu"}) {
            sites.save(new Site(id, "Site " + id, List.of(id + ".test"), EN, List.of(EN), null, SiteStatus.ACTIVE));
        }
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SiteStore sites;
    @Autowired
    private AppActivityLog activity;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        for (String id : List.of("alpha", "bravo", "zulu")) {
            sites.save(sites.find(id).orElseThrow().withSearchEngines(id.equals("zulu") ? SearchEngines.HIDDEN
                    : SearchEngines.VISIBLE));
            sites.evict(id);
        }
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void theEditDialogSetsItAndTheListShowsIt() throws Exception {
        MockHttpSession admin = login();
        String before = page(admin, "/__app/sites");
        assertThat(before).contains("name=\"searchEngines\"");
        assertThat(count(before, "s-hidden")).as("one badge: zulu's").isEqualTo(1);

        mvc.perform(post("/__app/sites/alpha/edit").session(admin).with(csrf())
                        .param("name", "Site alpha").param("defaultLocale", "en").param("locales", "en")
                        .param("searchEngines", "hidden"))
                .andExpect(status().is3xxRedirection()).andExpect(flash().attributeExists("flash"));
        sites.evict("alpha");
        assertThat(sites.find("alpha").orElseThrow().searchEngines()).isEqualTo(SearchEngines.HIDDEN);
        assertThat(activity.tail(20)).anyMatch(line -> line.contains("site.search-engines-changed")
                && line.contains("alpha (hidden)"));
        assertThat(count(page(admin, "/__app/sites"), "s-hidden")).isEqualTo(2);

        // An edit without the field (an older form) keeps it.
        mvc.perform(post("/__app/sites/alpha/edit").session(admin).with(csrf())
                .param("name", "Site alpha").param("defaultLocale", "en").param("locales", "en"));
        sites.evict("alpha");
        assertThat(sites.find("alpha").orElseThrow().searchEngines()).isEqualTo(SearchEngines.HIDDEN);

        // The list now opens the dialog with the setting it had; and a dialog opened before someone hid the site
        // (it says "visible" and was "visible") renames without showing it again.
        assertThat(page(admin, "/__app/sites")).contains("name=\"searchEnginesWas\" value=\"hidden\"");
        mvc.perform(post("/__app/sites/alpha/edit").session(admin).with(csrf())
                .param("name", "Alpha renamed").param("defaultLocale", "en").param("locales", "en")
                .param("searchEngines", "visible").param("searchEnginesWas", "visible"))
                .andExpect(flash().attributeExists("flash"));
        sites.evict("alpha");
        assertThat(sites.find("alpha").orElseThrow().name()).isEqualTo("Alpha renamed");
        assertThat(sites.find("alpha").orElseThrow().searchEngines()).isEqualTo(SearchEngines.HIDDEN);
        // A choice the person changed applies.
        mvc.perform(post("/__app/sites/alpha/edit").session(admin).with(csrf())
                .param("name", "Site alpha").param("defaultLocale", "en").param("locales", "en")
                .param("searchEngines", "visible").param("searchEnginesWas", "hidden"));
        sites.evict("alpha");
        assertThat(sites.find("alpha").orElseThrow().searchEngines()).isEqualTo(SearchEngines.VISIBLE);
    }

    @Test
    void anUnknownValueIsRefusedAndNothingIsSaved() throws Exception {
        mvc.perform(post("/__app/sites/bravo/edit").session(login()).with(csrf())
                        .param("name", "Renamed").param("defaultLocale", "en").param("locales", "en")
                        .param("searchEngines", "sometimes"))
                .andExpect(flash().attributeExists("error"));
        sites.evict("bravo");
        Site bravo = sites.find("bravo").orElseThrow();
        assertThat(bravo.searchEngines()).isEqualTo(SearchEngines.VISIBLE);
        assertThat(bravo.name()).as("not even the name is saved").isEqualTo("Site bravo");
    }

    @Test
    void theHomeListsTheHiddenSites() throws Exception {
        String home = page(login(), "/__app");
        assertThat(home).contains("Hidden from search engines", ">1<", ">zulu<")
                .doesNotContain(">alpha<", "Search engines may index every site.");
    }

    @Test
    void withNoHiddenSiteTheCardSaysSo() throws Exception {
        sites.save(sites.find("zulu").orElseThrow().withSearchEngines(SearchEngines.VISIBLE));
        String home = page(login(), "/__app");
        assertThat(home).contains("id=\"home-link-search\"", "Hidden from search engines",
                "id=\"home-count-hidden\">0<", "Search engines may index every site.")
                .doesNotContain("id=\"home-hidden-list\"", ">zulu<");
    }

    @Test
    void theRestoreFormsOfferTheChoice() throws Exception {
        String backups = page(login(), "/__app/backups");
        assertThat(backups).contains("name=\"searchEngines\"", "value=\"from-backup\" selected");
    }

    private static int count(String html, String needle) {
        return html.split(needle, -1).length - 1;
    }

    private String page(MockHttpSession session, String path) throws Exception {
        return mvc.perform(get(path).session(session)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
    }

    private MockHttpSession login() throws Exception {
        MvcResult result = mvc.perform(formLogin("/app/login").user("admin").password(PW)).andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }
}
