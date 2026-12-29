package mx.quest.runway.site;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import mx.quest.runway.i18n.SiteMessagesStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The rule for a site's console address, and that no two addresses of any sites ever share a host. */
class SiteConsoleUrlTest {

    @TempDir
    Path external;
    private StorageLayout layout;
    private SiteStore sites;
    private SiteLifecycleService service;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        layout = StorageLayout.from(props);
        sites = new SiteStore(layout, new YamlStore());
        service = new SiteLifecycleService(sites, layout, event -> { }, new SiteMessagesStore(layout));
        create("a", "a.test");
        create("b", "b.test");
    }

    private Site create(String id, String... hosts) {
        return service.create(id, id, List.of(hosts), Locale.ENGLISH, List.of(Locale.ENGLISH));
    }

    private Site console(String id, String url) {
        return service.updateRouting(id, sites.find(id).orElseThrow().hosts(), s -> s.withConsoleUrl(url),
                (before, after) -> { });
    }

    @Test
    void itIsAnOriginWithAHostName() {
        assertThat(SiteConsoleUrl.normalize(" HTTPS://Admin.A.test/ ")).isEqualTo("https://admin.a.test");
        assertThat(SiteConsoleUrl.normalize("http://admin.a.test:8080")).isEqualTo("http://admin.a.test:8080");
        assertThat(SiteConsoleUrl.normalize("  ")).isNull();
        for (String bad : List.of("admin.a.test", "ftp://admin.a.test", "https://admin.a.test/x",
                "https://u@admin.a.test", "https://[::1]", "https://admin.a.test?x=1")) {
            assertThatThrownBy(() -> SiteConsoleUrl.normalize(bad)).as(bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> SiteConsoleUrl.normalize("https://a.test/x")).hasMessageContaining("console address");
    }

    @Test
    void itSurvivesARoundTripAndIsAbsentFromAnOldRecord() throws Exception {
        console("a", "https://admin.a.test");
        assertThat(Files.readString(layout.siteDir("a").resolve("site.yml"))).contains("admin.a.test");
        sites.evict("a");
        assertThat(sites.find("a").orElseThrow().consoleUrl()).isEqualTo("https://admin.a.test");
        assertThat(sites.find("b").orElseThrow().separateConsole()).isFalse();
    }

    @Test
    void everyOtherChangeOfTheRecordKeepsIt() {
        console("a", "https://admin.a.test");
        service.setMaintenance("a", true, "x");
        service.suspend("a");
        service.resume("a");
        service.updateConfig("a", "New", Locale.ENGLISH, List.of(Locale.ENGLISH));
        service.updateEditorial("a", EditorialLevel.values()[1]);
        service.updateSearchEngines("a", SearchEngines.HIDDEN);
        service.updateHosts("a", List.of("a.test", "www.a.test"));
        service.updateHosts("a", List.of("a.test"), "https://www.a.test");
        assertThat(sites.find("a").orElseThrow().consoleUrl()).isEqualTo("https://admin.a.test");
    }

    @Test
    void itsHostIsNobodyElses() {
        console("a", "https://admin.a.test");
        assertThatThrownBy(() -> console("b", "https://a.test")).hasMessageContaining("already belongs");
        assertThatThrownBy(() -> console("b", "http://ADMIN.a.test:81")).hasMessageContaining("already belongs");
        assertThatThrownBy(() -> service.updateHosts("b", List.of("admin.a.test"))).hasMessageContaining("'a'");
        assertThatThrownBy(() -> create("c", "admin.a.test")).hasMessageContaining("already belongs");
        assertThat(SiteHosts.claimedElsewhere(sites, "b", List.of("admin.a.test", "free.test")))
                .containsExactly("admin.a.test");
    }

    @Test
    void itIsApartFromTheSitesOwnPages() {
        assertThatThrownBy(() -> console("a", "https://a.test")).hasMessageContaining("own");
        console("a", "https://admin.a.test");
        assertThatThrownBy(() -> service.updateHosts("a", List.of("a.test", "admin.a.test")))
                .hasMessageContaining("console address");
        assertThatThrownBy(() -> service.updateHosts("a", List.of("a.test"), "https://admin.a.test"))
                .hasMessageContaining("console address");
        assertThat(sites.find("a").orElseThrow().hosts()).containsExactly("a.test");
    }
}
