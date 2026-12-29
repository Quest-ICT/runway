package mx.quest.runway.icon;

import java.io.IOException;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import mx.quest.runway.event.HostWriteScope;
import mx.quest.runway.event.KernelEventOrder;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.storage.SiteFileStore;
import mx.quest.runway.storage.StoreCache;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Stores, reads and removes a site's icon files through the shared {@link SiteFileStore}, keyed by the fixed
 * {@link SiteIcon} slots. All the tenant-isolation and crash-safety guarantees live in the store; this service
 * only maps a slot to its storage path and enforces the per-icon size ceiling.
 *
 * <p>Which slots a site has is cached per site — the head contributor consults it on every public render — and
 * evicted on store/remove and on any {@link SiteChangedEvent} (so a restored backup's icons take effect). A change of
 * the icons publishes that event itself, so that the other nodes of a cluster look again too.
 */
@Service
public class SiteIconService {

    /** The key for the per-icon ceiling, in bytes. */
    public static final String MAX_ICON_BYTES_KEY = "runway.icons.max-file-bytes";
    /** Icons are tiny; a quarter-megabyte is generous and caps a hostile or accidental over-size upload. */
    public static final long DEFAULT_MAX_ICON_BYTES = 256L * 1024;

    private final SiteFileStore files;
    private final long maxIconBytes;
    private final ApplicationEventPublisher events;
    private final StoreCache<String, Set<SiteIcon>> presence = new StoreCache<>(512);

    /** Without anyone to tell about a change (a tool or a test). */
    public SiteIconService(SiteFileStore files) {
        this(files, event -> { }, DEFAULT_MAX_ICON_BYTES);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SiteIconService(SiteFileStore files, ApplicationEventPublisher events,
            @org.springframework.beans.factory.annotation.Value("${" + MAX_ICON_BYTES_KEY + ":"
                    + DEFAULT_MAX_ICON_BYTES + "}") long maxIconBytes) {
        this.files = files;
        this.events = events;
        this.maxIconBytes = maxIconBytes > 0 ? maxIconBytes : DEFAULT_MAX_ICON_BYTES;
    }

    /** The slots this site has provided (cached) — for building manifest icons and head links. */
    public Set<SiteIcon> presentSlots(String siteId) {
        return presence.get(siteId, this::scan);
    }

    @EventListener
    @Order(KernelEventOrder.STORES)
    public void onSiteChanged(SiteChangedEvent event) {
        presence.invalidate(event.siteId());
    }

    private Set<SiteIcon> scan(String siteId) {
        EnumSet<SiteIcon> found = EnumSet.noneOf(SiteIcon.class);
        for (SiteIcon icon : SiteIcon.values()) {
            if (files.exists(siteId, icon.storagePath())) {
                found.add(icon);
            }
        }
        return found;
    }

    /**
     * Stores {@code bytes} for {@code icon} on {@code siteId}.
     *
     * @throws IllegalArgumentException if the upload exceeds {@link #maxBytes()}
     * @throws IOException              if the write fails
     */
    public void store(String siteId, SiteIcon icon, byte[] bytes) throws IOException {
        storeAll(siteId, Map.of(icon, bytes));
    }

    /**
     * Stores several icons and announces them as one change, also when a write fails after others succeeded.
     *
     * @throws IllegalArgumentException if one exceeds {@link #maxBytes()}
     * @throws IOException              if a write fails
     */
    public void storeAll(String siteId, Map<SiteIcon, byte[]> icons) throws IOException {
        boolean stored = false;
        try {
            for (Map.Entry<SiteIcon, byte[]> icon : icons.entrySet()) {
                files.write(siteId, icon.getKey().storagePath(), icon.getValue(), maxIconBytes);
                stored = true;
            }
        } finally {
            if (stored) {
                changed(siteId);
            }
        }
    }

    /**
     * Stores the icons a new site is born with. Not announced: the site's own {@code CREATED} event, which this is part
     * of on every node, already tells everyone.
     *
     * @throws IOException if a write fails
     */
    void seed(String siteId, Map<SiteIcon, byte[]> icons) throws IOException {
        try {
            for (Map.Entry<SiteIcon, byte[]> icon : icons.entrySet()) {
                files.write(siteId, icon.getKey().storagePath(), icon.getValue(), maxIconBytes);
            }
        } finally {
            presence.invalidate(siteId);
        }
    }

    /**
     * The check {@link #store} makes of the place an icon goes to, for a caller that must know before it writes.
     *
     * @throws IllegalArgumentException when it goes through a symbolic link inside the site
     */
    public void requireWritable(String siteId, SiteIcon icon) {
        files.requireWritable(siteId, icon.storagePath());
    }

    /** Removes {@code icon} from {@code siteId}; returns whether a file was actually present. */
    public boolean remove(String siteId, SiteIcon icon) throws IOException {
        boolean removed = files.delete(siteId, icon.storagePath());
        if (removed) {
            changed(siteId);
        } else {
            presence.invalidate(siteId);
        }
        return removed;
    }

    private void changed(String siteId) {
        presence.invalidate(siteId);
        try (HostWriteScope scope = HostWriteScope.enter()) {
            events.publishEvent(new SiteChangedEvent(siteId, SiteChangedEvent.Kind.UPDATED));
        }
    }

    /** The stored bytes for {@code icon}, or empty when the site has not provided that slot. */
    public Optional<byte[]> read(String siteId, SiteIcon icon) {
        return files.read(siteId, icon.storagePath());
    }

    /** Whether {@code siteId} has provided {@code icon}. */
    public boolean present(String siteId, SiteIcon icon) {
        return files.exists(siteId, icon.storagePath());
    }

    /** The per-icon upload ceiling, in bytes (for the screen's client-side hint and server-side check). */
    public long maxBytes() {
        return maxIconBytes;
    }
}
