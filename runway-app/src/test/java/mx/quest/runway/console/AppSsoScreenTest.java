package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.FakeProvider;
import mx.quest.runway.sso.SsoSecrets;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettings.Creation;
import mx.quest.runway.sso.SsoSettings.Provider;
import mx.quest.runway.sso.SsoSettings.Use;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;

/** The Single sign-on screen, its forms posted as the page renders them. */
@SpringBootTest
class AppSsoScreenTest {

    private static final String PW = "Sso-Screen-Secret-9";
    private static Path external;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        external = Files.createTempDirectory("runway-sso-screen");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        // With the providers 'a' and 'a-b', the pairs a + b-c and a-b + c read the same when joined by a dash.
        for (String id : List.of("b-c", "c", "unused")) {
            new SiteStore(layout, new YamlStore()).save(new Site(id, "Site " + id, List.of(id + ".test"), Locale.ENGLISH,
                    List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        }
        new UserStore(new YamlStore()).save(external.resolve("app-users.yml"), new User("app-master", "root",
                PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW), "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
        registry.add("runway.security.secret-key", () -> "a long platform key for the tests");
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private SsoSettingsStore settings;
    @Autowired
    private SsoSecrets secrets;
    private MockMvc mvc;
    private MockHttpSession session;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        session = (MockHttpSession) mvc.perform(formLogin("/app/login").user("root").password(PW)).andReturn()
                .getRequest().getSession(false);
        Files.deleteIfExists(external.resolve(SsoSettingsStore.FILE));
        settings.change(now -> new SsoSettings(List.of(
                provider("a", new Use(SsoSettings.PLATFORM, true, true, new Creation("groups", "ops",
                                Roles.SYSTEM_ADMIN), false),
                        new Use("b-c", true, true, new Creation("roles", "staff", Roles.ADMIN), true)),
                provider("a-b", new Use("c", true, false, null, false)))));
    }

    private Provider provider(String id, Use... uses) {
        return new Provider(id, "Provider " + id, "https://" + id + ".example.com", "client-" + id,
                secrets.sealClientSecret(id, "secret-" + id), true, true, List.of(uses));
    }

    private Document page(String address, String language) throws Exception {
        MvcResult answer = mvc.perform(get(address).session(session).header("Accept-Language", language)).andReturn();
        assertThat(answer.getResponse().getStatus()).isEqualTo(200);
        return Jsoup.parse(answer.getResponse().getContentAsString());
    }

    private Document page() throws Exception {
        return page("/__app/sso", "en");
    }

    /** Sends the form and answers what the screen then says. */
    private String said(RenderedForm form, String language) throws Exception {
        MvcResult answer = mvc.perform(form.send().session(session).header("Accept-Language", language)).andReturn();
        assertThat(answer.getResponse().getStatus()).as("a redirect back").isEqualTo(302);
        assertThat(answer.getResponse().getRedirectedUrl()).startsWith("/__app/sso");
        Object error = answer.getFlashMap().get("error");
        return error == null ? "ok: " + answer.getFlashMap().get("flash") : "error: " + error;
    }

    private String said(RenderedForm form) throws Exception {
        return said(form, "en");
    }

    private static RenderedForm edit(Document page, String provider) {
        return RenderedForm.of(page, "form.so-edit:has(input[name=id][value=" + provider + "])");
    }

    private static RenderedForm row(Document page, String provider, String site) {
        Element row = page.getElementById("so-row_" + provider + "_" + site);
        assertThat(row).as("the row of " + provider + " and " + site).isNotNull();
        return RenderedForm.ofButton(row.selectFirst("button"));
    }

    private Provider stored(String id) {
        return settings.current().provider(id).orElseThrow();
    }

    @Test
    void whatIsSavedUnchangedStaysAsItWas() throws Exception {
        SsoSettings before = settings.current();
        Document page = page();
        for (RenderedForm form : List.of(edit(page, "a"), edit(page, "a-b"), row(page, "a", ""), row(page, "a", "b-c"),
                row(page, "a-b", ""), row(page, "a-b", "c"))) {
            assertThat(said(form)).startsWith("ok: Saved");
            assertThat(settings.current()).isEqualTo(before);
        }
    }

    @Test
    void everyIdOnThePageIsUnique() throws Exception {
        assertThat(page().select("[id]").eachAttr("id")).doesNotHaveDuplicates();
    }

    @Test
    void aRowChangesItsOwnProviderAndConsoleAndNothingElse() throws Exception {
        Provider a = stored("a");
        assertThat(said(row(page(), "a-b", "c").tick("required").tick("plugins").type("value", "all")
                .type("role", Roles.ADMIN))).startsWith("ok");
        assertThat(stored("a")).isEqualTo(a);
        assertThat(stored("a-b").uses()).containsExactly(
                new Use("c", true, true, new Creation("groups", "all", Roles.ADMIN), true));
        assertThat(said(row(page(), "a", "b-c").untick("required"))).startsWith("ok");
        assertThat(stored("a").use("b-c")).contains(new Use("b-c", true, false, new Creation("roles", "staff",
                Roles.ADMIN), true));
        assertThat(said(row(page(), "a", "b-c").type("value", ""))).startsWith("ok");
        assertThat(stored("a").use("b-c").orElseThrow().create()).as("no value, no rule").isNull();
        assertThat(said(row(page(), "a", "").untick("required").untick("signIn").type("value", ""))).startsWith("ok");
        assertThat(stored("a").uses()).as("the platform console no longer uses it").hasSize(1);
    }

    @Test
    void anEditKeepsTheSecretUnlessOneIsTyped() throws Exception {
        String sealed = stored("a").clientSecret();
        assertThat(said(edit(page(), "a").type("name", "New name").untick("checksSecondFactor"))).startsWith("ok");
        assertThat(stored("a").name()).isEqualTo("New name");
        assertThat(stored("a").checksSecondFactor()).isFalse();
        assertThat(stored("a").clientSecret()).isEqualTo(sealed);
        assertThat(said(edit(page(), "a").type("clientSecret", "typed"))).startsWith("ok");
        assertThat(secrets.clientSecret(stored("a"))).contains("typed");
        assertThat(said(edit(page(), "a").untick("enabled"))).startsWith("ok");
        assertThat(stored("a").enabled()).isFalse();
        assertThat(stored("a").uses()).hasSize(2);
        assertThat(said(edit(page(), "a").type("issuer", "https://other.example.com"), "es")).startsWith(
                "error: Escriba el secreto de cliente");
        assertThat(stored("a").issuer()).isEqualTo("https://a.example.com");
    }

    @Test
    void addingNeverReplacesAProviderThatIsThere() throws Exception {
        Provider a = stored("a");
        assertThat(said(add("a"))).startsWith("error: There is a provider with the id \"a\" already");
        assertThat(said(add("a"), "es")).startsWith("error: Ya hay un proveedor");
        assertThat(stored("a")).isEqualTo(a);
        assertThat(said(add("new").tick("checksSecondFactor"))).startsWith("ok");
        assertThat(stored("new").enabled()).isTrue();
        assertThat(stored("new").checksSecondFactor()).isTrue();
        assertThat(stored("new").uses()).isEmpty();
        assertThat(secrets.clientSecret(stored("new"))).contains("typed");
    }

    private RenderedForm add(String id) throws Exception {
        return RenderedForm.of(page(), "#so-add").type("id", id).type("name", "Added")
                .type("issuer", "https://added.example.com").type("clientId", "client").type("clientSecret", "typed");
    }

    @Test
    void onlyTheConsolesInUseHaveARowAndAnotherSiteIsChosen() throws Exception {
        Document page = page();
        assertThat(page.select("tr.so-row").eachAttr("id")).containsExactly("so-row_a_", "so-row_a_b-c", "so-row_a-b_",
                "so-row_a-b_c");
        RenderedForm more = RenderedForm.of(page, "form.so-more-form:has(input[value=a])").type("site", "unused");
        Document with = Jsoup.parse(mvc.perform(more.send().session(session)).andReturn().getResponse()
                .getContentAsString());
        assertThat(with.getElementById("so-row_a-b_unused")).as("shown under the other provider").isNull();
        MockHttpServletRequestBuilder save = row(with, "a", "unused").tick("signIn").send();
        assertThat(mvc.perform(save.session(session)).andReturn().getResponse().getRedirectedUrl())
                .isEqualTo("/__app/sso?provider=a&site=unused#so-row_a_unused");
        assertThat(stored("a").use("unused")).contains(new Use("unused", true, false, null, false));
        assertThat(page().getElementById("so-row_a_unused")).isNotNull();
    }

    @Test
    void aProviderIsCheckedAndRemoved() throws Exception {
        try (FakeProvider fake = new FakeProvider()) {
            settings.change(now -> new SsoSettings(List.of(new Provider("a", "A", fake.issuer(), "c",
                    secrets.sealClientSecret("a", "s"), true, false, List.of()))));
            assertThat(said(RenderedForm.of(page(), ".so-check-form"))).startsWith("ok: The provider answers");
            fake.published = java.util.Map.of();
            assertThat(said(RenderedForm.of(page(), ".so-check-form"), "es")).startsWith("error: El proveedor responde algo")
                    .doesNotContain("RS256");
        }
        assertThat(said(RenderedForm.of(page(), ".so-check-form"), "es")).startsWith("error: El proveedor no respondió");
        assertThat(said(RenderedForm.of(page(), ".so-remove-form"))).isEqualTo("ok: Removed \"A\".");
        assertThat(settings.current().providers()).isEmpty();
    }

    @Test
    void aProviderWhoseSecretCannotBeReadSaysSoAndIsSwitchedOff() throws Exception {
        assertThat(page().select(".so-broken, .so-closed")).isEmpty();
        settings.change(now -> new SsoSettings(List.of(new Provider("a", "A", "https://a.example.com", "c",
                "of another server", true, false, List.of(new Use("c", true, true, null, false))))));
        assertThat(page().select(".so-broken.bg-red-lt, .so-closed")).hasSize(2);
        assertThat(settings.current().requiredOn("c")).isTrue();
        assertThat(said(edit(page(), "a").untick("enabled"))).startsWith("ok");
        assertThat(settings.current().requiredOn("c")).isFalse();
        assertThat(page().select(".so-closed")).isEmpty();
    }

    @Test
    void theAddressesToRegisterAreShownAlsoTheOneInUseNow() throws Exception {
        assertThat(page().getElementById("so-row_a_").select(".so-r-now-address").text())
                .isEqualTo("http://localhost/app/login/sso/a");
        assertThat(page().getElementById("so-row_a_b-c").select("code.so-r-address").text())
                .isEqualTo("https://b-c.test/login/sso/a");
        assertThat(page().getElementById("so-row_a_b-c").select(".so-r-now")).isEmpty();
        settings.change(now -> SsoSettings.NONE);
        assertThat(page().select("#so-addresses .so-a-address").eachText()).containsExactlyInAnyOrder(
                "http://localhost/app/login/sso/<id>", "https://b-c.test/login/sso/<id>", "https://c.test/login/sso/<id>",
                "https://unused.test/login/sso/<id>");
    }

    @Test
    void aFileThatCannotBeReadIsSaidOnTheScreen() throws Exception {
        Files.writeString(external.resolve(SsoSettingsStore.FILE), "providers: {{{");
        Document page = page();
        assertThat(page.getElementById("so-unreadable")).isNotNull();
        assertThat(page.getElementById("so-new")).isNull();
    }
}
