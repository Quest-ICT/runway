package mx.quest.runway.sso;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import mx.quest.runway.event.ClusterReplay;
import mx.quest.runway.i18n.SiteMessagesStore;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.site.SiteLifecycleService;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/** A site starts without what an earlier site with its id did with the providers. By the real lifecycle and its events. */
class SsoSiteMaintenanceTest {

    private static final SsoSettings.Creation RULE = new SsoSettings.Creation("groups", "agency-x", "ADMIN");

    @TempDir
    Path external;
    private AnnotationConfigApplicationContext context;
    private SsoSettingsStore settings;
    private SiteLifecycleService lifecycle;

    @BeforeEach
    void start() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        context = new AnnotationConfigApplicationContext();
        context.registerBean(StorageLayout.class, () -> layout);
        context.registerBean(YamlStore.class, YamlStore::new);
        context.register(SsoSettingsStore.class, SsoSiteMaintenance.class);
        context.refresh();
        settings = context.getBean(SsoSettingsStore.class);
        lifecycle = new SiteLifecycleService(new SiteStore(layout, new YamlStore()), layout, context,
                new SiteMessagesStore(layout));
    }

    @AfterEach
    void stop() {
        context.close();
    }

    @Test
    void aDeletedSiteTakesOnlyItsOwnUsesWithIt() {
        create("shop");
        save("shop", "blog", SsoSettings.PLATFORM);
        lifecycle.delete("shop");
        assertThat(settings.current()).isEqualTo(settings("blog", SsoSettings.PLATFORM));
    }

    /** Left by a release that does not know the file, or by a deletion made while it could not be read. */
    @Test
    void aNewSiteDoesNotGetWhatAnEarlierOneLeft() {
        save("shop", "blog");
        create("shop");
        assertThat(settings.current()).isEqualTo(settings("blog"));

        save("copy", "blog");
        context.publishEvent(SiteChangedEvent.createdFromBackup("copy"));
        assertThat(settings.current()).isEqualTo(settings("blog"));
    }

    @Test
    void otherChangesOfASiteLeaveItsUses() {
        create("shop");
        save("shop");
        lifecycle.suspend("shop");
        lifecycle.resume("shop");
        context.publishEvent(new SiteChangedEvent("shop", SiteChangedEvent.Kind.RESTORED));
        assertThat(settings.current()).isEqualTo(settings("shop"));
    }

    @Test
    void aDamagedFileIsLeftAsItIs() throws Exception {
        create("shop");
        Path file = external.resolve(SsoSettingsStore.FILE);
        Files.writeString(file, "providers: [{");
        lifecycle.delete("shop");
        create("shop");
        assertThat(file).hasContent("providers: [{");
    }

    @Test
    void aRelayedEventIsLeftToTheNodeWhereItHappened() {
        save("shop");
        for (SiteChangedEvent.Kind kind : List.of(SiteChangedEvent.Kind.DELETED, SiteChangedEvent.Kind.CREATED)) {
            ClusterReplay.run(() -> context.publishEvent(new SiteChangedEvent("shop", kind)));
        }
        assertThat(settings.current()).isEqualTo(settings("shop"));
    }

    private void create(String site) {
        lifecycle.create(site, site, List.of(), Locale.ENGLISH, List.of(Locale.ENGLISH), null);
    }

    private void save(String... consoles) {
        settings.change(before -> settings(consoles));
    }

    private static SsoSettings settings(String... consoles) {
        return new SsoSettings(List.of(new SsoSettings.Provider("entra", "Entra", "https://idp.example", "client", "ENC(x)",
                true, false, java.util.Arrays.stream(consoles)
                        .map(console -> new SsoSettings.Use(console, true, true, RULE, true)).toList())));
    }
}
