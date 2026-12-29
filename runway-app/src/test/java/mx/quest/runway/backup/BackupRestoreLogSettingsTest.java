package mx.quest.runway.backup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import mx.quest.runway.log.LogProperties;
import mx.quest.runway.log.SiteLogConfig;
import mx.quest.runway.log.SiteLogConfigService;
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
 * A restore keeps the site's log settings with its logs: a backup must not decide how much of the audit log the next
 * daily clean-up deletes, whoever took it and wherever.
 */
class BackupRestoreLogSettingsTest {

    @TempDir
    Path external;
    private StorageLayout layout;
    private SiteStore sites;
    private BackupService svc;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        props.setBackups(external.resolve("backups"));
        layout = StorageLayout.from(props);
        sites = new SiteStore(layout, new YamlStore());
        svc = new BackupService(layout, sites, new BackupParticipantRegistry(List.of()), event -> { });
        sites.save(new Site("alpha", "alpha", List.of("alpha.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
    }

    private Path settings() {
        return layout.siteDir("alpha").resolve("log.yml");
    }

    private void retention(Integer days) throws IOException {
        Files.deleteIfExists(settings());
        if (days != null) {
            Files.writeString(settings(), "retentionDays: " + days + "\n");
        }
    }

    private byte[] backupWith(Integer days) throws IOException {
        retention(days);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        svc.backup("alpha", out);
        return out.toByteArray();
    }

    @Test
    void everyRestoreKeepsTheSitesOwnAndSaysSo() throws IOException {
        for (Integer archived : new Integer[] {1, null}) {
            byte[] archive = backupWith(archived);
            for (RestoreOptions options : List.of(RestoreOptions.site(RestoreOptions.Users.REPLACE),
                    RestoreOptions.platform(RestoreOptions.Users.KEEP, RestoreOptions.Routing.KEEP),
                    RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.ARCHIVE))) {
                retention(90);
                RestoreReport dry = svc.inspect("alpha", new ByteArrayInputStream(archive), options);
                RestoreReport real = svc.restore("alpha", new ByteArrayInputStream(archive), options);
                assertThat(Files.readString(settings())).isEqualTo("retentionDays: 90\n");
                assertThat(real.warnings()).isEqualTo(dry.warnings()).anyMatch(w -> w.contains("log settings")
                        && w.contains("90 days") && w.contains(archived == null ? "30 days," : "kept 1 day,"));
            }
        }
    }

    @Test
    void aSiteOnTheDefaultsStaysOnThem() throws IOException {
        byte[] archive = backupWith(1);
        retention(null);
        svc.restore("alpha", new ByteArrayInputStream(archive), RestoreOptions.site(RestoreOptions.Users.REPLACE));
        assertThat(settings()).doesNotExist();
    }

    @Test
    void nothingIsSaidWhenBothAreTheSame() throws IOException {
        byte[] archive = backupWith(30);
        retention(null);
        assertThat(svc.restore("alpha", new ByteArrayInputStream(archive),
                RestoreOptions.site(RestoreOptions.Users.REPLACE)).warnings()).isEmpty();
    }

    @Test
    void theAuditLogOutlivesTheNextCleanUp() throws IOException {
        byte[] archive = backupWith(1);
        retention(90);
        Path old = layout.siteDir("alpha").resolve("logs/audit-" + LocalDate.now().minusDays(60) + ".log");
        Files.createDirectories(old.getParent());
        Files.writeString(old, "line\n");
        svc.restore("alpha", new ByteArrayInputStream(archive), RestoreOptions.site(RestoreOptions.Users.REPLACE));
        SiteLogConfig now = new SiteLogConfigService(layout, new YamlStore()).get("alpha");
        assertThat(now.effectiveRetentionDays(new LogProperties().getMaxRetentionDays())).isEqualTo(90);
        assertThat(old).exists();
    }

    /** A new site has no logs to lose: it starts with what the archive says. */
    @Test
    void aNewSiteTakesTheArchives() throws IOException {
        byte[] archive = backupWith(7);
        svc.createFromBackup("gamma", null, List.of("gamma.test"), new ByteArrayInputStream(archive),
                RestoreOptions.Users.REPLACE);
        assertThat(Files.readString(layout.siteDir("gamma").resolve("log.yml"))).contains("7");
    }
}
