package mx.quest.runway.platform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import mx.quest.runway.event.ClusterReplay;
import mx.quest.runway.platform.EmbedHostService.Invalid;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The script-host catalog and its assignments, and that every other settings change keeps them. */
class ScriptHostServiceTest {

    @TempDir
    Path external;
    private PlatformSettingsStore platform;
    private ScriptHostService hosts;
    private final List<Object> events = new ArrayList<>();

    @BeforeEach
    void setUp() {
        platform = store();
        hosts = new ScriptHostService(platform);
    }

    private PlatformSettingsStore store() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        return new PlatformSettingsStore(StorageLayout.from(props), new YamlStore(), events::add);
    }

    @Test
    void aSourceIsOneExactHost() {
        assertThat(hosts.save("Tag", " Google ", "https://WWW.tag.example/", null).source())
                .isEqualTo("https://www.tag.example");
        for (String bad : List.of("https://*.tag.example", "http://tag.example", "https://tag.example/x", "tag.example",
                "'unsafe-inline'", "https:", "https://tag.example https://b.example", "https://tag.example;x", "")) {
            assertThatThrownBy(() -> hosts.save("x", "X", bad, List.of())).as(bad).isInstanceOf(Invalid.class);
        }
        assertThatThrownBy(() -> hosts.save("x", "X", "https://x.example", List.of("script-src")))
                .isInstanceOf(Invalid.class);
        assertThatThrownBy(() -> hosts.save("x", "X", "https://www.tag.example", List.of()))
                .isInstanceOfSatisfying(Invalid.class, e -> assertThat(e.code()).isEqualTo("duplicate"));
    }

    @Test
    void withdrawingAHostTakesItFromItsSitesForGood() {
        hosts.save("a", "A", "https://a.example", List.of());
        hosts.save("b", "B", "https://b.example", List.of());
        hosts.assign("s1", List.of("b", "a", "unknown"));
        hosts.assign("s2", List.of("a"));
        assertThat(hosts.assigned("s1")).extracting(PlatformSettings.ScriptHost::id).containsExactly("a", "b");
        assertThat(hosts.sites()).containsExactly("s1", "s2");
        assertThat(hosts.remove("a")).isTrue();
        assertThat(hosts.remove("a")).isFalse();
        assertThat(hosts.sites()).containsExactly("s1");
        hosts.save("a", "Another", "https://else.example", List.of());
        assertThat(hosts.assigned("s2")).as("a new host under the old id reaches nobody by itself").isEmpty();
    }

    /** An assignment that comes after the site's deletion would wait for the next site of that id. */
    @Test
    void aSiteThatIsGoneByTheTimeOfTheWriteGetsNothing() {
        hosts.save("a", "A", "https://a.example", List.of());
        assertThat(hosts.assign("s1", List.of("a"), () -> false)).isFalse();
        assertThat(platform.get().siteScriptHosts()).isEmpty();
        assertThat(hosts.assign("s1", List.of("a"), () -> true)).isTrue();
        assertThat(hosts.sites()).containsExactly("s1");
    }

    @Test
    void everyOtherSettingsChangeKeepsThem() {
        hosts.save("a", "A", "https://a.example", List.of("img-src"));
        hosts.assign("s1", List.of("a"));
        platform.update(p -> p.withDefaultSiteId("x").withPasswordStrength("high").withSmtp(null).withMailChangedBy("y")
                .withSettings(java.util.Map.of("k", "v")).withLogLevels(java.util.Map.of("l", "INFO"))
                .withEmbedHosts(List.of()).withSiteQuota("s1", 5L).withSiteStorageCeiling("s1", 5L));
        ScriptHostService again = new ScriptHostService(store());
        assertThat(again.assigned("s1")).containsExactly(new PlatformSettings.ScriptHost("a", "A", "https://a.example",
                List.of("img-src")));
    }

    @Test
    void aChangeIsAnnouncedAndAnotherNodesIsReadAgain() {
        hosts.save("a", "A", "https://a.example", List.of());
        assertThat(events).containsExactly(new PlatformSettingsChangedEvent());
        hosts.save("a", "A", "https://a.example", List.of());
        assertThat(events).as("the same value again changes nothing").hasSize(1);

        PlatformSettingsStore peer = store();
        assertThat(peer.get().scriptHosts()).hasSize(1);
        hosts.remove("a");
        assertThat(peer.get().scriptHosts()).as("cached").hasSize(1);
        peer.onChanged(new PlatformSettingsChangedEvent());
        assertThat(peer.get().scriptHosts()).as("its own change: the cache is already right").hasSize(1);
        ClusterReplay.run(() -> peer.onChanged(new PlatformSettingsChangedEvent()));
        assertThat(peer.get().scriptHosts()).isEmpty();
    }

    private void write(String yaml) throws java.io.IOException {
        java.nio.file.Files.writeString(external.resolve("platform.yml"), yaml);
    }

    @Test
    void aWrongEntryInTheFileIsLeftOutAndTheOthersStillWork() throws Exception {
        String file = """
                defaultSiteId: main
                scriptHosts:
                  - {id: tag, label: Tag, source: "https://tag.example"}
                  - {id: nosource, label: Misspelt, src: "https://src.example"}
                  - {label: No id, source: "https://noid.example"}
                  - {id: wild, label: Wild, source: "https://*.wild.example"}
                  - {id: inline, label: Inline, source: "'unsafe-inline'"}
                  - {id: more, label: More, source: "https://more.example; img-src *"}
                  - {id: two, label: Two, source: "https://two.example https://three.example"}
                  - {id: nolabel, source: "https://nolabel.example", alsoDirectives: connect-src}
                  - {id: holes, label: Holes, source: "https://holes.example", alsoDirectives: [img-src, null]}
                  - just-a-word
                  -
                siteScriptHosts:
                  acme:
                    - tag
                    - nosource
                    - wild
                    - inline
                    - more
                    - two
                    -
                    - gone
                  shop: tag
                  none:
                """;
        write(file);
        PlatformSettingsStore read = store();
        ScriptHostService service = new ScriptHostService(read);

        assertThat(read.get().defaultSite()).contains("main");
        assertThat(service.list()).extracting(PlatformSettings.ScriptHost::id)
                .containsExactly("tag", "nolabel", "holes");
        assertThat(service.assigned("acme")).extracting(PlatformSettings.ScriptHost::source)
                .containsExactly("https://tag.example");
        assertThat(service.assigned("shop")).hasSize(1);
        assertThat(service.sites()).containsExactly("acme", "shop");
        assertThat(service.list().get(1)).isEqualTo(new PlatformSettings.ScriptHost("nolabel", "nolabel",
                "https://nolabel.example", List.of("connect-src")));

        // Everything still works beside them, and the operator's own lines stay in the file.
        service.save("extra", "Extra", "https://extra.example", List.of());
        service.assign("acme", List.of("extra", "tag"));
        assertThat(service.assigned("acme")).extracting(PlatformSettings.ScriptHost::id).containsExactly("tag", "extra");
        assertThat(java.nio.file.Files.readString(external.resolve("platform.yml")))
                .contains("https://*.wild.example", "just-a-word", "Misspelt");
        assertThat(service.remove("wild")).isTrue();
        assertThat(java.nio.file.Files.readString(external.resolve("platform.yml"))).doesNotContain("wild");
        service.save("nosource", "Now right", "https://src.example", List.of());
        assertThat(new ScriptHostService(store()).list()).extracting(PlatformSettings.ScriptHost::id)
                .containsExactly("tag", "nosource", "nolabel", "holes", "extra");
    }

    @Test
    void aBlockOfTheWrongShapeDoesNotTakeTheFileWithIt() throws Exception {
        for (String block : List.of("scriptHosts: {tag: https://tag.example}", "scriptHosts: word",
                "siteScriptHosts: [acme, tag]", "siteScriptHosts: word", "siteScriptHosts: {acme: {tag: true}}",
                "embedHosts: {maps: https://maps.example}", "embedHosts: [[a, b], 3]")) {
            write("nodeName: n1\n" + block + "\n");
            PlatformSettingsStore read = store();
            assertThat(read.get().node()).as(block).contains("n1");
            assertThat(new ScriptHostService(read).list()).as(block).isEmpty();
            assertThat(new ScriptHostService(read).sites()).as(block).isEmpty();
            assertThat(new EmbedHostService(read).list()).as(block).isEmpty();
        }
    }

    @Test
    void anEmbedHostWrittenByHandKeepsWorkingButCarriesNoKeywordAndNoScripts() throws Exception {
        write("""
                embedHosts:
                  - {id: Player, source: "http://player.example/embed", directives: [frame-src, script-src]}
                  - {id: wild, label: W, source: "https://*.cdn.example", directives: img-src}
                  - {id: star, label: S, source: "*", directives: [img-src]}
                  - {id: scheme, label: S, source: "https:", directives: [img-src]}
                  - {id: data, label: D, source: "data:", directives: [img-src]}
                  - {id: self, label: K, source: "'unsafe-inline'", directives: [style-src]}
                  - {id: end, label: E, source: "https://e.example;script-src *", directives: [img-src]}
                  - {id: comma, label: C, source: "https://c.example/a,b", directives: [img-src]}
                  - {id: none, label: N, directives: [img-src]}
                """);
        assertThat(new EmbedHostService(store()).list()).containsExactly(
                new PlatformSettings.EmbedHost("Player", "Player", "http://player.example/embed", List.of("frame-src")),
                new PlatformSettings.EmbedHost("wild", "W", "https://*.cdn.example", List.of("img-src")));
    }

    @Test
    void anAssignmentThatRacesTheSitesDeletionIsNotPutBack() {
        hosts.save("a", "A", "https://a.example", List.of());
        assertThat(hosts.assign("gone", List.of("a"), () -> false)).isFalse();
        assertThat(platform.get().siteScriptHosts()).isEmpty();
        assertThat(hosts.assign("here", List.of("a"), () -> true)).isTrue();
    }
}
