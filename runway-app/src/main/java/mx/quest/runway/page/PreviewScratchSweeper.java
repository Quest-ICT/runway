package mx.quest.runway.page;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.stream.Stream;
import mx.quest.runway.storage.StorageLayout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Removes any leftover <b>preview scratch pages</b> ({@link PageAuthoringValidator#SCRATCH_SLUG_PREFIX}) at
 * startup. The unsaved-draft preview writes a per-request scratch page and deletes it in a {@code finally}, so
 * the normal path leaves nothing behind — but a JVM crash between the write and the cleanup could orphan one.
 * Those files are already invisible (excluded from {@link PageStore#findAll}) and non-routable (always drafts),
 * so this is housekeeping, not correctness: it just keeps the tenant templates directories tidy.
 *
 * <p>Only files older than {@link #LEFTOVER_AFTER} are leftovers. The nodes of a cluster share the sites' folder, so a
 * younger one may be what another node is rendering at this moment.
 */
@Component
public class PreviewScratchSweeper {

    private static final Logger log = LoggerFactory.getLogger(PreviewScratchSweeper.class);
    private static final int SITE_TEMPLATE_DEPTH = 3; // sites/<id>/templates/<file>

    /** Far longer than any render, and short enough that a leftover goes at the next start. */
    static final Duration LEFTOVER_AFTER = Duration.ofHours(1);

    private final StorageLayout layout;

    public PreviewScratchSweeper(StorageLayout layout) {
        this.layout = layout;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void sweep() {
        Path sites = layout.sites();
        if (!Files.isDirectory(sites)) {
            return; // no tenants yet (e.g. wizard mode) — nothing to sweep
        }
        int[] removed = {0};
        FileTime youngest = FileTime.from(Instant.now().minus(LEFTOVER_AFTER));
        try (Stream<Path> walk = Files.walk(sites, SITE_TEMPLATE_DEPTH)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().startsWith(PageAuthoringValidator.SCRATCH_SLUG_PREFIX))
                    .filter(p -> p.getParent() != null
                            && "templates".equals(p.getParent().getFileName().toString()))
                    .forEach(p -> {
                        try {
                            if (Files.getLastModifiedTime(p).compareTo(youngest) < 0 && Files.deleteIfExists(p)) {
                                removed[0]++;
                            }
                        } catch (NoSuchFileException gone) {
                            // its own request, on another node, has just deleted it
                        } catch (IOException e) {
                            log.warn("could not delete leftover preview scratch file {}", p, e);
                        }
                    });
        } catch (IOException e) {
            log.warn("preview scratch sweep failed", e);
            return;
        }
        if (removed[0] > 0) {
            log.info("swept {} leftover preview scratch file(s) at startup", removed[0]);
        }
    }
}
