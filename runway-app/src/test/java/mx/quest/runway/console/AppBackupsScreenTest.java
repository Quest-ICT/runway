package mx.quest.runway.console;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import mx.quest.runway.backup.BackupService;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/** App-realm backups: render, download any site, and create a NEW site from an uploaded backup. */
@SpringBootTest
class AppBackupsScreenTest {

    private static final String PW = "App-Bk-7";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-appbk");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        new SiteStore(layout, yaml).save(new Site("acme", "Acme", List.of("acme.test"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), "https://acme.test", SiteStatus.ACTIVE));
        Files.createDirectories(layout.siteDir("acme").resolve("templates"));
        Files.writeString(layout.siteDir("acme").resolve("templates/home.html"), "ACME_HOME", StandardCharsets.UTF_8);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        UserStore users = new UserStore(yaml);
        Path appUsers = external.resolve("app-users.yml");
        users.save(appUsers, new User("app-master", "admin", hash, "Admin", "", true, true, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(appUsers, new User("app-op", "op", hash, "Op", "", true, false, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_OPERATOR), List.of())); // reaches the app chain, but not a platform master
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.storage.backups", () -> external.resolve("backups").toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SiteStore sites;
    @Autowired
    private BackupService backups;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private MockHttpSession sessionFor(String username) throws Exception {
        MvcResult r = mvc.perform(formLogin("/app/login").user(username).password(PW)).andReturn();
        return (MockHttpSession) r.getRequest().getSession(false);
    }

    @Test
    void theScreenRendersCreateAndPerSite() throws Exception {
        mvc.perform(get("/__app/backups").session(sessionFor("admin")))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("action=\"/__app/backups/create-site\"")))
                .andExpect(content().string(Matchers.containsString("acme")))
                // The off-site folder is the server's (settings-homes.yml): shown, never edited.
                .andExpect(content().string(Matchers.containsString("Off-site copies: none.")));
    }

    @Test
    void downloadStreamsAZipOfAnySite() throws Exception {
        mvc.perform(get("/__app/backups/acme/download").session(sessionFor("admin")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andExpect(header().string("Content-Disposition", Matchers.containsString("attachment")));
    }

    @Test
    void createSiteFromAnUploadedBackupClonesUnderANewId() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        backups.backup("acme", baos);
        MockMultipartFile file = new MockMultipartFile("file", "acme.zip", "application/zip", baos.toByteArray());

        mvc.perform(multipart("/__app/backups/create-site").file(file).session(sessionFor("admin")).with(csrf())
                        .param("newId", "clone").param("name", "Clone").param("hosts", "clone.test"))
                .andExpect(status().is3xxRedirection());

        assertTrue(sites.exists("clone"), "the new site exists");
        assertEquals("clone", sites.find("clone").orElseThrow().id(), "site.yml rewritten to the new id");
        assertEquals("Clone", sites.find("clone").orElseThrow().name());
        assertTrue(sites.exists("acme"), "the source site is untouched");
        assertEquals(mx.quest.runway.site.SearchEngines.VISIBLE, sites.find("clone").orElseThrow().searchEngines(),
                "as in the backup by default");
    }

    /** A new site had no accounts to keep, so the note about a damaged file does not say to keep them. */
    @Test
    void aSiteCreatedFromDamagedSignInFilesIsToldWhatCanBeDoneThere() throws Exception {
        java.nio.file.Path site = layout.siteDir("acme");
        java.nio.file.Files.writeString(site.resolve("sso-links.yml"), "links: [{");
        java.nio.file.Files.writeString(site.resolve("two-factor.yml"), "accounts: [{");
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            backups.backup("acme", baos);
        } finally {
            java.nio.file.Files.delete(site.resolve("sso-links.yml"));
            java.nio.file.Files.delete(site.resolve("two-factor.yml"));
        }
        MockMultipartFile file = new MockMultipartFile("file", "acme.zip", "application/zip", baos.toByteArray());
        mvc.perform(multipart("/__app/backups/create-site").file(file).session(sessionFor("admin")).with(csrf())
                        .param("newId", "damaged").param("hosts", "damaged.test"))
                .andExpect(flash().attribute("flash", Matchers.allOf(
                        Matchers.containsString("put a good sso-links.yml"),
                        Matchers.containsString("put a good two-factor.yml"),
                        Matchers.containsString("create it again without the backup's accounts"),
                        Matchers.not(Matchers.containsString("keep the site's accounts")))));
    }

    /** The create form's "Hidden" choice starts the copy hidden although the archived site is visible. */
    @Test
    void aSiteCreatedHiddenFromTheFormStartsHidden() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        backups.backup("acme", baos);
        MockMultipartFile file = new MockMultipartFile("file", "acme.zip", "application/zip", baos.toByteArray());
        mvc.perform(multipart("/__app/backups/create-site").file(file).session(sessionFor("admin")).with(csrf())
                        .param("newId", "staging").param("hosts", "staging.test").param("searchEngines", "hidden"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attribute("flash", Matchers.containsString("hidden from search engines")));
        assertEquals(mx.quest.runway.site.SearchEngines.HIDDEN, sites.find("staging").orElseThrow().searchEngines());
        mvc.perform(multipart("/__app/backups/create-site").file(file).session(sessionFor("admin")).with(csrf())
                        .param("newId", "staging2").param("searchEngines", "keep"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attributeExists("error"));
        assertTrue(!sites.exists("staging2"), "a choice a new site cannot take creates nothing");
    }

    /**
     * A restore applies the hosts and base URL saved in the backup, so the screen then shows them for review with the
     * hosts editor; saving it goes through Sites -> Edit hosts and changes the site.
     */
    @Test
    void aRestoreIsFollowedByTheRestoredHostsWithTheirEditor() throws Exception {
        Site original = sites.find("acme").orElseThrow();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        backups.backup("acme", baos); // carries acme.test and https://acme.test
        try {
            sites.save(new Site("acme", "Acme", List.of("acme.live"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                    SiteStatus.ACTIVE));
            MockHttpSession admin = sessionFor("admin");
            MockMultipartFile file = new MockMultipartFile("file", "acme.zip", "application/zip", baos.toByteArray());
            mvc.perform(multipart("/__app/backups/acme/restore").file(file).session(admin)
                            .with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(flash().attribute(AppBackupsController.REVIEW_HOSTS, "acme"));

            String page = mvc.perform(get("/__app/backups").session(admin))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertTrue(page.contains("Review how site acme is reached"), "the review card is shown");
            assertTrue(page.contains(">acme.test<"), "the hosts as restored from the backup, not acme.live");
            assertTrue(page.contains(">https://acme.test<"), "the restored base URL");
            assertTrue(page.contains("action=\"/__app/sites/acme/hosts\""), "the editor posts to Sites -> Edit hosts");
            assertTrue(page.contains("value=\"acme.test\""), "the editor starts from the hosts as they stand");

            String plain = mvc.perform(get("/__app/backups").session(admin))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertFalse(plain.contains("Review how site"), "no review card without a restore");

            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/__app/sites/acme/hosts")
                            .session(admin).with(csrf()).param("hosts", "acme.fixed").param("baseUrl", ""))
                    .andExpect(status().is3xxRedirection());
            assertEquals(List.of("acme.fixed"), sites.find("acme").orElseThrow().hosts(), "corrected from the review");
        } finally {
            sites.save(original);
        }
    }

    /** Restoring another site's archive is refused with a message naming both sites. */
    @Test
    void anotherSitesArchiveIsRefusedAndTheSiteIsUntouched() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        backups.backup("acme", baos);
        backups.createFromBackup("other", "Other", List.of("other.test"),
                new java.io.ByteArrayInputStream(baos.toByteArray()));
        try {
            MockMultipartFile file = new MockMultipartFile("file", "acme.zip", "application/zip", baos.toByteArray());
            mvc.perform(multipart("/__app/backups/other/restore").file(file).session(sessionFor("admin"))
                            .with(csrf()))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(flash().attribute("error", "This backup is of site \"acme\", not \"other\". Nothing "
                            + "was changed. To bring another site's backup in, create a new site from it, or type that "
                            + "site's id beside the file (left empty for a backup of the site itself)."));
            assertEquals(List.of("other.test"), sites.find("other").orElseThrow().hosts(), "the site is untouched");
            // Named on purpose: the content comes in, and the lists as the form preselects them change nothing of what
            // the site is.
            String page = mvc.perform(get("/__app/backups").session(sessionFor("admin"))).andReturn().getResponse()
                    .getContentAsString();
            assertTrue(page.contains("name=\"fromSite\""), "the form has the field");
            sites.save(sites.find("other").orElseThrow().withSearchEngines(
                    mx.quest.runway.site.SearchEngines.HIDDEN));
            java.nio.file.Files.writeString(layout.siteDir("other").resolve("csp.yml"), "strict: true\n");
            mvc.perform(multipart("/__app/backups/other/restore").file(file).session(sessionFor("admin"))
                            .with(csrf()).param("users", "replace").param("routing", "archive")
                            .param("searchEngines", "from-backup").param("fromSite", " acme "))
                    .andExpect(status().is3xxRedirection()).andExpect(flash().attribute("flash",
                            "Site restored. The site is hidden from search engines. The strict policy was on for this "
                                    + "site and is off now, as in the backup (Site config)."));
            sites.evict("other");
            Site restored = sites.find("other").orElseThrow();
            assertEquals(List.of("other.test"), restored.hosts());
            assertEquals("Other", restored.name());
            assertEquals(mx.quest.runway.site.SearchEngines.HIDDEN, restored.searchEngines());
            // Left empty, as every ordinary restore sends it, the field changes nothing.
            mvc.perform(multipart("/__app/backups/other/restore").file(file).session(sessionFor("admin"))
                            .with(csrf()).param("fromSite", ""))
                    .andExpect(flash().attributeExists("error"));
        } finally {
            sites.find("other").ifPresent(site -> {
                try {
                    org.springframework.util.FileSystemUtils.deleteRecursively(layout.siteDir("other"));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                sites.evict("other");
            });
        }
    }

    /** The restore form's choices reach the restore: hosts kept, accounts brought in disabled. */
    @Test
    void theRestoreChoicesKeepTheHostsAndDisableTheAccounts() throws Exception {
        Site original = sites.find("acme").orElseThrow();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        backups.backup("acme", baos);
        try {
            sites.save(original.withHosts(List.of("acme.kept")));
            MockMultipartFile file = new MockMultipartFile("file", "acme.zip", "application/zip", baos.toByteArray());
            mvc.perform(multipart("/__app/backups/acme/restore").file(file).session(sessionFor("admin"))
                            .with(csrf()).param("users", "disable").param("routing", "keep"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(flash().attributeExists("flash"));
            sites.evict("acme");
            assertEquals(List.of("acme.kept"), sites.find("acme").orElseThrow().hosts(), "routing kept");

            // "keep" for search engines through the form: the visible archive does not un-hide the site.
            sites.save(sites.find("acme").orElseThrow().withSearchEngines(mx.quest.runway.site.SearchEngines.HIDDEN));
            mvc.perform(multipart("/__app/backups/acme/restore").file(file).session(sessionFor("admin"))
                            .with(csrf()).param("users", "replace").param("routing", "keep")
                            .param("searchEngines", "keep"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(flash().attributeExists("flash"));
            sites.evict("acme");
            assertEquals(mx.quest.runway.site.SearchEngines.HIDDEN, sites.find("acme").orElseThrow().searchEngines());
            assertTrue(selectedSearchChoice().startsWith("keep"), "a hidden site's form preselects keeping it so");
            mvc.perform(multipart("/__app/backups/acme/restore").file(file).session(sessionFor("admin"))
                            .with(csrf()).param("users", "replace").param("routing", "keep"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(flash().attribute("flash", Matchers.containsString("visible to them again")));
            assertTrue(selectedSearchChoice().startsWith("from-backup"), "a visible site's takes the backup's");
            sites.evict("acme");
            assertEquals(mx.quest.runway.site.SearchEngines.VISIBLE, sites.find("acme").orElseThrow().searchEngines(),
                    "the default takes the archive's setting");
        } finally {
            sites.save(original);
        }
    }

    /** The value of the option the first restore form of the acme card shows selected. */
    private String selectedSearchChoice() throws Exception {
        String html = mvc.perform(get("/__app/backups").session(sessionFor("admin"))).andReturn().getResponse()
                .getContentAsString();
        String card = html.substring(html.indexOf("/__app/backups/acme/restore"));
        String select = card.substring(card.indexOf("sc-restore-search"));
        var selected = java.util.regex.Pattern.compile("value=\"([^\"]+)\"[^>]*selected")
                .matcher(select.substring(0, select.indexOf("</select>")));
        assertTrue(selected.find(), select);
        String value = selected.group(1);
        assertTrue(!selected.find(), "one option is selected");
        return value;
    }

    /** A site created from a backup without hosts is not the default site: the review says nothing reaches it. */
    @Test
    void aSiteCreatedWithoutHostsIsReportedUnreachableNotAsTheDefault() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        backups.backup("acme", baos);
        MockHttpSession admin = sessionFor("admin");
        MockMultipartFile file = new MockMultipartFile("file", "acme.zip", "application/zip", baos.toByteArray());
        mvc.perform(multipart("/__app/backups/create-site").file(file).session(admin).with(csrf())
                        .param("newId", "hostless").param("name", "Hostless").param("hosts", ""))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attribute(AppBackupsController.REVIEW_HOSTS, "hostless"));
        String page = mvc.perform(get("/__app/backups").session(admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertTrue(page.contains("Review how site hostless is reached"));
        assertTrue(page.contains("none: no address reaches this site until you give it a host"), "not the default");
        assertFalse(page.contains("catch-all default site"), "it is not the default site");
    }

    /** An archive from a newer Runway: the operator is told to upgrade, and nothing is replaced or created. */
    @Test
    void aNewerFormatBackupIsRefusedWithTheUpgradeMessage() throws Exception {
        MockMultipartFile future = new MockMultipartFile("file", "future.zip", "application/zip", newerFormatArchive());
        MockHttpSession admin = sessionFor("admin");

        mvc.perform(multipart("/__app/backups/acme/restore").file(future).session(admin).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attribute("error", Matchers.containsString("newer version of Runway")))
                .andExpect(flash().attribute("error", Matchers.containsString("format 2")));
        assertEquals("ACME_HOME", Files.readString(acmeHome(), StandardCharsets.UTF_8), "the site was not replaced");

        mvc.perform(multipart("/__app/backups/create-site").file(future).session(admin).with(csrf())
                        .param("newId", "future").param("name", "Future"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attribute("error", Matchers.containsString("newer version of Runway")));
        assertFalse(sites.exists("future"), "no site was created");
    }

    @Test
    void aBadOrClaimedHostIsReportedAsAHostProblem() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        backups.backup("acme", baos);
        MockMultipartFile file = new MockMultipartFile("file", "acme.zip", "application/zip", baos.toByteArray());
        var admin = sessionFor("admin");
        mvc.perform(multipart("/__app/backups/create-site").file(file).session(admin).with(csrf())
                        .param("newId", "copy1").param("hosts", "acme.test"))
                .andExpect(flash().attribute("error", Matchers.startsWith("Those hosts cannot be used:")));
        mvc.perform(multipart("/__app/backups/create-site").file(file).session(admin).with(csrf())
                        .param("newId", "copy2").param("hosts", "not a host!"))
                .andExpect(flash().attribute("error", Matchers.containsString("is not a valid hostname")));
        assertFalse(sites.exists("copy1"));
        assertFalse(sites.exists("copy2"));
    }

    @Autowired
    private StorageLayout layout;

    private Path acmeHome() {
        return layout.siteDir("acme").resolve("templates/home.html");
    }

    /** A minimal archive whose manifest declares format 2 — what a later Runway might write. */
    static byte[] newerFormatArchive() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("manifest.yml"));
            zip.write("siteId: acme\nformatVersion: 2\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("site/site.yml"));
            zip.write("id: acme\nname: Acme\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("site/templates/home.html"));
            zip.write("FROM_THE_FUTURE".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    @Test
    void aNonMasterAppOperatorIsDeniedTheseCrossTenantActions() throws Exception {
        mvc.perform(get("/__app/backups").session(sessionFor("op")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/__app/backups/acme/download").session(sessionFor("op")))
                .andExpect(status().isForbidden());
    }
}
