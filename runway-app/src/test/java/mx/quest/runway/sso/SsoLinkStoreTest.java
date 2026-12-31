package mx.quest.runway.sso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.ClusterGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Who is who at a provider: whose links each change touches, and what a damaged file or a deleted site means. */
class SsoLinkStoreTest {

    private static final String ISSUER = "https://idp.example";
    private static final AccountRef ANA = AccountRef.siteUser("shop", "ana-id");
    private static final AccountRef PLATFORM = AccountRef.platform("same-id");

    @TempDir
    Path external;
    private Path siteDir;
    private SsoLinkStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = node();
        siteDir = Files.createDirectories(external.resolve("sites/shop"));
    }

    private SsoLinkStore node() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        return new SsoLinkStore(StorageLayout.from(props), new YamlStore(),
                new StaticListableBeanFactory().getBeanProvider(ClusterGuard.class));
    }

    private static ProvenIdentity person(String subject) {
        return SsoTestPeople.person(ISSUER, subject);
    }

    @ParameterizedTest
    @ValueSource(strings = {"links: [{", "", "# nothing", "--- null\n", "{}\n", "links:\n", "link: []\n", "links:\n-\n",
            "links:\n- id: \"a\"\n  issuer: \"https://idp.example\"\n  subject: \"s\"\n"})
    void aDamagedFileIsAnErrorAndIsNeverWrittenOver(String content) throws Exception {
        store.add(ANA, Realm.TENANT, person("ana"), false, 1);
        Path file = siteDir.resolve(SsoLinkStore.FILE);
        Files.writeString(file, content);
        assertThatThrownBy(() -> store.list("shop")).isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> store.of("shop", Realm.TENANT, ISSUER, "ana")).isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> store.add(ANA, Realm.TENANT, person("other"), false, 1))
                .isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> store.forget(ANA, Realm.TENANT)).isInstanceOf(UncheckedIOException.class);
        assertThat(Files.readString(file)).isEqualTo(content);
        assertThat(store.list(null)).as("the platform's file is another one").isEmpty();
    }

    @Test
    void aDeletedSitesFolderIsNotBroughtBack() throws Exception {
        Files.delete(siteDir);
        assertThatThrownBy(() -> store.add(ANA, Realm.TENANT, person("ana"), true, 1))
                .isInstanceOf(UncheckedIOException.class);
        assertThat(siteDir).doesNotExist();
    }

    /** A platform account and a site superadmin share a file, and one may have the other's id. */
    @Test
    void aLinkIsRemovedFromItsOwnAccountOnly() {
        SsoLinkStore.Link platform = store.add(PLATFORM, Realm.APPLICATION, person("ana"), false, 1).orElseThrow();
        SsoLinkStore.Link superadmin = store.add(PLATFORM, Realm.TENANT, person("ana"), false, 1).orElseThrow();
        assertThat(store.of(null, Realm.APPLICATION, ISSUER, "ana")).containsExactly(platform);
        assertThat(store.of(PLATFORM, Realm.TENANT)).containsExactly(superadmin);

        assertThat(store.remove(PLATFORM, Realm.APPLICATION, superadmin.id())).isFalse();
        assertThat(store.remove(AccountRef.platform("other-id"), Realm.TENANT, superadmin.id())).isFalse();
        assertThat(store.remove(PLATFORM, Realm.TENANT, superadmin.id())).isTrue();
        assertThat(store.list(null)).containsExactly(platform);

        store.add(PLATFORM, Realm.TENANT, person("ana"), false, 1);
        store.forget(PLATFORM, Realm.TENANT);
        assertThat(store.list(null)).containsExactly(platform);
    }

    @Test
    void theSamePersonIsLinkedToAnAccountOnce() {
        SsoLinkStore.Link first = store.add(ANA, Realm.TENANT, person("ana"), true, 1).orElseThrow();
        assertThat(store.add(ANA, Realm.TENANT, person("ana"), true, 2)).contains(first);
        assertThat(store.list("shop")).containsExactly(first);
    }

    @Test
    void anotherNodesChangeIsSeen() {
        SsoLinkStore other = node();
        SsoLinkStore.Link link = store.add(ANA, Realm.TENANT, person("ana"), false, 1).orElseThrow();
        assertThat(other.list("shop")).containsExactly(link);
        other.remove(ANA, Realm.TENANT, link.id());
        assertThat(store.list("shop")).isEqualTo(List.of());
    }
}
