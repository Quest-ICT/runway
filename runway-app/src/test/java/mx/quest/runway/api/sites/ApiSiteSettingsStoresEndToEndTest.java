package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.verify;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import mx.quest.runway.document.DocumentService;
import mx.quest.runway.icon.SiteIconService;
import mx.quest.runway.icon.SiteManifestService;
import mx.quest.runway.log.SiteLogConfigService;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.seo.SeoConfigService;
import mx.quest.runway.site.EditorialLevel;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.site.SiteContactService;
import mx.quest.runway.site.SiteLifecycleService;
import mx.quest.runway.site.SiteParamsService;
import mx.quest.runway.site.SiteStorageCeilings;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.storage.SiteFileStore;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.PayloadApplicationEvent;

/**
 * What a site's settings calls do to the files behind them: each change reaches the other nodes of a cluster, two at the
 * same moment both hold, one that fails half way is on record, and a {@code null} nobody asked for changes nothing.
 */
class ApiSiteSettingsStoresEndToEndTest extends SiteApiTestBase {

    private static final String SVG = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 8 8'>"
            + "<rect width='8' height='8' fill='#123456'/></svg>";

    @Autowired
    private ConfigurableApplicationContext context;
    @Autowired
    private SiteStore sites;
    @Autowired
    private SiteLifecycleService lifecycle;
    private final List<SiteChangedEvent> heard = Collections.synchronizedList(new ArrayList<>());
    private final ApplicationListener<PayloadApplicationEvent<?>> listener = event -> {
        if (event.getPayload() instanceof SiteChangedEvent change) {
            heard.add(change);
        }
    };

    @BeforeEach
    void listen() {
        context.addApplicationListener(listener);
    }

    @AfterEach
    void stopListening() {
        context.removeApplicationListener(listener);
    }

