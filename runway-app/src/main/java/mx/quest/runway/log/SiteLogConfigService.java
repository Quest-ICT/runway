package mx.quest.runway.log;

import java.io.IOException;
import java.util.Optional;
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
 * Reads and writes a site's {@link SiteLogConfig} ({@code sites/<id>/log.yml}). Cached per site (the capture
 * daemon reads it while writing); it is read, changed and announced as {@link SiteSettingsFile} describes.
 */
@Service
public class SiteLogConfigService {

    private final SiteSettingsFile<SiteLogConfig> file;

    /** Without anyone to tell about a change (a tool or a test). */
    public SiteLogConfigService(StorageLayout layout, YamlStore store) {
        this(layout, store, event -> { });
    }

    @Autowired
    public SiteLogConfigService(StorageLayout layout, YamlStore store, ApplicationEventPublisher events) {
        this.file = new SiteSettingsFile<>("log.yml", layout, store, SiteLogConfig.DEFAULT,
                SiteSettingsFile.Format.of(SiteLogConfig.class), events);
    }

    /** The site's settings (cached; {@link SiteLogConfig#DEFAULT} when unset). */
    public SiteLogConfig get(String siteId) {
        return file.get(siteId);
    }

    /**
     * Whether {@link #get} is what the site chose. {@code false} while {@code log.yml} is there but nothing was ever
     * read from it: the site may keep its logs for longer than {@link #get} says.
     */
    public boolean known(String siteId) {
        return file.reading(siteId).known();
    }

    /**
     * The settings as the file has them now, read past the cache; empty when the file cannot be read. For deleting old
     * logs: that cannot be undone, so it never rests on a value read earlier or on a default in place of the file's.
     */
    public Optional<SiteLogConfig> stored(String siteId) {
        SiteSettingsFile.Reading<SiteLogConfig> now = file.reread(siteId);
        return now.readable() ? Optional.of(now.value()) : Optional.empty();
    }

    /**
     * Replaces the site's settings.
     *
     * @throws IOException if the write fails
     */
    public void save(String siteId, SiteLogConfig next) throws IOException {
        update(siteId, now -> next);
    }

    /**
     * Changes the settings as they are stored now ({@link SiteSettingsFile#update}).
     *
     * @throws IOException if the write fails
     */
    public SiteSettingsFile.Change<SiteLogConfig> update(String siteId, UnaryOperator<SiteLogConfig> change)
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
