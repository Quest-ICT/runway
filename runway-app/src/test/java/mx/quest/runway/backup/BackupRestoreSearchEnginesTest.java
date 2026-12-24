package mx.quest.runway.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import mx.quest.runway.backup.RestoreOptions.SearchEnginesChoice;
import mx.quest.runway.site.SearchEngines;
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
 * What a restore does with a site's search-engines setting: by default the archive's (visible for an archive taken
 * before the setting existed), or with {@code keep} the site's own, which must survive the archive's {@code site.yml}
 * replacing the live one; the dry run says both; a site created from a backup starts as the archive says.
 */
class BackupRestoreSearchEnginesTest {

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
        sites.save(new Site("alpha", "Alpha", List.of("alpha.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
    }

    @Test
    void theDefaultTakesTheArchivesSetting() throws IOException {
        setting(SearchEngines.HIDDEN);
        byte[] hidden = backup();
        setting(SearchEngines.VISIBLE);
        RestoreReport report = svc.restore("alpha", new ByteArrayInputStream(hidden),
                RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.KEEP));
        assertThat(report.searchEngines()).isEqualTo(new RestoreReport.SearchEnginesOutcome("from-backup", "hidden",
                "hidden"));
        assertThat(current()).isEqualTo(SearchEngines.HIDDEN);

        setting(SearchEngines.VISIBLE);
        byte[] visible = backup();
        setting(SearchEngines.HIDDEN);
        svc.restore("alpha", new ByteArrayInputStream(visible), RestoreOptions.site(RestoreOptions.Users.REPLACE));
        assertThat(current()).as("a site manager's restore takes the archive's setting too").isEqualTo(
                SearchEngines.VISIBLE);
    }

    @Test
    void anArchiveFromBeforeTheSettingRestoresTheSiteVisible() throws IOException {
        setting(SearchEngines.HIDDEN);
        byte[] old = backupWithoutTheKey();
        RestoreReport report = svc.restore("alpha", new ByteArrayInputStream(old),
                RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.KEEP));
        assertThat(report.searchEngines().archive()).isEqualTo("visible");
        assertThat(current()).isEqualTo(SearchEngines.VISIBLE);
    }

    @Test
    void keepHoldsTheSitesSettingAcrossTheArchivesSiteYml() throws IOException {
        // A production archive (no key: visible) restored onto a staging copy that is hidden must stay hidden.
        byte[] production = backupWithoutTheKey();
        setting(SearchEngines.HIDDEN);
        RestoreReport report = svc.restore("alpha", new ByteArrayInputStream(production),
                RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.ARCHIVE)
                        .withSearchEngines(SearchEnginesChoice.KEEP));
        assertThat(report.searchEngines()).isEqualTo(new RestoreReport.SearchEnginesOutcome("keep", "visible",
                "hidden"));
        assertThat(current()).isEqualTo(SearchEngines.HIDDEN);
        assertThat(Files.readString(layout.siteDir("alpha").resolve("site.yml"))).contains("searchEngines: \"hidden\"");