    /** Sends the call as a dry run (nobody is told), for real (told once), and again (told nothing, unless it always is). */
    private void announcedOnce(String token, String method, String path, String body) throws Exception {
        heard.clear();
        assertThat(send(token, method, path + (path.contains("?") ? "&" : "?") + "dryRun=true", body).statusCode()).as(path).isEqualTo(200);
        assertThat(heard).as("dry run of " + path + " " + body).isEmpty();
        assertThat(send(token, method, path, body).statusCode()).as(path).isEqualTo(200);
        assertThat(heard).as(path + " " + body)
                .containsExactly(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED));
        if (method.equals("PATCH")) {
            assertThat(send(token, method, path, body).statusCode()).as(path).isEqualTo(200);
            assertThat(heard).as("the same again: " + path + " " + body).hasSize(1);
        }
    }

    @Test
    void everyChangeOfASettingIsAnnouncedOnceAndNoChangeIsNot() throws Exception {
        String token = token("acme", "announce", "CONFIGURE_SITE", "MANAGE_DOCUMENTS", "VIEW_SITE_LOGS",
                "MAINTENANCE_MODE");
        Path docs = Files.createDirectories(layout.siteDir("acme").resolve("static/doc"));
        Files.writeString(docs.resolve("a.pdf"), "a");
        announcedOnce(token, "PATCH", "acme/config", "{\"params\":{\"announced\":\"1\"}}");
        announcedOnce(token, "PATCH", "acme/config", "{\"contact\":{\"phone\":\"555 0100\"}}");
        announcedOnce(token, "PATCH", "acme/config", "{\"name\":\"Announced\"}");
        announcedOnce(token, "PATCH", "acme/seo", "{\"documentsNoindex\":true}");
        announcedOnce(token, "PATCH", "acme/manifest", "{\"name\":\"Announced\"}");
        announcedOnce(token, "PATCH", "acme/documents?name=a.pdf", "{\"disabled\":true}");
        announcedOnce(token, "PATCH", "acme/logs/settings", "{\"anonymize\":false}");
        announcedOnce(token, "PATCH", "acme/maintenance", "{\"on\":true,\"message\":\"Soon\"}");
        call(token, "PATCH", "acme/maintenance", "{\"on\":false}", 200, "\"on\":false");
        announcedOnce(token, "POST", "acme/icons/generate", "{\"svg\":\"" + SVG + "\"}");
        announcedOnce(token, "DELETE", "acme/icons/icon-192", null);
    }

    @Test
    void aNewSitesStarterIconsArePartOfItsCreation() {
        lifecycle.create("newborn", "Newborn", List.of("newborn.test"), java.util.Locale.ENGLISH,
                List.of(java.util.Locale.ENGLISH));
        assertThat(heard).containsExactly(new SiteChangedEvent("newborn", SiteChangedEvent.Kind.CREATED));
        assertThat(Files.exists(layout.siteDir("newborn"))).isTrue();
        assertThat(new SiteIconService(new SiteFileStore(layout)).presentSlots("newborn")).isNotEmpty();
    }

    @Test
    void anotherNodeServesTheNewValues() throws Exception {
        YamlStore yaml = new YamlStore();
        SiteParamsService params = new SiteParamsService(layout, yaml);
        SiteContactService contacts = new SiteContactService(layout, yaml);
        SeoConfigService seo = new SeoConfigService(layout, yaml);
        SiteManifestService manifests = new SiteManifestService(layout, yaml);
        SiteLogConfigService logs = new SiteLogConfigService(layout, yaml);
        SiteIconService icons = new SiteIconService(new SiteFileStore(layout));
        DocumentService documents = new DocumentService(new SiteFileStore(layout), layout, yaml,
                new SiteStorageCeilings(new PlatformSettingsStore(layout, yaml), layout, 0));
        Files.writeString(Files.createDirectories(layout.siteDir("beta").resolve("static/doc")).resolve("p.pdf"), "p");
        // The other node has served the site before, so it holds what was true then.
        params.get("beta");
        contacts.get("beta");
        seo.get("beta");
        manifests.get("beta");
        logs.get("beta");
        icons.presentSlots("beta");
        documents.isDisabled("beta", "p.pdf");

        String token = token("beta", "peer", "CONFIGURE_SITE", "MANAGE_DOCUMENTS", "VIEW_SITE_LOGS");
        String[][] calls = {{"PATCH", "config", "{\"params\":{\"phone\":\"555\"}}"},
                {"PATCH", "config", "{\"contact\":{\"email\":\"b@beta.test\"}}"},
                {"PATCH", "seo", "{\"extraHead\":\"<meta name='x'>\"}"},
                {"PATCH", "manifest", "{\"shortName\":\"B\"}"},
                {"PATCH", "logs/settings", "{\"anonymize\":false,\"retentionDays\":60}"},
                {"POST", "icons/generate", "{\"svg\":\"" + SVG + "\"}"},
                {"PATCH", "documents?name=p.pdf", "{\"disabled\":true}"}};
        for (String[] call : calls) {
            heard.clear();
            assertThat(send(token, call[0], "beta/" + call[1], call[2]).statusCode()).as(call[1]).isEqualTo(200);
            for (SiteChangedEvent event : List.copyOf(heard)) { // as the cluster relay repeats them there
                params.onSiteChanged(event);
                contacts.onSiteChanged(event);
                seo.onSiteChanged(event);
                manifests.onSiteChanged(event);
                logs.onSiteChanged(event);
                icons.onSiteChanged(event);
                documents.onSiteChanged(event);
            }
        }
        assertThat(params.get("beta")).containsEntry("phone", "555");
        assertThat(contacts.get("beta").email()).isEqualTo("b@beta.test");
        assertThat(seo.get("beta").extraHead()).contains("name='x'");
        assertThat(manifests.get("beta").shortName()).isEqualTo("B");
        assertThat(logs.get("beta").anonymize()).isFalse();
        assertThat(logs.get("beta").retentionDays()).isEqualTo(60);
        assertThat(icons.presentSlots("beta")).isNotEmpty();
        assertThat(documents.isDisabled("beta", "p.pdf")).isTrue();
    }

    @Test
    void partialChangesAtTheSameMomentAllHold() throws Exception {
        String token = token("acme", "parallel", "CONFIGURE_SITE", "MAINTENANCE_MODE");
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<Integer>> running = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                String body = "{\"params\":{\"p" + i + "\":\"" + i + "\"}}";
                running.add(pool.submit(() -> send(token, "PATCH", "acme/config", body).statusCode()));
            }
            for (String body : List.of("{\"ogImage\":\"/i.png\"}", "{\"googleVerification\":\"g\"}",
                    "{\"bingVerification\":\"b\"}", "{\"twitterSite\":\"@t\"}", "{\"documentsNoindex\":true}")) {
                running.add(pool.submit(() -> send(token, "PATCH", "acme/seo", body).statusCode()));
            }
            for (Future<Integer> one : running) {
                assertThat(one.get()).isEqualTo(200);
            }
        }
        Map<String, String> params = new SiteParamsService(layout, new YamlStore()).get("acme");
        for (int i = 0; i < 16; i++) {
            assertThat(params).containsEntry("p" + i, String.valueOf(i));
        }
        assertThat(new SeoConfigService(layout, new YamlStore()).get("acme")).satisfies(seo -> {
            assertThat(seo.ogImage()).isEqualTo("/i.png");
            assertThat(seo.googleVerification()).isEqualTo("g");
            assertThat(seo.bingVerification()).isEqualTo("b");
            assertThat(seo.twitterSite()).isEqualTo("@t");
            assertThat(seo.documentsNoindex()).isTrue();
        });
    }

    @Test
    void whatAFailedSaveDidChangeIsOnRecord() throws Exception {
        String token = token("beta", "half", "CONFIGURE_SITE", "APPROVE_PAGES");
        Path params = layout.siteDir("beta").resolve("params.yml");
        Files.deleteIfExists(params);
        Files.createDirectories(params.resolve("in-the-way")); // so that it cannot be written
        try {
            call(token, "PATCH", "beta/config", "{\"name\":\"Half\",\"params\":{\"a\":\"1\"},\"editorial\":\"advisory\"}",
                    500, "internal.error");
            assertThat(sites.find("beta").orElseThrow().name()).isEqualTo("Half");
            assertThat(sites.find("beta").orElseThrow().editorial()).as("who may publish changes last")
                    .isEqualTo(EditorialLevel.REVIEWED);
            verify(siteLog).auditNow(eq("beta"), startsWith("api:"), eq("site-config.changed"),
                    startsWith("name via=api token=half"));
        } finally {
            Files.delete(params.resolve("in-the-way"));
            Files.delete(params);
        }
    }

    @Test
    void aNullNobodyDocumentedIsRefusedAndSwitchesNothing() throws Exception {
        String token = token("acme", "nulls", "CONFIGURE_SITE", "APPROVE_PAGES", "MAINTENANCE_MODE",
                "VIEW_SITE_LOGS");
        call(token, "PATCH", "acme/maintenance", "{\"on\":true}", 200, "\"on\":true");
        call(token, "PATCH", "acme/security-policy", "{\"strict\":true}", 200, "\"strict\":true");
        String[][] refused = {{"maintenance", "on"}, {"security-policy", "strict"}, {"logs/settings", "anonymize"},
                {"logs/settings", "retentionDays"}, {"seo", "documentsNoindex"}, {"config", "name"},
                {"config", "defaultLocale"}, {"config", "locales"}, {"config", "editorial"}};
        for (String[] one : refused) {
            var answer = call(token, "PATCH", "acme/" + one[0], "{\"" + one[1] + "\":null}", 400,
                    "request.invalid-field");
            assertThat(answer.at("/field").asString()).isEqualTo(one[1]);
            assertThat(answer.at("/detail").asString()).doesNotContain("or null");
        }
        call(token, "GET", "acme/maintenance", null, 200, "\"on\":true");
        call(token, "GET", "acme/security-policy", null, 200, "\"strict\":true");
        call(token, "PATCH", "acme/maintenance", "{\"on\":false,\"message\":null}", 200, "\"on\":false");
        call(token, "PATCH", "acme/security-policy", "{\"strict\":false,\"embedHosts\":null}", 200, "\"strict\":false");
    }

    @Test
    void anUnrelatedChangeKeepsTheStoredRetentionAndABrokenFileStopsAToken() throws Exception {
        String token = token("beta", "retention", "CONFIGURE_SITE", "VIEW_SITE_LOGS");
        int max = call(token, "GET", "beta/logs/settings", null, 200, "max").at("/maxRetentionDays").asInt();
        Path file = layout.siteDir("beta").resolve("log.yml");
        Files.writeString(file, "retentionDays: 3000\n"); // chosen while the platform allowed that many
        lifecycle.updateSearchEngines("beta", mx.quest.runway.site.SearchEngines.HIDDEN);
        call(token, "PATCH", "beta/logs/settings", "{\"anonymize\":false,\"retentionDays\":" + max + "}", 200,
                "\"retentionDays\":" + max);
        assertThat(new SiteLogConfigService(layout, new YamlStore()).get("beta").retentionDays()).isEqualTo(3000);

        Files.writeString(file, "retentionDays: 90\n\tanonymizeIp: true\n");
        lifecycle.suspend("beta");
        lifecycle.resume("beta");
        context.publishEvent(new SiteChangedEvent("beta", SiteChangedEvent.Kind.RESTORED)); // nothing known any more
        call(token, "PATCH", "beta/logs/settings", "{\"anonymize\":true}", 409, "logs.settings-unreadable");
        assertThat(Files.readString(file)).contains("90");
        Files.delete(file);
        context.publishEvent(new SiteChangedEvent("beta", SiteChangedEvent.Kind.UPDATED));
        call(token, "PATCH", "beta/logs/settings", "{\"anonymize\":true}", 200, "\"anonymize\":true");
    }
}
