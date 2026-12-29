package mx.quest.runway.seo;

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
 * Reads and writes a site's {@link SiteSeoConfig} ({@code sites/<id>/seo.yml}).
 *
 * <p>The configuration is read on <b>every public page render</b> (the head contributor needs it), so it is
 * cached per site; it is read, changed and announced as {@link SiteSettingsFile} describes. A file that cannot be read
 * never fails a page render.
 */
@Service
public class SeoConfigService {

    private final SiteSettingsFile<SiteSeoConfig> file;

    /** Without anyone to tell about a change (a tool or a test). */
    public SeoConfigService(StorageLayout layout, YamlStore store) {
        this(layout, store, event -> { });
    }

    @Autowired
    public SeoConfigService(StorageLayout layout, YamlStore store, ApplicationEventPublisher events) {
        this.file = new SiteSettingsFile<>("seo.yml", layout, store, SiteSeoConfig.EMPTY,
                SiteSettingsFile.Format.of(SiteSeoConfig.class), events);
    }

    /** The site's settings (cached; {@link SiteSeoConfig#EMPTY} when unset). */
    public SiteSeoConfig get(String siteId) {
        return file.get(siteId);
    }

    /**
     * Replaces the site's settings.
     *
     * @throws IOException if the write fails
     */
    public void save(String siteId, SiteSeoConfig next) throws IOException {
        update(siteId, now -> next);
    }

    /**
     * Changes the settings as they are stored now ({@link SiteSettingsFile#update}).
     *
     * @throws IOException if the write fails
     */
    public SiteSettingsFile.Change<SiteSeoConfig> update(String siteId, UnaryOperator<SiteSeoConfig> change)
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
