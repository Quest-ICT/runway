package mx.quest.runway.api.token;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Each site's <b>incarnation</b>: a random id minted when the site is created (or created from a backup) and kept
 * by an in-place restore. A site token is bound to the incarnation it was issued in, so a
 * site deleted and created again under the same id never honours the old site's tokens.
 *
 * <p>Stored in {@code external/site-incarnations.yml}, outside the site folders, so a restore cannot bring another
 * server's value in. A site that existed before this store gets an incarnation the first time a token is issued for
 * it ({@link #currentOrMint}).
 */
@Component
public class SiteIncarnations {

    /** The file's name under the external directory. */
    public static final String FILE_NAME = "site-incarnations.yml";

    /** The file's shape. */
    public record IncarnationFile(Map<String, String> sites) {
        public IncarnationFile {
            sites = sites == null ? Map.of() : Map.copyOf(sites);
        }
    }

    private final Path file;
    private final YamlStore yaml;

    public SiteIncarnations(StorageLayout layout, YamlStore yaml) {
        this.file = layout.external().resolve(FILE_NAME);
        this.yaml = yaml;
    }

    /** The site's current incarnation, if it has one. */
    public synchronized Optional<String> current(String siteId) {
        return Optional.ofNullable(read().get(siteId));
    }

    /** The site's current incarnation, minting one if it has none yet. */
    public synchronized String currentOrMint(String siteId) {
        Map<String, String> sites = read();
        String existing = sites.get(siteId);
        if (existing != null) {
            return existing;
        }
        return mint(siteId, sites);
    }

    /**
     * Mints a new incarnation on creation and forgets it on deletion. A restore keeps it: the site is the same site
     * with older content. Runs before {@code ApiTokenService} revokes the deleted site's tokens; the order does not
     * matter, since a token whose incarnation is gone or different is refused either way.
     */
    @EventListener
    @org.springframework.core.annotation.Order(mx.quest.runway.event.KernelEventOrder.STORES)
    public synchronized void onSiteChanged(SiteChangedEvent event) {
        Map<String, String> sites = read();
        switch (event.kind()) {
            case CREATED -> mint(event.siteId(), sites);
            case DELETED -> {
                if (sites.remove(event.siteId()) != null) {
                    write(sites);
                }
            }
            default -> {
            }
        }
    }

    private String mint(String siteId, Map<String, String> sites) {
        String incarnation = UUID.randomUUID().toString();
        sites.put(siteId, incarnation);
        write(sites);
        return incarnation;
    }

    private Map<String, String> read() {
        try {
            return new HashMap<>(yaml.read(file, IncarnationFile.class).map(IncarnationFile::sites).orElse(Map.of()));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
    }

    private void write(Map<String, String> sites) {
        try {
            yaml.write(file, new IncarnationFile(sites));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + file, e);
        }
    }
}
