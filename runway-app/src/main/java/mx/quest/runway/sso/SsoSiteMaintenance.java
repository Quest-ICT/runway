package mx.quest.runway.sso;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.event.ClusterReplay;
import mx.quest.runway.event.KernelEventOrder;

/** Takes a deleted site out of the providers' settings: a later site with the same id must start without them. */
@Component
class SsoSiteMaintenance {

    private static final Logger log = LoggerFactory.getLogger(SsoSiteMaintenance.class);

    private final SsoSettingsStore settings;

    SsoSiteMaintenance(SsoSettingsStore settings) {
        this.settings = settings;
    }

    /** On creation too: a site deleted while the settings could not be written has left its part there. */
    @EventListener
    @Order(KernelEventOrder.KERNEL_LATE)
    void onSiteChanged(SiteChangedEvent event) {
        if (event.kind() != SiteChangedEvent.Kind.DELETED && event.kind() != SiteChangedEvent.Kind.CREATED
                || ClusterReplay.active()) {
            return;
        }
        try {
            settings.change(now -> now.providers().stream().noneMatch(p -> p.use(event.siteId()).isPresent()) ? now
                    : new SsoSettings(now.providers().stream().map(p -> new SsoSettings.Provider(p.id(), p.name(),
                            p.issuer(), p.clientId(), p.clientSecret(), p.enabled(), p.checksSecondFactor(), p.uses()
                            .stream().filter(use -> !use.console().equals(event.siteId())).toList())).toList()));
        } catch (RuntimeException failed) {
            log.error("what site '{}' did with sign-in providers could not be taken out of {}; do it on Settings, Single "
                    + "sign-on, before a site with this id is used again", event.siteId(), SsoSettingsStore.FILE, failed);
        }
    }
}
