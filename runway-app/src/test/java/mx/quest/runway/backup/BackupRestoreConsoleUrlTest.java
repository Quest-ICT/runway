package mx.quest.runway.backup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A site's console address in a restore: routing like its hosts, never dropped quietly, never on a host in use. The dry
 * run and the restore say the same.
 */
class BackupRestoreConsoleUrlTest {

    private static final RestoreOptions KEEP =
            RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.KEEP);
    private static final RestoreOptions ARCHIVE =
            RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.ARCHIVE);

    @TempDir
    Path external;
    private SiteStore sites;
    private BackupService svc;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        props.setBackups(external.resolve("backups"));
        StorageLayout layout = StorageLayout.from(props);
        sites = new SiteStore(layout, new YamlStore());
        svc = new BackupService(layout, sites, new BackupParticipantRegistry(List.of()), event -> { });
    }

    private void save(String id, String console, String... hosts) {
        sites.save(new Site(id, id, List.of(hosts), Locale.ENGLISH, List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE)
                .withConsoleUrl(console));
    }

    private byte[] backup() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        svc.backup("alpha", out);
        return out.toByteArray();
    }

    private String restored(byte[] archive, RestoreOptions options, boolean warns) throws IOException {
        RestoreReport dry = svc.inspect("alpha", in(archive), options);
        RestoreReport real = svc.restore("alpha", in(archive), options);
        assertThat(real.routing()).isEqualTo(dry.routing());
        assertThat(real.warnings()).isEqualTo(dry.warnings());
        assertThat(real.warnings().stream().anyMatch(w -> w.contains("console address"))).isEqualTo(warns);
        sites.evict("alpha");
        String now = sites.find("alpha").orElseThrow().consoleUrl();
        assertThat(real.routing().consoleUrl()).isEqualTo(now);
        return now;
    }

    private static InputStream in(byte[] bytes) {
        return new ByteArrayInputStream(bytes);
    }

    @Test
    void keptRoutingKeepsTheSitesOwn() throws IOException {
        save("alpha", "https://old.alpha.test", "alpha.test");
        byte[] archive = backup();
        save("alpha", "https://new.alpha.test", "alpha.test");
        assertThat(restored(archive, KEEP, false)).isEqualTo("https://new.alpha.test");
        assertThat(restored(archive, RestoreOptions.site(RestoreOptions.Users.REPLACE), false))
                .isEqualTo("https://new.alpha.test");
        save("alpha", null, "alpha.test");
        assertThat(restored(archive, KEEP, false)).isNull();
    }

    @Test
    void theArchivesRoutingBringsItsAddress() throws IOException {
        save("alpha", "https://old.alpha.test", "alpha.test");
        byte[] archive = backup();
        save("alpha", "https://new.alpha.test", "alpha.test");
        assertThat(restored(archive, ARCHIVE, false)).isEqualTo("https://old.alpha.test");
    }

    @Test
    void anArchiveWithoutOneDoesNotPutTheConsoleBackOnThePublicHosts() throws IOException {
        save("alpha", null, "alpha.test");
        byte[] archive = backup();
        save("alpha", "https://new.alpha.test", "alpha.test");
        assertThat(restored(archive, ARCHIVE, false)).isEqualTo("https://new.alpha.test");
    }

    @Test
    void anAddressInUseIsNotTaken() throws IOException {
        save("alpha", "https://admin.test", "alpha.test");
        byte[] archive = backup();
        save("alpha", null, "alpha.test");
        save("beta", null, "beta.test", "admin.test");
        assertThat(restored(archive, ARCHIVE, true)).isNull();
        save("alpha", "https://new.alpha.test", "alpha.test");
        assertThat(restored(archive, ARCHIVE, false)).as("the site's own, instead").isEqualTo("https://new.alpha.test");

        save("beta", null, "beta.test");
        save("alpha", null, "alpha.test", "own.test");
        byte[] hosts = backup();
        save("alpha", "https://own.test", "alpha.test");
        assertThat(restored(hosts, ARCHIVE, true)).as("the archive's pages are on it").isNull();
        assertThat(sites.find("alpha").orElseThrow().hosts()).containsExactly("alpha.test", "own.test");
    }

    @Test
    void aNewSiteStartsWithoutOne() throws IOException {
        save("alpha", "https://admin.alpha.test", "alpha.test");
        RestoreReport report = svc.createFromBackup("gamma", null, List.of("gamma.test"), in(backup()),
                RestoreOptions.Users.REPLACE);
        assertThat(report.routing().consoleUrl()).isNull();
        assertThat(sites.find("gamma").orElseThrow().separateConsole()).isFalse();
    }

    /** An archive is its uploader's to write: a host spelled so that only the resolver recognises it is still taken. */
    @Test
    void aHostOfTheArchiveIsReadAsTheResolverReadsIt() throws IOException {
        save("beta", "https://admin.beta.test", "beta.test");
        for (String spelled : List.of("admin.beta.test:443", "ADMIN.BETA.TEST", " admin.beta.test. ", "beta.test:8080")) {
            save("alpha", null, "alpha.test", spelled);
            byte[] archive = backup();
            save("alpha", null, "alpha.test");
            RestoreReport dry = svc.inspect("alpha", in(archive), ARCHIVE);
            RestoreReport real = svc.restore("alpha", in(archive), ARCHIVE);
            assertThat(real.routing()).as(spelled).isEqualTo(dry.routing());
            assertThat(real.routing().hosts()).as(spelled).containsExactly("alpha.test");
            assertThat(real.routing().released()).as(spelled).hasSize(1);
            assertThat(real.warnings()).isEqualTo(dry.warnings()).anyMatch(w -> w.contains("another site"));
        }
    }

    /** A name given before the rules, or by hand: the resolver serves it, so a restore must not take the site off it. */
    @Test
    void aNameTheSiteAnswersOnNowStaysWhateverItsForm() throws IOException {
        sites.save(new Site("alpha", "alpha", List.of("my_site.internal"), Locale.ENGLISH, List.of(Locale.ENGLISH),
                "http://my_site.internal", SiteStatus.ACTIVE));
        byte[] archive = backup();
        RestoreReport real = svc.restore("alpha", in(archive), ARCHIVE);
        assertThat(real.routing().hosts()).containsExactly("my_site.internal");
        assertThat(real.routing().baseUrl()).isEqualTo("http://my_site.internal");
        save("alpha", null, "alpha.test");
        assertThat(svc.restore("alpha", in(archive), ARCHIVE).routing().hosts()).as("nothing new comes in").isEmpty();
    }

    @Test
    void whatIsNoAddressIsLeftOutAndSaidSo() throws IOException {
        sites.save(new Site("alpha", "alpha", List.of("Alpha.test:8080", "alpha.test", "not a host", "*.alpha.test"),
                Locale.ENGLISH, List.of(Locale.ENGLISH), "https://alpha.test/path", SiteStatus.ACTIVE));
        byte[] archive = backup();
        save("alpha", null, "alpha.test");
        RestoreReport dry = svc.inspect("alpha", in(archive), ARCHIVE);
        RestoreReport real = svc.restore("alpha", in(archive), ARCHIVE);
        assertThat(real.warnings()).isEqualTo(dry.warnings()).anyMatch(w -> w.contains("*.alpha.test"))
                .anyMatch(w -> w.contains("base URL (https://alpha.test/path)"));
        assertThat(real.routing()).isEqualTo(dry.routing());
        assertThat(real.routing().hosts()).containsExactly("alpha.test");
        assertThat(real.routing().baseUrl()).isNull();
    }
}
