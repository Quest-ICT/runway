package mx.quest.runway.icon;

import java.io.IOException;
import java.util.function.UnaryOperator;
import mx.quest.runway.event.KernelEventOrder;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.site.SiteSettingsFile;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Reads and writes a site's {@link SiteManifest} ({@code sites/<id>/manifest.yml}). Cached per site (the
 * manifest endpoint and the head contributor read it); it is read, changed and announced as {@link SiteSettingsFile}
 * describes.
 */
@Service
public class SiteManifestService {

    private final SiteSettingsFile<SiteManifest> file;

    /** Without anyone to tell about a change (a tool or a test). */
    public SiteManifestService(StorageLayout layout, YamlStore store) {
        this(layout, store, event -> { });
    }

    @Autowired
    public SiteManifestService(StorageLayout layout, YamlStore store, ApplicationEventPublisher events) {
        this.file = new SiteSettingsFile<>("manifest.yml", layout, store, SiteManifest.EMPTY,
                SiteSettingsFile.Format.of(SiteManifest.class), events);
    }

    /** The site's settings (cached; {@link SiteManifest#EMPTY} when unset). */
    public SiteManifest get(String siteId) {
        return file.get(siteId);
    }

    /**
     * Replaces the site's settings.
     *
     * @throws IOException if the write fails
     */
    public void save(String siteId, SiteManifest next) throws IOException {
        update(siteId, now -> next);
    }

    /**
     * Changes the settings as they are stored now ({@link SiteSettingsFile#update}).
     *
     * @throws IOException if the write fails
     */
    public SiteSettingsFile.Change<SiteManifest> update(String siteId, UnaryOperator<SiteManifest> change)
            throws IOException {
        return file.change(siteId, change);
    }

    /** Evict the affected site's entry on any change of the site (delete, restore, reload, a peer's change). */
    @EventListener
    @Order(KernelEventOrder.STORES)
    public void onSiteChanged(SiteChangedEvent event) {
        file.onSiteChanged(event);
    }
}
