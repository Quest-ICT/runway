package mx.quest.runway.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.BackupParticipant;
import mx.quest.runway.spi.model.BackupReader;
import mx.quest.runway.spi.model.BackupWriter;
import mx.quest.runway.spi.model.SiteRef;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A site goes on working while it is backed up, and a backup that fails leaves nothing that looks like one. */
class BackupWhileTheSiteChangesTest {

    @TempDir
    Path external;
    private StorageLayout layout;
    private SiteStore sites;

    @BeforeEach
    void setUp() throws IOException {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        props.setBackups(external.resolve("backups"));
        layout = StorageLayout.from(props);
        sites = new SiteStore(layout, new YamlStore());
        sites.save(new Site("alpha", "alpha", List.of("alpha.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
        Files.createDirectories(layout.siteDir("alpha").resolve("templates"));
        Files.writeString(layout.siteDir("alpha").resolve("templates/index.html"), "home");
    }

    private BackupService service(BackupParticipant... participants) {
        return new BackupService(layout, sites, new BackupParticipantRegistry(List.of(participants)), event -> { });
    }

    private static List<String> entries(byte[] archive) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    @Test
    void scratchPagesAndHalfSavedFilesAreNoPartOfTheSite() throws IOException {
        Path templates = layout.siteDir("alpha").resolve("templates");
        Files.writeString(templates.resolve("rw-preview-0a1b.html"), "scratch");
        Files.writeString(templates.resolve(".index.html.123456789.tmp"), "half");
        Files.createDirectories(layout.siteDir("alpha").resolve("static"));
        Files.writeString(layout.siteDir("alpha").resolve("static/rw-preview-guide.html"), "an author's file");
        Files.writeString(layout.siteDir("alpha").resolve("static/.notes.tmp"), "an author's file");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service().backup("alpha", out);
        assertThat(entries(out.toByteArray())).contains("site/templates/index.html", "site/static/rw-preview-guide.html",
                "site/static/.notes.tmp").noneMatch(n -> n.contains("0a1b") || n.contains("123456789"));
    }

    /** Pages come and go all the time the backups run; none of it may end one. */
    @Test
    void filesThatGoAwayMeanwhileEndNoBackup() throws Exception {
        Path churned = Files.createDirectories(layout.siteDir("alpha").resolve("static/churn"));
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> writers = new ArrayList<>();
        for (int t = 0; t < 3; t++) {
            int id = t;
            Thread writer = new Thread(() -> {
                for (int i = 0; !stop.get(); i++) {
                    try {
                        Path dir = Files.createDirectories(churned.resolve(id + "-" + i % 7));
                        for (int f = 0; f < 5; f++) {
                            Files.writeString(dir.resolve(f + ".txt"), "x");
                        }
                        for (int f = 0; f < 5; f++) {
                            Files.delete(dir.resolve(f + ".txt"));
                        }
                        Files.delete(dir);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            });
            writer.start();
            writers.add(writer);
        }
        try {
            for (int i = 0; i < 300; i++) {
                for (BackupService.BackupPurpose purpose : BackupService.BackupPurpose.values()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    service().backup("alpha", out, purpose);
                    assertThat(entries(out.toByteArray())).contains("site/templates/index.html");
                }
            }
        } finally {
            stop.set(true);
            for (Thread writer : writers) {
                writer.join();
            }
        }
    }

    @Test
    void aBackupThatFailsLeavesNothingInTheListAndTheNextOneClearsUp() throws IOException {
        AtomicBoolean fails = new AtomicBoolean(true);
        BackupService svc = service(new BackupParticipant() {
            @Override
            public String key() {
                return "p";
            }

            @Override
            public void export(BackupWriter out, SiteRef site) throws IOException {
                if (fails.get()) {
                    throw new IOException("disk full");
                }
            }

            @Override
            public void importInto(BackupReader in, SiteRef site) {
            }
        });
        Path dir = external.resolve("backups/alpha");
        assertThatThrownBy(() -> svc.create("alpha")).isInstanceOf(IOException.class);
        assertThat(svc.list("alpha")).isEmpty();
        try (Stream<Path> left = Files.list(dir)) {
            assertThat(left).isEmpty();
        }
        Files.writeString(dir.resolve("backup-20200101-000000-000.zip.part"), "a server that stopped half-way");
        fails.set(false);
        String name = svc.create("alpha");
        assertThat(svc.list("alpha")).extracting(BackupService.StoredBackup::name).containsExactly(name);
        try (Stream<Path> left = Files.list(dir)) {
            assertThat(left).containsExactly(dir.resolve(name));
        }
    }
}
