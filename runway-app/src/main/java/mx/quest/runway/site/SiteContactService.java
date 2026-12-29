package mx.quest.runway.site;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.UnaryOperator;
import mx.quest.runway.event.KernelEventOrder;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Reads and writes a site's {@link SiteContact} ({@code sites/<id>/contact.yml}).
 *
 * <p>Read, changed and announced as {@link SiteSettingsFile} describes. The id resolves only the site's own
 * {@link StorageLayout#siteDir(String) folder}, and a file that cannot be read never fails a page render.
 */
@Service
public class SiteContactService {

    private final SiteSettingsFile<SiteContact> file;

    /** Without anyone to tell about a change (a tool or a test). */
    public SiteContactService(StorageLayout layout, YamlStore store) {
        this(layout, store, event -> { });
    }

    @Autowired
    public SiteContactService(StorageLayout layout, YamlStore store, ApplicationEventPublisher events) {
        this.file = new SiteSettingsFile<>("contact.yml", layout, store, SiteContact.EMPTY, new ContactFormat(), events);
    }

    /** The site's contact information (cached; {@link SiteContact#EMPTY} when unset). */
    public SiteContact get(String siteId) {
        return file.get(siteId);
    }

    /**
     * Replaces the site's contact information. An all-unset contact deletes the file (the "no contact" state), so a
     * cleared form does not leave an empty document.
     *
     * @throws IOException if the write (or delete) fails
     */
    public void save(String siteId, SiteContact contact) throws IOException {
        update(siteId, now -> contact);
    }

    /**
     * Changes the contact information as it is stored now ({@link SiteSettingsFile#update}).
     *
     * @throws IOException if the write (or delete) fails
     */
    public SiteSettingsFile.Change<SiteContact> update(String siteId, UnaryOperator<SiteContact> change)
            throws IOException {
        return file.change(siteId, now -> {
            SiteContact next = change.apply(now);
            return next == null || next.isEmpty() ? SiteContact.EMPTY : next;
        });
    }

    /** Evict the affected site's entry on any change of the site (delete, restore, reload, a peer's change). */
    @EventListener
    @Order(KernelEventOrder.STORES)
    public void onSiteChanged(SiteChangedEvent event) {
        file.onSiteChanged(event);
    }

    /** No contact is no file. */
    private static final class ContactFormat implements SiteSettingsFile.Format<SiteContact> {
        @Override
        public Optional<SiteContact> read(YamlStore yaml, Path file) throws IOException {
            return yaml.read(file, SiteContact.class);
        }

        @Override
        public void write(YamlStore yaml, Path file, SiteContact contact) throws IOException {
            if (contact.isEmpty()) {
                yaml.delete(file);
            } else {
                yaml.write(file, contact);
            }
        }
    }
}
