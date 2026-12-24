package mx.quest.runway.ops.sites;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import mx.quest.runway.console.DashboardCardRegistry;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.system.SystemOperations.CardRef;
import mx.quest.runway.page.PageStore;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import org.springframework.stereotype.Service;

/**
 * A site's dashboard: the counts the site console's home shows and the
 * plugin cards the caller may see. Any caller of the site may read it, as any person who signs in to the site console
 * sees its home; the cards are filtered by the caller's own permissions.
 */
@Service
public class SiteDashboardOperations {

    private final OperationGuard guard;
    private final PageStore pages;
    private final SiteUserStore users;
    private final DashboardCardRegistry cards;
    private final SiteStore sites;

    public SiteDashboardOperations(OperationGuard guard, PageStore pages, SiteUserStore users,
                                   DashboardCardRegistry cards, SiteStore sites) {
        this.guard = guard;
        this.pages = pages;
        this.users = users;
        this.cards = cards;
        this.sites = sites;
    }

    /**
     * @param pages how many pages the site has
     * @param users how many users the site has (its superadmins not counted)
     * @param cards the plugin cards the caller may see, in display order; a card's content is a console fragment
     * @param searchEngines {@code visible} or {@code hidden}
     */
    public record SiteDashboard(
            @Schema(description = "How many pages the site has.") int pages,
            @Schema(description = "How many users the site has (its superadmins not counted).") int users,
            @Schema(description = "The plugin cards the caller may see, in display order; a card's content is a "
                    + "console fragment.") List<CardRef> cards,
            @Schema(description = "`visible` (search engines may index the site) or `hidden` (they are asked not "
                    + "to).") String searchEngines) {
    }

    /** The site's dashboard. Needs a caller of that site; no particular permission. */
    public SiteDashboard dashboard(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        List<CardRef> visible = cards.cardsFor(Realm.TENANT, permission -> guard.may(caller, permission, siteId))
                .stream().map(card -> new CardRef(card.pluginId(), card.template(), card.order())).toList();
        String searchEngines = sites.find(siteId).map(site -> site.searchEngines().key()).orElse(null);
        return new SiteDashboard(pages.findAll(siteId).size(), users.list(siteId).size(), visible, searchEngines);
    }
}
