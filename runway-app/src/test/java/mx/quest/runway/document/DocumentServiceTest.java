package mx.quest.runway.document;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import mx.quest.runway.document.DocumentService.DocumentEntry;
import mx.quest.runway.storage.SiteFileStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The documents service: upload/list/delete, disable side-state, name safety, and site scoping. */
class DocumentServiceTest {

    @TempDir
    Path external;
    private StorageLayout layout;
    private DocumentService docs;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        layout = StorageLayout.from(props);
        docs = new DocumentService(new SiteFileStore(layout), layout, new YamlStore(), new mx.quest.runway.site.SiteStorageCeilings(
                new mx.quest.runway.platform.PlatformSettingsStore(layout, new YamlStore()), layout, 0));
    }

    @Test
    void addThenListShowsTheDocumentUnderStaticDoc() throws IOException {
        docs.add("acme", "report.pdf", "PDF-BYTES".getBytes());
        assertTrue(Path.of(layout.siteDir("acme").toString(), "static", "doc", "report.pdf").toFile().isFile());

        List<DocumentEntry> list = docs.list("acme");
        assertEquals(1, list.size());
        assertEquals("report.pdf", list.get(0).path());
        assertEquals(9, list.get(0).sizeBytes());
        assertFalse(list.get(0).disabled());
    }

    @Test
    void anUploadFilenameIsReducedToASafeLeaf() throws IOException {
        docs.add("acme", "../../etc/passwd", "x".getBytes()); // directory parts dropped -> "passwd"
        assertEquals(List.of("passwd"), docs.list("acme").stream().map(DocumentEntry::path).toList());
        assertFalse(Path.of(external.toString(), "etc", "passwd").toFile().exists(), "nothing escaped the site");
    }

    @Test
    void unusableNamesAreRejectedAndUrlUnsafeCharsAreSanitized() throws IOException {
        assertThrows(IllegalArgumentException.class, () -> docs.add("acme", "   ", new byte[] {1}));
        assertThrows(IllegalArgumentException.class, () -> docs.add("acme", "...", new byte[] {1}));
        // Spaces and URL-problematic chars are replaced with '_' so the download link never breaks.
        docs.add("acme", "my report#1.pdf", new byte[] {1});
        assertTrue(docs.list("acme").stream().anyMatch(d -> d.path().equals("my_report_1.pdf")));
    }

    /** An upload lands in doc/ itself, but whatever the list shows can be withheld and deleted. */
    @Test
    void everyListedDocumentCanBeWithheldAndDeleted() throws IOException {
        Path doc = java.nio.file.Files.createDirectories(layout.siteDir("acme").resolve("static/doc"));
        java.nio.file.Files.createDirectories(doc.resolve("2024"));
        for (String name : java.util.List.of("2024/a.pdf", "Informe..2026.pdf", " a b.pdf ", "50% | x;y.pdf")) {
            java.nio.file.Files.writeString(doc.resolve(name), "x");
        }
        for (DocumentEntry document : docs.list("acme")) {
            docs.setDisabled("acme", document.path(), true);
            assertTrue(docs.isDisabled("acme", document.path()), document.path());
            assertTrue(docs.delete("acme", document.path()), document.path());
            assertFalse(docs.isDisabled("acme", document.path()), document.path());
        }
        assertTrue(docs.list("acme").isEmpty());
        for (String path : java.util.List.of("", "/a", "a/", "a//b", "a/../b", "..", "a\\b", "a\nb")) {
            assertThrows(IllegalArgumentException.class, () -> docs.setDisabled("acme", path, true), path);
        }
    }

    @Test
    void anUploadThatMayNotReplaceIsRefusedWhenItIsStored() throws IOException {
        docs.add("acme", "report.pdf", "x".getBytes());
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> docs.add("acme", "report.pdf",
                mx.quest.runway.storage.IncomingFile.of("y".getBytes()), false));
        assertThrows(IllegalArgumentException.class, () -> docs.add("acme", ".a.123.tmp", "x".getBytes()),
                "a name the list would leave out");
    }

    @Test
    void disableThenEnableTogglesTheFlagWithoutDeleting() throws IOException {
        docs.add("acme", "report.pdf", "x".getBytes());
        docs.setDisabled("acme", "report.pdf", true);
        assertTrue(docs.isDisabled("acme", "report.pdf"));
        assertTrue(docs.list("acme").get(0).disabled());
        assertTrue(Path.of(layout.siteDir("acme").toString(), "static", "doc", "report.pdf").toFile().isFile(),
                "disable does not delete");

        docs.setDisabled("acme", "report.pdf", false);
        assertFalse(docs.isDisabled("acme", "report.pdf"));
    }

    @Test
    void deleteRemovesTheFileAndClearsAnyDisabledFlag() throws IOException {
        docs.add("acme", "report.pdf", "x".getBytes());
        docs.setDisabled("acme", "report.pdf", true);
        assertTrue(docs.delete("acme", "report.pdf"));
        assertTrue(docs.list("acme").isEmpty());
        assertFalse(docs.isDisabled("acme", "report.pdf"), "the disabled flag was cleared on delete");
    }

    @Test
    void documentsAreScopedToTheirSite() throws IOException {
        docs.add("other", "secret.pdf", "x".getBytes());
        assertTrue(docs.list("acme").isEmpty(), "acme never sees another site's document");
    }

    @Test
    void aDisabledPathCannotEscapeViaTraversal() {
        assertThrows(IllegalArgumentException.class, () -> docs.setDisabled("acme", "../x", true));
        assertThrows(IllegalArgumentException.class, () -> docs.delete("acme", "../../x"));
    }

    @Test
    void aSiteChangeEventEvictsTheDisabledCache() throws IOException {
        docs.add("acme", "report.pdf", "x".getBytes());
        docs.setDisabled("acme", "report.pdf", true);
        assertTrue(docs.isDisabled("acme", "report.pdf")); // populates the cache

        // Simulate a backup restore replacing doc-state.yml on disk (re-enabling the doc).
        java.nio.file.Files.writeString(layout.siteDir("acme").resolve("doc-state.yml"), "paths: []\n");
        assertTrue(docs.isDisabled("acme", "report.pdf"), "the stale cached value is still returned");

        docs.onSiteChanged(new mx.quest.runway.site.SiteChangedEvent("acme",
                mx.quest.runway.site.SiteChangedEvent.Kind.RESTORED));
        assertFalse(docs.isDisabled("acme", "report.pdf"), "the event evicted the cache; the on-disk state is seen");
    }

    @Test
    void aNonWholesaleSiteEventDoesNotEvictTheDisabledCache() throws IOException {
        docs.add("acme", "report.pdf", "x".getBytes());
        docs.setDisabled("acme", "report.pdf", true);
        assertTrue(docs.isDisabled("acme", "report.pdf")); // populates the cache

        // A suspend/resume does not rewrite doc-state.yml, so it must not trigger a needless re-scan.
        java.nio.file.Files.writeString(layout.siteDir("acme").resolve("doc-state.yml"), "paths: []\n");
        docs.onSiteChanged(new mx.quest.runway.site.SiteChangedEvent("acme",
                mx.quest.runway.site.SiteChangedEvent.Kind.SUSPENDED));
        assertTrue(docs.isDisabled("acme", "report.pdf"),
                "a non-wholesale event keeps the cache; only delete/restore (and the self-evicting enable/disable) drop it");
    }

    @Test
    void displaySizeShowsBytesKilobytesAndMegabytes() {
        assertEquals("512 B", new DocumentEntry("a", 512, false).displaySize());
        assertEquals("1.5 KB", new DocumentEntry("a", 1536, false).displaySize());
        assertEquals("2.0 MB", new DocumentEntry("a", 2L * 1024 * 1024, false).displaySize());
    }

    private DocumentService anotherNode() {
        return new DocumentService(new SiteFileStore(layout), layout, new YamlStore(),
                new mx.quest.runway.site.SiteStorageCeilings(new mx.quest.runway.platform.PlatformSettingsStore(layout,
                        new YamlStore()), layout, 0));
    }

    @Test
    void anotherNodeWithholdsTheDocumentToo() throws IOException {
        docs.add("acme", "prices.pdf", "x".getBytes());
        DocumentService peer = anotherNode();
        assertFalse(peer.isDisabled("acme", "prices.pdf")); // cached there

        docs.setDisabled("acme", "prices.pdf", true);
        peer.onSiteChanged(new mx.quest.runway.site.SiteChangedEvent("acme",
                mx.quest.runway.site.SiteChangedEvent.Kind.UPDATED));

        assertTrue(peer.isDisabled("acme", "prices.pdf"));
    }

    @Test
    void aChangeBuildsOnWhatAnotherNodeStored() throws IOException {
        for (String name : List.of("a.pdf", "b.pdf", "c.pdf")) {
            docs.add("acme", name, "x".getBytes());
        }
        DocumentService peer = anotherNode();
        docs.setDisabled("acme", "a.pdf", true);
        assertTrue(peer.isDisabled("acme", "a.pdf"));
        docs.setDisabled("acme", "b.pdf", true); // the peer has not heard of this one yet
        assertTrue(peer.list("acme").get(1).disabled(), "the listing a manager decides by is the stored state");

        peer.setDisabled("acme", "c.pdf", true);

        assertEquals(List.of(true, true, true), anotherNode().list("acme").stream().map(DocumentEntry::disabled)
                .toList());
    }

    @Test
    void documentsWithheldAtTheSameMomentAllStayWithheld() throws Exception {
        List<String> names = java.util.stream.IntStream.range(0, 16).mapToObj(i -> "d" + i + ".pdf").toList();
        for (String name : names) {
            docs.add("acme", name, "x".getBytes());
        }
        docs.add("acme", "old.pdf", "x".getBytes());
        docs.setDisabled("acme", "old.pdf", true);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            List<java.util.concurrent.Future<Object>> running = new java.util.ArrayList<>();
            for (String name : names) {
                running.add(pool.submit(() -> {
                    docs.setDisabled("acme", name, true);
                    return null;
                }));
            }
            running.add(pool.submit(() -> docs.delete("acme", "old.pdf")));
            for (var one : running) {
                one.get();
            }
        }
        for (String name : names) {
            assertTrue(anotherNode().isDisabled("acme", name), name);
        }
        assertFalse(anotherNode().isDisabled("acme", "old.pdf"));
    }

    @Test
    void whileTheStateCannotBeReadNothingBecomesPublic() throws IOException {
        docs.add("acme", "a.pdf", "x".getBytes());
        docs.add("acme", "b.pdf", "x".getBytes());
        docs.setDisabled("acme", "a.pdf", true);
        java.nio.file.Files.writeString(layout.siteDir("acme").resolve("doc-state.yml"), "paths: [a.pdf\n");
        docs.onSiteChanged(new mx.quest.runway.site.SiteChangedEvent("acme",
                mx.quest.runway.site.SiteChangedEvent.Kind.UPDATED));
        assertTrue(docs.isDisabled("acme", "a.pdf"));
        assertFalse(docs.isDisabled("acme", "b.pdf"), "the last state read still holds");

        DocumentService started = anotherNode(); // never read the file: which were withheld is not known
        assertTrue(started.isDisabled("acme", "a.pdf"));
        assertTrue(started.isDisabled("acme", "b.pdf"));
        assertTrue(started.list("acme").stream().allMatch(DocumentEntry::disabled), "and the listing says so");

        // Withholding one that already is, because nothing is known, is written down: repairing the file by hand or
        // reading it again must not make it public.
        assertTrue(started.setDisabled("acme", "b.pdf", true));
        assertTrue(anotherNode().isDisabled("acme", "b.pdf"));
        assertTrue(java.nio.file.Files.readString(layout.siteDir("acme").resolve("doc-state.yml")).contains("b.pdf"));

        started.setDisabled("acme", "b.pdf", false);
        assertFalse(anotherNode().isDisabled("acme", "b.pdf"));
        assertTrue(anotherNode().isDisabled("acme", "a.pdf"), "offering one again leaves the others withheld");
    }
}
