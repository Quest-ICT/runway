package mx.quest.runway.sso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.ClusterGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** The providers' file: what it means while it is damaged, and that a damaged one is never written over. */
class SsoSettingsStoreTest {

    private static final SsoSettings ONE = new SsoSettings(List.of(new SsoSettings.Provider("entra", "Entra",
            "https://idp.example", "client", "ENC(x)", true, false,
            List.of(new SsoSettings.Use("shop", true, true, null, false)))));

    @TempDir
    Path external;
    private Path file;
    private SsoSettingsStore store;

    @BeforeEach
    void setUp() {
        store = node();
        file = external.resolve(SsoSettingsStore.FILE);
    }

    private SsoSettingsStore node() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        return new SsoSettingsStore(StorageLayout.from(props), new YamlStore(),
                new StaticListableBeanFactory().getBeanProvider(ClusterGuard.class));
    }

    @Test
    void withoutAFileThereAreNoProvidersAndAChangeMakesIt() {
        assertThat(store.current()).isEqualTo(SsoSettings.NONE);
        assertThat(store.readable()).isTrue();
        store.change(before -> before);
        assertThat(file).doesNotExist();
        assertThat(store.change(before -> ONE)).isEqualTo(ONE);
        assertThat(store.current()).isEqualTo(ONE);
        assertThat(node().current()).isEqualTo(ONE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"providers: [{", "", "# nothing", "--- null\n", "{}\n", "providers:\n", "provider: []\n",
            "providers:\n-\n", "providers:\n- id: \"../x\"\n",
            "providers:\n- id: \"a\"\n  uses:\n  - signIn: true\n", "providers:\n- id: \"a\"\n- id: \"a\"\n"})
    void aDamagedFileMeansNoSingleSignOnAndIsNeverWrittenOver(String content) throws Exception {
        store.change(before -> ONE);
        assertThat(store.current().requiredOn("shop")).isTrue();
        Files.writeString(file, content);
        for (SsoSettingsStore node : List.of(store, node())) {
            assertThat(node.readable()).isFalse();
            assertThat(node.current()).as("passwords are accepted").isEqualTo(SsoSettings.NONE);
            assertThatThrownBy(() -> node.change(before -> ONE)).isInstanceOf(UncheckedIOException.class);
        }
        assertThat(Files.readString(file)).isEqualTo(content);
    }

    @Test
    void anotherNodesChangeIsSeen() {
        store.change(before -> ONE);
        assertThat(store.current()).isEqualTo(ONE);
        node().change(before -> SsoSettings.NONE);
        assertThat(store.current()).isEqualTo(SsoSettings.NONE);
    }
}
