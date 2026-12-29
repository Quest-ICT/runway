package mx.quest.runway.page;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** EH4 — the startup sweep removes orphaned preview scratch files while leaving real pages untouched. */
class PreviewScratchSweeperTest {

    @TempDir
    Path external;

    @Test
    void sweepsLeftoverScratchButKeepsRealPages() throws IOException {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        Path templates = layout.siteDir("acme").resolve("templates");
        Files.createDirectories(templates);
        Files.writeString(templates.resolve("rw-preview-x.meta.yml"), "path: /x\n");
        Files.writeString(templates.resolve("rw-preview-x.html"), "<html/>");
        for (String old : List.of("rw-preview-x.meta.yml", "rw-preview-x.html")) {
            Files.setLastModifiedTime(templates.resolve(old), FileTime.from(Instant.now().minus(Duration.ofHours(2))));
        }
        Files.writeString(templates.resolve("rw-preview-now.html"), "<html/>");
        Files.writeString(templates.resolve("home.meta.yml"), "path: /\n");
        Files.writeString(templates.resolve("_master.html"), "<html/>");

        new PreviewScratchSweeper(layout).sweep();

        assertFalse(Files.exists(templates.resolve("rw-preview-x.meta.yml")), "scratch meta swept");
        assertFalse(Files.exists(templates.resolve("rw-preview-x.html")), "scratch body swept");
        assertTrue(Files.exists(templates.resolve("rw-preview-now.html")),
                "a fresh one may be what another node of the cluster is rendering");
        assertTrue(Files.exists(templates.resolve("home.meta.yml")), "a real page is untouched");
        assertTrue(Files.exists(templates.resolve("_master.html")), "the master is untouched");
    }
}
