package mx.quest.runway.console;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.YamlStore;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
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

/** The Sites screen: render, create (site + provisioned superadmin), suspend, and the master/wildcard gate. */
@SpringBootTest
class SitesScreenTest {

    private static final String PASSWORD = "Sites-Screen-Secret-9";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-fc");
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PASSWORD);
        UserStore users = new UserStore(new YamlStore());
        Path file = external.resolve("app-users.yml");
        users.save(file, new User("app-master", "admin", hash, "Admin", "a@x", true, true, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(file, new User("op-user", "operator", hash, "Operator", "o@x", true, false, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_OPERATOR), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SiteStore siteStore;
    @Autowired
    private TenantMasterStore masters;
    @Autowired
    private mx.quest.runway.page.PageStore pages;
    @Autowired
    private mx.quest.runway.platform.ScriptHostService scripts;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private MockHttpSession sessionFor(String username) throws Exception {
        MvcResult result = mvc.perform(formLogin("/app/login").user(username).password(PASSWORD)).andReturn();
        return (MockHttpSession) result.getRequest().getSession(false);
    }

    @Test
    void theScreenRendersTheCreateFormAndList() throws Exception {
        mvc.perform(get("/__app/sites").session(sessionFor("admin")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("/__app/sites/create")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("data-listing-table=\"runway.app.sites\"")));
    }

    @Test
    void creatingASiteProvisionsItAndItsSuperadmin() throws Exception {
        mvc.perform(post("/__app/sites/create").session(sessionFor("admin")).with(csrf())
                        .param("siteId", "acme").param("name", "Acme").param("hosts", "acme.test")
                        .param("defaultLocale", "en").param("locales", "es")
                        .param("masterUsername", "acme-boss").param("masterPassword", "Tenant-Boss-9")
                        .param("masterEmail", "boss@acme.test"))
                .andExpect(status().is3xxRedirection());

        assertTrue(siteStore.find("acme").filter(s -> s.active()).isPresent(), "the site was created and active");
        assertTrue(masters.findByUsername("acme-boss").filter(m -> m.master() && m.assignedTo("acme")).isPresent(),
                "its tenant superadmin was provisioned and assigned to the tenancy");
        // The starter presentation is seeded (TenantSeeder on the CREATED event): a published home page exists,
        // so the new site renders at / immediately and born-from-master is available.
        assertTrue(pages.find("acme", "index").filter(mx.quest.runway.page.Page::published).isPresent(),
                "a published starter home page was seeded into the new tenant");
    }

    @Test
    void editHostsSetsTheConsoleAddressAndAnOlderFormKeepsIt() throws Exception {
        MockHttpSession master = sessionFor("admin");
        mvc.perform(post("/__app/sites/create").session(master).with(csrf())
                .param("siteId", "conso").param("name", "Conso").param("hosts", "conso.test").param("defaultLocale", "en")
                .param("masterUsername", "conso-boss").param("masterPassword", "Tenant-Boss-9"))
                .andExpect(status().is3xxRedirection());
        mvc.perform(post("/__app/sites/conso/hosts").session(master).with(csrf()).param("hosts", "conso.test")
                .param("baseUrl", "").param("consoleUrl", "https://admin.conso.test")).andExpect(status().is3xxRedirection());
        assertTrue("https://admin.conso.test".equals(siteStore.find("conso").orElseThrow().consoleUrl()));
        mvc.perform(get("/__app/sites").session(master))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Console: https://admin.conso.test")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("value=\"https://admin.conso.test\"")));
        mvc.perform(post("/__app/sites/conso/hosts").session(master).with(csrf()).param("hosts", "conso.test"));
        assertTrue(siteStore.find("conso").orElseThrow().separateConsole(), "a form without the field keeps it");
        mvc.perform(post("/__app/sites/conso/hosts").session(master).with(csrf()).param("hosts", "conso.test")
                .param("consoleUrl", ""));
        assertTrue(!siteStore.find("conso").orElseThrow().separateConsole(), "blank puts it back on the public hosts");
    }

    private String saveHosts(MockHttpSession who, String lang, String site, String... fields) throws Exception {
        var call = post("/__app/sites/" + site + "/hosts").session(who).with(csrf())
                .cookie(new jakarta.servlet.http.Cookie("runway-op-lang", lang));
        for (int i = 0; i < fields.length; i += 2) {
            call.param(fields[i], fields[i + 1]);
        }
        var flash = mvc.perform(call).andExpect(status().is3xxRedirection()).andReturn().getFlashMap();
        return String.valueOf(flash.get("error") == null ? flash.get("flash") : flash.get("error"));
    }

    /** What the operator must do next is said when the address changes, and a refusal in the operator's language. */
    @Test
    void aChangeOfTheConsoleAddressSaysWhatComesNextAndARefusalWhy() throws Exception {
        MockHttpSession master = sessionFor("admin");
        for (String id : List.of("says", "other")) {
            mvc.perform(post("/__app/sites/create").session(master).with(csrf())
                    .param("siteId", id).param("name", id).param("hosts", id + ".test").param("defaultLocale", "en")
                    .param("masterUsername", id + "-boss").param("masterPassword", "Tenant-Boss-9"))
                    .andExpect(status().is3xxRedirection());
        }
        String[][] refusals = {{"https://says.test", "says.test", "páginas públicas"},
                {"https://other.test", "other.test", "otro sitio"}, {"https://admin.says.test/x", "optional port", "puerto"},
                {"admin", "optional port", "puerto"}};
        for (String[] refusal : refusals) {
            assertTrue(saveHosts(master, "en", "says", "hosts", "says.test", "consoleUrl", refusal[0])
                    .contains(refusal[1]), refusal[0]);
            String spanish = saveHosts(master, "es", "says", "hosts", "says.test", "consoleUrl", refusal[0]);
            assertTrue(spanish.startsWith("La dirección de la consola") && spanish.contains(refusal[2]), spanish);
        }
        assertTrue(saveHosts(master, "en", "says", "hosts", "says.test").equals("Updated hosts for 'says'."));
        String set = saveHosts(master, "en", "says", "hosts", "says.test", "consoleUrl", "https://admin.says.test");
        assertTrue(set.contains("now sign in at https://admin.says.test") && !set.contains("old address, "), set);
        String gone = saveHosts(master, "en", "says", "hosts", "says.test", "consoleUrl", "");
        assertTrue(gone.contains("The old address, https://admin.says.test") && gone.contains("site's managers"), gone);
    }

    /** The dialog and the list for script hosts, with the names the page really sends. */
    @Test
    void scriptHostsAreAddedAssignedAndTakenBack() throws Exception {
        MockHttpSession master = sessionFor("admin");
        for (String id : List.of("scripted", "bare")) {
            mvc.perform(post("/__app/sites/create").session(master).with(csrf())
                    .param("siteId", id).param("name", id).param("hosts", id + ".test").param("defaultLocale", "en")
                    .param("masterUsername", id + "-boss").param("masterPassword", "Tenant-Boss-9"))
                    .andExpect(status().is3xxRedirection());
        }
        saveHosts(master, "en", "scripted", "hosts", "scripted.test", "consoleUrl", "https://admin.scripted.test");

        Element add = screen(master, "/__app/embed-hosts").getElementById("sh-form");
        for (String field : List.of("id", "label", "source", "directives")) {
            assertTrue(!add.select("[name=" + field + "]").isEmpty(), "the form has " + field);
        }
        mvc.perform(post(add.attr("action")).session(master).with(csrf()).param("id", "tag").param("label", "Tag")
                .param("source", "https://tag.example.com").param("directives", "connect-src"))
                .andExpect(flash().attributeExists("flash"));
        assertTrue(scripts.list().get(0).alsoDirectives().contains("connect-src"));

        Document sites = screen(master, "/__app/sites");
        Element dialog = sites.selectFirst("form[action=/__app/sites/scripted/script-hosts]");
        Element box = dialog.selectFirst("input[type=checkbox][value=tag]");
        assertTrue(!box.hasAttr("checked") && !dialog.selectFirst("[type=submit]").hasAttr("disabled"));
        Element needs = sites.selectFirst("form[action=/__app/sites/bare/script-hosts]");
        assertTrue(needs.selectFirst("[type=submit]").hasAttr("disabled") && needs.text().contains("console address"));

        mvc.perform(post("/__app/sites/bare/script-hosts").session(master).with(csrf()).param(box.attr("name"), "tag"))
                .andExpect(flash().attribute("error", org.hamcrest.Matchers.containsString("console address of its own")));
        mvc.perform(post(dialog.attr("action")).session(sessionFor("operator")).with(csrf())
                .param(box.attr("name"), "tag")).andExpect(status().isForbidden());
        assertTrue(scripts.sites().isEmpty());
        mvc.perform(post(dialog.attr("action")).session(master).with(csrf()).param(box.attr("name"), "tag"))
                .andExpect(flash().attributeExists("flash"));
        assertTrue(scripts.sites().equals(List.of("scripted")));
        assertTrue(screen(master, "/__app/sites").selectFirst("form[action=/__app/sites/scripted/script-hosts] "
                + "input[value=tag]").hasAttr("checked"), "the dialog shows what is assigned");

        mvc.perform(post(dialog.attr("action")).session(master).with(csrf())).andExpect(flash().attributeExists("flash"));
        assertTrue(scripts.sites().isEmpty(), "nothing ticked takes them away");
        Element remove = screen(master, "/__app/embed-hosts").selectFirst("form.sh-remove-form");
        mvc.perform(post(remove.attr("action")).session(master).with(csrf()).param("id",
                remove.selectFirst("[name=id]").val())).andExpect(flash().attributeExists("flash"));
        assertTrue(scripts.list().isEmpty());
        mvc.perform(post("/__app/script-hosts").session(sessionFor("operator")).with(csrf()).param("id", "x")
                .param("label", "X").param("source", "https://x.example.com")).andExpect(status().isForbidden());
    }

    private Document screen(MockHttpSession who, String path) throws Exception {
        return Jsoup.parse(mvc.perform(get(path).session(who)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString());
    }

    @Test
    void suspendTogglesTheStatus() throws Exception {
        MockHttpSession master = sessionFor("admin");
        mvc.perform(post("/__app/sites/create").session(master).with(csrf())
                .param("siteId", "beta").param("name", "Beta").param("defaultLocale", "en")
                .param("masterUsername", "beta-boss").param("masterPassword", "Tenant-Boss-9"))
                .andExpect(status().is3xxRedirection());
        mvc.perform(post("/__app/sites/beta/suspend").session(master).with(csrf())).andExpect(status().is3xxRedirection());
        assertTrue(siteStore.find("beta").filter(s -> s.suspended()).isPresent(), "the site is suspended");
    }

    @Test
    void aDuplicateSuperadminUsernameBlocksTheSecondSite() throws Exception {
        MockHttpSession master = sessionFor("admin");
        mvc.perform(post("/__app/sites/create").session(master).with(csrf())
                .param("siteId", "dup1").param("name", "Dup1").param("defaultLocale", "en")
                .param("masterUsername", "sharedboss").param("masterPassword", "Tenant-Boss-9"))
                .andExpect(status().is3xxRedirection());
        // A second site reusing the superadmin username is refused BEFORE the site is created (no rollback needed).
        mvc.perform(post("/__app/sites/create").session(master).with(csrf())
                .param("siteId", "dup2").param("name", "Dup2").param("defaultLocale", "en")
                .param("masterUsername", "sharedboss").param("masterPassword", "Tenant-Boss-9"))
                .andExpect(status().is3xxRedirection());
        assertTrue(siteStore.find("dup2").isEmpty(), "the second site was not created on a duplicate master username");
    }

    @Test
    void disableCaptchaIsMasterGatedAndRedirects() throws Exception {
        MockHttpSession master = sessionFor("admin");
        mvc.perform(post("/__app/sites/create").session(master).with(csrf())
                        .param("siteId", "cap").param("name", "Cap").param("defaultLocale", "en")
                        .param("masterUsername", "cap-boss").param("masterPassword", "Tenant-Boss-9"))
                .andExpect(status().is3xxRedirection());
        // The site-CAPTCHA rescue is master/wildcard-gated like the other mutations.
        mvc.perform(post("/__app/sites/cap/disable-captcha").session(sessionFor("operator")).with(csrf()))
                .andExpect(status().isForbidden());
        // The master may invoke it; with no protection plugin in this kernel-only context it is a no-op default
        // (NoSiteLoginProtectionControl) but the action still completes and redirects.
        mvc.perform(post("/__app/sites/cap/disable-captcha").session(master).with(csrf()))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    void aNonMasterOperatorCannotMutate() throws Exception {
        mvc.perform(post("/__app/sites/create").session(sessionFor("operator")).with(csrf())
                        .param("siteId", "x").param("name", "X").param("defaultLocale", "en")
                        .param("masterUsername", "u").param("masterPassword", "p"))
                .andExpect(status().isForbidden());
    }
}
