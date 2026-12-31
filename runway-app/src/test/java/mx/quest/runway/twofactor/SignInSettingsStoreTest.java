package mx.quest.runway.twofactor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SignInSettingsStoreTest {

    @TempDir
    Path root;

    private SignInSettingsStore store() {
        StorageProperties props = new StorageProperties();
        props.setExternal(root);
        return new SignInSettingsStore(StorageLayout.from(props), new YamlStore());
    }

    @Test
    void aDamagedFileMeansTheStrictSideUntilASaveWhichKeepsIt() throws Exception {
        Path file = root.resolve("sign-in.yml");
        assertThat(store().platform().required()).isFalse();
        assertThat(store().readable(null)).isTrue();
        Files.writeString(file, "rememberDays: [");
        assertThat(store().readable(null)).isFalse();
        assertThat(store().platform()).isEqualTo(SignInSettings.STRICT);
        assertThat(store().requiredOn("any")).isTrue();
        store().changePlatform(now -> new SignInSettings(false, 7, false));
        assertThat(store().platform().days()).isEqualTo(7);
        assertThat(store().requiredOn("any")).isFalse();
        try (var files = Files.list(root)) {
            assertThat(files.map(f -> f.getFileName().toString())).anyMatch(name -> name.startsWith("sign-in.yml.malformed-"));
        }
    }

    @Test
    void daysOutsideTheRangeAreBroughtInAndADeletedSiteStaysDeleted() throws Exception {
        Files.writeString(root.resolve("sign-in.yml"), "rememberDays: 4000\n");
        assertThat(store().platform().days()).isEqualTo(365);
        Files.writeString(root.resolve("sign-in.yml"), "rememberDays: -3\n");
        assertThat(store().platform().days()).isZero();
        assertThatThrownBy(() -> store().changeSite("gone", now -> new SignInSettings(true, 1, null)))
                .isInstanceOf(IOException.class);
        assertThat(root.resolve("sites/gone")).doesNotExist();
    }
}
