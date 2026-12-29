package mx.quest.runway.site;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import mx.quest.runway.event.HostWriteScope;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A site's small settings file: two changes at once both survive, a change is announced once and only when there was one,
 * and a file that cannot be read neither resets the site nor is written over without a copy.
 */
class SiteSettingsFileTest {

    /** Two settings, so that a change of one can lose the other. */
    record Pair(String a, String b) {
        static final Pair NONE = new Pair(null, null);
    }

    @TempDir
    Path external;
    private Path path;
    private StorageLayout layout;
    private final AtomicLong clock = new AtomicLong();
    private final List<Object> events = new ArrayList<>();
    private SiteSettingsFile<Pair> file;

    @BeforeEach
    void setUp() throws IOException {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        layout = StorageLayout.from(props);
        path = Files.createDirectories(layout.siteDir("acme")).resolve("pair.yml");
        file = node();
    }

    private SiteSettingsFile<Pair> node() {
        return new SiteSettingsFile<>("pair.yml", layout, new YamlStore(), Pair.NONE,
                SiteSettingsFile.Format.of(Pair.class), events::add, clock::get);
    }

    private List<Path> copies() throws IOException {
        try (Stream<Path> files = Files.list(path.getParent())) {
            return files.filter(f -> YamlStore.isSetAside(f.getFileName().toString())).toList();
        }
    }

    @Test
    void aChangeIsAnnouncedOnceAndNoChangeIsNot() throws IOException {
        assertThat(file.change("acme", now -> new Pair("1", now.b())).written()).isTrue();
        assertThat(events).containsExactly(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED));
        assertThat(file.change("acme", now -> new Pair("1", now.b())).written()).isFalse();
        assertThat(file.change("acme", now -> now).written()).isFalse();
        assertThatThrownBy(() -> file.change("acme", now -> {
            throw new IllegalArgumentException("refused");
        })).hasMessage("refused");
        assertThat(events).hasSize(1);
        assertThat(file.get("acme")).isEqualTo(new Pair("1", null));
    }

    @Test
    void listenersRunInsideAWriteScopeAndPluginsAfterIt() throws IOException {
        List<Integer> depths = new ArrayList<>();
        SiteSettingsFile<Pair> scoped = new SiteSettingsFile<>("pair.yml", layout, new YamlStore(), Pair.NONE,
                SiteSettingsFile.Format.of(Pair.class), event -> depths.add(HostWriteScope.depth()), clock::get);
        scoped.change("acme", now -> new Pair("1", "2"));
        assertThat(depths).containsExactly(1);
        assertThat(HostWriteScope.depth()).isZero();
    }

    @Test
    void changesOfDifferentSettingsAtOnceAllSurvive() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 25; round++) {
                String value = String.valueOf(round);
                Future<?> one = pool.submit(() -> file.change("acme", now -> new Pair(value, now.b())));
                Future<?> two = pool.submit(() -> file.change("acme", now -> new Pair(now.a(), value)));
                one.get();
                two.get();
                assertThat(file.get("acme")).isEqualTo(new Pair(value, value));
            }
        }
    }

    @Test
    void anotherNodeSeesTheChangeWithTheEventAndBuildsOnTheFileWithoutIt() throws IOException {
        SiteSettingsFile<Pair> peer = node();
        assertThat(peer.get("acme")).isSameAs(Pair.NONE);
        file.change("acme", now -> new Pair("1", null));
        assertThat(peer.get("acme")).isSameAs(Pair.NONE);
        peer.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.SUSPENDED));
        assertThat(peer.get("acme")).as("suspending touches no settings").isSameAs(Pair.NONE);
        peer.onSiteChanged(new SiteChangedEvent("other", SiteChangedEvent.Kind.UPDATED));
        assertThat(peer.get("acme")).as("another site's change").isSameAs(Pair.NONE);
        peer.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED));
        assertThat(peer.get("acme")).isEqualTo(new Pair("1", null));

        file.change("acme", now -> new Pair("2", now.b())); // the peer hears nothing of this one
        peer.change("acme", now -> new Pair(now.a(), "3"));
        assertThat(node().get("acme")).isEqualTo(new Pair("2", "3"));
    }

    @Test
    void whileTheFileCannotBeReadTheLastValueAppliesAndItIsTriedAgain() throws IOException {
        file.change("acme", now -> new Pair("1", "2"));
        Pair good = file.get("acme");
        Files.writeString(path, "a: 1\n\tb: 2\n");
        file.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED));

        assertThat(file.reading("acme")).isEqualTo(new SiteSettingsFile.Reading<>(good, false, true));
        assertThat(node().reading("acme")).as("a node that never read it").isEqualTo(
                new SiteSettingsFile.Reading<>(Pair.NONE, false, false));

        Files.writeString(path, "a: repaired\n");
        assertThat(file.get("acme")).as("not at every request").isEqualTo(good);
        clock.addAndGet(SiteSettingsFile.RETRY_NANOS);
        assertThat(file.reading("acme")).isEqualTo(new SiteSettingsFile.Reading<>(new Pair("repaired", null), true,
                true));
    }

    @Test
    void anUnreadableFileIsKeptBesideTheOneThatReplacesIt() throws IOException {
        file.change("acme", now -> new Pair("1", "2"));
        String broken = "a: 1\n\tb: 2\n";
        Files.writeString(path, broken);

        assertThat(file.change("acme", now -> now).written()).as("nothing to change").isFalse();
        assertThat(Files.readString(path)).isEqualTo(broken);
        assertThat(copies()).isEmpty();

        assertThat(file.change("acme", now -> new Pair("9", now.b())).written()).isTrue();
        assertThat(node().get("acme")).as("the setting not named is the last one known").isEqualTo(new Pair("9", "2"));
        assertThat(copies()).singleElement().satisfies(copy -> assertThat(Files.readString(copy)).isEqualTo(broken));
    }

    @Test
    void savingTheSameValuesRepairsAnUnreadableFile() throws IOException {
        file.change("acme", now -> new Pair("1", "2"));
        Files.writeString(path, "{");
        assertThat(file.change("acme", now -> new Pair("1", "2")).written()).isTrue();
        assertThat(node().reading("acme").readable()).isTrue();
    }

    @Test
    void aRestoredOrNewSiteNeverGetsThePreviousOnesValues() throws IOException {
        file.change("acme", now -> new Pair("1", "2"));
        Files.writeString(path, "{");
        file.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.RESTORED));
        assertThat(file.reading("acme")).isEqualTo(new SiteSettingsFile.Reading<>(Pair.NONE, false, false));
    }

    @Test
    void anEmptiedFileSetsNothing() throws IOException {
        file.change("acme", now -> new Pair("1", "2"));
        for (String blank : List.of("", "\n\n", "# a: 1\n")) {
            Files.writeString(path, blank);
            assertThat(file.reread("acme")).as(blank).isEqualTo(new SiteSettingsFile.Reading<>(Pair.NONE, true, true));
        }
        assertThat(file.get("../etc")).isSameAs(Pair.NONE);
    }
}
