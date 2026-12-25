package mx.quest.runway.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
                "hidden", "visible"));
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
                "hidden", "hidden"));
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
                "hidden", "hidden", "visible"));
        RestoreReport keep = svc.inspect("alpha", new ByteArrayInputStream(hidden),
                RestoreOptions.site(RestoreOptions.Users.REPLACE).withSearchEngines(SearchEnginesChoice.KEEP));
        assertThat(keep.searchEngines()).isEqualTo(new RestoreReport.SearchEnginesOutcome("keep", "hidden",
                "visible", "visible"));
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
     * What is kept is in the record from the swap on: nothing is written to {@code site.yml} after it, so neither a
     * request nor a failure in between ever meets the archive's setting, hosts or state.
     */
    @Test
    void theRecordIsFinalWhenTheFolderIsSwappedIn() throws IOException {
        byte[] archive = backup(); // visible, active, alpha.test
        sites.save(sites.find("alpha").orElseThrow().withSearchEngines(SearchEngines.HIDDEN)
                .withHosts(List.of("staging.test")).withStatus(SiteStatus.SUSPENDED));
        SiteStore readOnly = new SiteStore(layout, new YamlStore()) {
            @Override
            public void save(Site site) {
                throw new AssertionError("site.yml is written after the swap");
            }
        };
        List<String> seen = new java.util.ArrayList<>();
        BackupService service = new BackupService(layout, readOnly, new BackupParticipantRegistry(List.of()), event -> {
            try {
                seen.add(Files.readString(layout.siteDir("alpha").resolve("site.yml")));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        service.restore("alpha", new ByteArrayInputStream(archive), RestoreOptions.site(RestoreOptions.Users.REPLACE)
                .withSearchEngines(SearchEnginesChoice.KEEP));
        assertThat(seen).singleElement().asString().contains("searchEngines: \"hidden\"", "staging.test", "SUSPENDED")
                .doesNotContain("alpha.test");
        service.createFromBackup("copy", "Copy", List.of("copy.test"), new ByteArrayInputStream(archive),
                RestoreOptions.Users.NONE, SearchEnginesChoice.HIDDEN);
        assertThat(seen).hasSize(2);
        assertThat(sites.find("copy").orElseThrow().id()).isEqualTo("copy");
    }

    /** Unpacking a large archive takes minutes; what the platform changes meanwhile is what a restore keeps. */
    @Test
    void whatIsKeptIsReadAtTheSwapNotBeforeTheArchiveIsUnpacked() throws IOException {
        byte[] archive = backup();
        sites.save(new Site("bravo", "Bravo", List.of("bravo.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
        InputStream slow = whenRead(archive, () -> {
            sites.update("alpha", site -> site.withSearchEngines(SearchEngines.HIDDEN).withHosts(List.of("new.test"))
                    .withStatus(SiteStatus.SUSPENDED));
            sites.update("bravo", site -> site.withHosts(List.of("bravo.test", "alpha.test"))); // given to bravo
        });
        RestoreReport report = svc.restore("alpha", slow, RestoreOptions.site(RestoreOptions.Users.REPLACE)
                .withSearchEngines(SearchEnginesChoice.KEEP));
        sites.evict("alpha");
        Site restored = sites.find("alpha").orElseThrow();
        assertThat(restored.searchEngines()).isEqualTo(SearchEngines.HIDDEN);
        assertThat(restored.hosts()).containsExactly("new.test");
        assertThat(restored.status()).isEqualTo(SiteStatus.SUSPENDED);
        assertThat(report.routing().hosts()).containsExactly("new.test");
        assertThat(report.searchEngines().before()).isEqualTo("hidden");
    }

    @Test
    void aSiteDeletedWhileItsBackupIsUnpackedStaysDeleted() throws IOException {
        byte[] archive = backup();
        InputStream slow = whenRead(archive, () -> {
            try (var files = Files.walk(layout.siteDir("alpha"))) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            sites.evict("alpha");
        });
        assertThatThrownBy(() -> svc.restore("alpha", slow, RestoreOptions.platform(RestoreOptions.Users.REPLACE,
                RestoreOptions.Routing.ARCHIVE))).isInstanceOf(IOException.class).hasMessageContaining("deleted");
        assertThat(sites.exists("alpha")).isFalse();
    }

    /** The copy a restore replaced is never the site again: not when a listener fails, nor after the site is deleted. */
    @Test
    void theReplacedCopyDoesNotComeBack() throws IOException {
        byte[] archive = backup();
        BackupService failing = new BackupService(layout, sites, new BackupParticipantRegistry(List.of()), event -> {
            throw new IllegalStateException("a listener failed");
        });
        assertThatThrownBy(() -> failing.restore("alpha", new ByteArrayInputStream(archive),
                RestoreOptions.site(RestoreOptions.Users.REPLACE))).isInstanceOf(IllegalStateException.class);
        Path work = layout.sites().resolve(BackupService.WORK_DIR).resolve("alpha");
        assertThat(work).doesNotExist();

        // As when its logs could not be carried over: the copy waits in the work folder, and then the site is deleted.
        Files.createDirectories(work.resolve("old"));
        Files.copy(layout.siteDir("alpha").resolve("site.yml"), work.resolve("old").resolve("site.yml"));
        try (var files = Files.walk(layout.siteDir("alpha"))) {
            for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
        sites.evict("alpha");
        svc.onSiteDeleted(new mx.quest.runway.site.SiteChangedEvent("alpha",
                mx.quest.runway.site.SiteChangedEvent.Kind.DELETED));
        new BackupRestoreRecovery(layout).recover(); // the next start
        assertThat(sites.exists("alpha")).isFalse();
    }

    @Test
    void aRestoreThatMakesAHiddenSiteVisibleSaysSo() throws IOException {
        byte[] visible = backup();
        setting(SearchEngines.HIDDEN);
        RestoreOptions options = RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.ARCHIVE);
        RestoreReport dry = svc.inspect("alpha", new ByteArrayInputStream(visible), options);
        assertThat(dry.searchEngines().exposed()).isTrue();
        assertThat(dry.warnings()).anyMatch(warning -> warning.contains("visible to them again"));
        RestoreReport real = svc.restore("alpha", new ByteArrayInputStream(visible), options);
        assertThat(real.searchEngines()).isEqualTo(dry.searchEngines());
        assertThat(real.warnings()).isEqualTo(dry.warnings());
        assertThat(svc.restore("alpha", new ByteArrayInputStream(visible), options).warnings())
                .as("visible before and after").isEmpty();
    }

    /**
     * An archive whose {@code site.yml} is YAML but no site record is refused, by the dry run too, with the live site
     * untouched. In place it would take its own site down.
     */
    @Test
    void anArchiveWhoseRecordIsNoSiteIsRefusedAndNothingChanges() throws IOException {
        byte[] archive = backup();
        Path file = layout.siteDir("alpha").resolve("site.yml");
        String live = Files.readString(file);
        for (java.util.function.UnaryOperator<String> damage : List.<java.util.function.UnaryOperator<String>>of(
                yaml -> yaml.replace("\"ACTIVE\"", "\"PAUSED\""), yaml -> dropLine(yaml, "defaultLocale:"),
                yaml -> dropLine(yaml, "name:"), yaml -> dropLine(yaml, "id:"), yaml -> "hosts: 5\n" + dropLine(yaml, "hosts:"),
                yaml -> "")) {
            byte[] bad = rewritten(archive, damage);
            for (RestoreOptions options : List.of(RestoreOptions.site(RestoreOptions.Users.REPLACE),
                    RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.ARCHIVE))) {
                assertThatThrownBy(() -> svc.inspect("alpha", new ByteArrayInputStream(bad), options))
                        .isInstanceOf(IOException.class).hasMessageContaining("not a valid Runway site backup");
                assertThatThrownBy(() -> svc.restore("alpha", new ByteArrayInputStream(bad), options))
                        .isInstanceOf(IOException.class).hasMessageContaining("not a valid Runway site backup");
            }
            assertThatThrownBy(() -> svc.createFromBackup("copy", "Copy", List.of("copy.test"),
                    new ByteArrayInputStream(bad))).isInstanceOf(IOException.class);
            assertThat(Files.readString(file)).isEqualTo(live);
            assertThat(sites.ids()).containsExactly("alpha");
        }
    }

    /** The archive's own text goes to the report, cut short, never raw into the server's log. */
    @Test
    void anUnknownSettingInAnArchiveReadsAsHiddenAndIsReportedNotLogged() throws IOException {
        byte[] archive = rewritten(backup(), yaml -> yaml.replaceAll("searchEngines: .*", "")
                + "searchEngines: \"x\\nWARN forged line " + "y".repeat(5000) + "\"\n");
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("mx.quest.runway");
        var lines = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        lines.start();
        logger.addAppender(lines);
        RestoreReport dry;
        try {
            dry = svc.inspect("alpha", new ByteArrayInputStream(archive), RestoreOptions.site(RestoreOptions.Users.KEEP));
            svc.restore("alpha", new ByteArrayInputStream(archive), RestoreOptions.site(RestoreOptions.Users.KEEP));
            sites.evict("alpha");
        } finally {
            logger.detachAppender(lines);
        }
        assertThat(dry.searchEngines().archive()).isEqualTo("hidden");
        assertThat(dry.warnings()).anyMatch(warning -> warning.contains("neither visible nor hidden")
                && warning.length() < 200 && !warning.contains("\n"));
        assertThat(lines.list).allSatisfy(event -> assertThat(event.getFormattedMessage())
                .doesNotContain("\n").hasSizeLessThan(400));
        assertThat(Files.readString(layout.siteDir("alpha").resolve("site.yml"))).as("stored as a value it knows")
                .contains("searchEngines: \"hidden\"");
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

    /** The archive's bytes, with {@code change} run when the first of them is read: after the early checks. */
    private static InputStream whenRead(byte[] archive, Runnable change) {
        return new java.io.FilterInputStream(new ByteArrayInputStream(archive)) {
            private boolean done;

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                if (!done) {
                    done = true;
                    change.run();
                }
                return super.read(buffer, offset, length);
            }
        };
    }

    private static String dropLine(String yaml, String start) {
        return yaml.lines().filter(line -> !line.startsWith(start)).reduce("", (a, b) -> a + b + "\n");
    }

    /** {@code archive} with its {@code site.yml} changed. */
    private static byte[] rewritten(byte[] archive, java.util.function.UnaryOperator<String> change) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (var in = new java.util.zip.ZipInputStream(new ByteArrayInputStream(archive));
                var zip = new java.util.zip.ZipOutputStream(out)) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                byte[] bytes = in.readAllBytes();
                if (entry.getName().equals("site/site.yml")) {
                    String changed = change.apply(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                    bytes = changed.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                }
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getName()));
                zip.write(bytes);
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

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