        // And the other way: a hidden archive restored with keep onto a visible site leaves it visible.
        setting(SearchEngines.HIDDEN);
        byte[] hidden = backup();
        setting(SearchEngines.VISIBLE);
        svc.restore("alpha", new ByteArrayInputStream(hidden), RestoreOptions.site(RestoreOptions.Users.REPLACE)
                .withSearchEngines(SearchEnginesChoice.KEEP));
        assertThat(current()).isEqualTo(SearchEngines.VISIBLE);
    }

    @Test
    void aStoredBackupRestoresTheSameWay() throws IOException {
        setting(SearchEngines.VISIBLE);
        String name = svc.create("alpha");
        setting(SearchEngines.HIDDEN);
        RestoreReport kept = svc.restoreStored("alpha", name, RestoreOptions.site(RestoreOptions.Users.REPLACE)
                .withSearchEngines(SearchEnginesChoice.KEEP));
        assertThat(kept.searchEngines().result()).isEqualTo("hidden");
        assertThat(current()).isEqualTo(SearchEngines.HIDDEN);
        svc.restoreStored("alpha", name, RestoreOptions.site(RestoreOptions.Users.REPLACE));
        assertThat(current()).isEqualTo(SearchEngines.VISIBLE);
    }

    @Test
    void theDryRunReportsTheArchiveAndTheOutcomeAndChangesNothing() throws IOException {
        setting(SearchEngines.HIDDEN);
        byte[] hidden = backup();
        setting(SearchEngines.VISIBLE);
        RestoreReport fromBackup = svc.inspect("alpha", new ByteArrayInputStream(hidden),
                RestoreOptions.site(RestoreOptions.Users.REPLACE));
        assertThat(fromBackup.searchEngines()).isEqualTo(new RestoreReport.SearchEnginesOutcome("from-backup",
                "hidden", "hidden"));
        RestoreReport keep = svc.inspect("alpha", new ByteArrayInputStream(hidden),
                RestoreOptions.site(RestoreOptions.Users.REPLACE).withSearchEngines(SearchEnginesChoice.KEEP));
        assertThat(keep.searchEngines()).isEqualTo(new RestoreReport.SearchEnginesOutcome("keep", "hidden",
                "visible"));
        assertThat(current()).isEqualTo(SearchEngines.VISIBLE);

        RestoreReport old = svc.inspect("alpha", new ByteArrayInputStream(backupWithoutTheKey()),
                RestoreOptions.site(RestoreOptions.Users.REPLACE));
        assertThat(old.searchEngines().archive()).isEqualTo("visible");
    }

    @Test
    void aSiteCreatedFromABackupStartsAsTheArchiveSays() throws IOException {
        setting(SearchEngines.HIDDEN);
        byte[] hidden = backup();
        RestoreReport dry = svc.inspectCreate("copy", List.of("copy.test"), new ByteArrayInputStream(hidden),
                RestoreOptions.Users.NONE);
        assertThat(dry.searchEngines()).isEqualTo(new RestoreReport.SearchEnginesOutcome("from-backup", "hidden",
                "hidden"));
        RestoreReport created = svc.createFromBackup("copy", "Copy", List.of("copy.test"),
                new ByteArrayInputStream(hidden), RestoreOptions.Users.NONE);
        assertThat(created.searchEngines().result()).isEqualTo("hidden");
        sites.evict("copy");
        assertThat(sites.find("copy").orElseThrow().searchEngines()).isEqualTo(SearchEngines.HIDDEN);

        svc.createFromBackup("copy2", "Copy", List.of("copy2.test"), new ByteArrayInputStream(backupWithoutTheKey()),
                RestoreOptions.Users.NONE);
        sites.evict("copy2");
        assertThat(sites.find("copy2").orElseThrow().searchEngines()).isEqualTo(SearchEngines.VISIBLE);
    }

    @Test
    void aSiteCreatedHiddenStartsHiddenWhateverTheArchiveSays() throws IOException {
        byte[] visible = backup();
        RestoreReport dry = svc.inspectCreate("stage", List.of("stage.test"), new ByteArrayInputStream(visible),
                RestoreOptions.Users.NONE, SearchEnginesChoice.HIDDEN);
        assertThat(dry.searchEngines()).isEqualTo(new RestoreReport.SearchEnginesOutcome("hidden", "visible",
                "hidden"));
        assertThat(sites.exists("stage")).as("a dry run creates nothing").isFalse();
        RestoreReport created = svc.createFromBackup("stage", "Stage", List.of("stage.test"),
                new ByteArrayInputStream(visible), RestoreOptions.Users.NONE, SearchEnginesChoice.HIDDEN);
        assertThat(created.searchEngines()).isEqualTo(dry.searchEngines());
        sites.evict("stage");
        assertThat(sites.find("stage").orElseThrow().searchEngines()).isEqualTo(SearchEngines.HIDDEN);
    }

    /**
     * With {@code keep}, the site's setting is written into the staged record before the swap, so the restored site
     * is never served with the archive's setting, not even for a moment; the archive's value is still reported.
     */
    @Test
    void keepWritesTheSettingIntoTheStagedRecordBeforeTheSwap(@org.junit.jupiter.api.io.TempDir Path staging)
            throws IOException {
        Path file = staging.resolve("site.yml");
        Files.copy(layout.siteDir("alpha").resolve("site.yml"), file); // visible, as the archive says
        Site live = sites.find("alpha").orElseThrow().withSearchEngines(SearchEngines.HIDDEN);
        assertThat(BackupService.keepSearchEngines(staging, live)).isEqualTo(SearchEngines.VISIBLE);
        assertThat(Files.readString(file)).contains("searchEngines: \"hidden\"");
        Files.writeString(file, "not: [valid");
        assertThat(BackupService.keepSearchEngines(staging, live)).as("unreadable: left as it is").isNull();
    }

    @Test
    void eachFlowRefusesTheOtherFlowsChoice() throws IOException {
        byte[] archive = backup();
        assertThatThrownBy(() -> svc.createFromBackup("x", "X", List.of("x.test"), new ByteArrayInputStream(archive),
                RestoreOptions.Users.NONE, SearchEnginesChoice.KEEP)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> svc.inspectCreate("x", List.of("x.test"), new ByteArrayInputStream(archive),
                RestoreOptions.Users.NONE, SearchEnginesChoice.KEEP)).isInstanceOf(IllegalArgumentException.class);
        assertThat(sites.exists("x")).isFalse();
        setting(SearchEngines.VISIBLE);
        assertThatThrownBy(() -> svc.restore("alpha", new ByteArrayInputStream(archive),
                new RestoreOptions(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.KEEP, true,
                        SearchEnginesChoice.HIDDEN))).isInstanceOf(IllegalArgumentException.class);
        assertThat(current()).as("nothing was restored").isEqualTo(SearchEngines.VISIBLE);
        assertThatThrownBy(() -> svc.inspect("alpha", new ByteArrayInputStream(archive),
                new RestoreOptions(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.KEEP, true,
                        SearchEnginesChoice.HIDDEN))).as("its dry run the same")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theChoiceParsesItsThreeKeysOnly() {
        assertThat(SearchEnginesChoice.parse("from-backup")).contains(SearchEnginesChoice.FROM_BACKUP);
        assertThat(SearchEnginesChoice.parse(" KEEP ")).contains(SearchEnginesChoice.KEEP);
        assertThat(SearchEnginesChoice.parse("Hidden")).contains(SearchEnginesChoice.HIDDEN);
        assertThat(SearchEnginesChoice.parse("from_backup")).isEmpty();
        assertThat(SearchEnginesChoice.parse(null)).isEmpty();
        assertThat(new RestoreOptions(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.KEEP, false, null)
                .searchEngines()).isEqualTo(SearchEnginesChoice.FROM_BACKUP);
    }

    // --- helpers ---

    private void setting(SearchEngines value) {
        sites.evict("alpha");
        sites.save(sites.find("alpha").orElseThrow().withSearchEngines(value));
    }

    private SearchEngines current() {
        sites.evict("alpha");
        return sites.find("alpha").orElseThrow().searchEngines();
    }

    private byte[] backup() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        svc.backup("alpha", out);
        return out.toByteArray();
    }

    /** An archive whose site.yml has no searchEngines key, as every archive taken before 1.5.0. */
    private byte[] backupWithoutTheKey() throws IOException {
        Path file = layout.siteDir("alpha").resolve("site.yml");
        String before = Files.readString(file);
        String stripped = before.lines().filter(line -> !line.startsWith("searchEngines:"))
                .reduce("", (a, b) -> a + b + "\n");
        assertThat(stripped).doesNotContain("searchEngines");
        Files.writeString(file, stripped);
        sites.evict("alpha");
        try {
            return backup();
        } finally {
            Files.writeString(file, before);
            sites.evict("alpha");
        }
    }
}
