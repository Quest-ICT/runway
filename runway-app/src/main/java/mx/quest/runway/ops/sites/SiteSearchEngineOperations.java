package mx.quest.runway.ops.sites;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.site.SearchEngines;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteLifecycleService;
import mx.quest.runway.site.SiteStore;
import org.springframework.stereotype.Service;

/**
 * Whether search engines are asked to index a site, as its own managers see and set it: the site console's Site
 * settings and the admin API's {@code /sites/{siteId}/search-engines}. The platform sets the same value through
 * {@link SiteOperations#update} ({@code PATCH /app/sites/{siteId}}).
 *
 * <p>Reading needs a caller of the site and nothing more, as the site console's home shows the state to anyone who
 * signs in. Changing it needs {@code CONFIGURE_SITE}, the permission of the Site settings screen, and is written to
 * the site's audit log as {@value #AUDIT} with the new value.
 */
@Service
public class SiteSearchEngineOperations {

    /** The audit action of a change, on the site's log (site caller) or the platform's (platform caller). */
    public static final String AUDIT = "site.search-engines-changed";

    private final OperationGuard guard;
    private final SiteStore sites;
    private final SiteLifecycleService lifecycle;
    private final SiteLogService siteLog;

    public SiteSearchEngineOperations(OperationGuard guard, SiteStore sites, SiteLifecycleService lifecycle,
                                      SiteLogService siteLog) {
        this.guard = guard;
        this.sites = sites;
        this.lifecycle = lifecycle;
        this.siteLog = siteLog;
    }

    /**
     * A site's search-engines setting.
     *
     * @param siteId        the site
     * @param searchEngines {@code visible} or {@code hidden}
     */
    @Schema(description = "Whether search engines are asked to index the site.")
    public record SearchEnginesView(
            @Schema(description = "The site id.") String siteId,
            @Schema(description = "`visible` (search engines may index it) or `hidden` (every response carries "
                    + "`X-Robots-Tag: noindex, nofollow`, robots.txt disallows everything, and the sitemap, llms.txt "
                    + "and IndexNow key answer 404).") String searchEngines) {

        static SearchEnginesView of(Site site) {
            return new SearchEnginesView(site.id(), site.searchEngines().key());
        }
    }

    /** The site's setting. Needs a caller of that site. */
    public SearchEnginesView get(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        return SearchEnginesView.of(existing(siteId));
    }

    /** Refuses a change the caller may not make, before anything is read from a request body. */
    public void checkSet(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
        existing(siteId);
    }

    /**
     * Sets the site's setting, or in a dry run reports what it would be. Needs {@code CONFIGURE_SITE}. A value equal
     * to the current one changes nothing and writes no audit line.
     *
     * @param value {@code visible} or {@code hidden}
     * @throws OperationException {@code site.invalid-search-engines} for any other value
     */
    public SearchEnginesView set(Caller caller, String siteId, String value, Mode mode) {
        checkSet(caller, siteId);
        SearchEngines wanted = parse(value);
        Site site = existing(siteId);
        if (!mode.applies() || wanted == site.searchEngines()) {
            return SearchEnginesView.of(site.withSearchEngines(wanted));
        }
        Site updated = lifecycle.updateSearchEngines(siteId, wanted);
        siteLog.auditNow(siteId, caller.auditActor(), AUDIT, caller.withAuditDetail(wanted.key()));
        return SearchEnginesView.of(updated);
    }

    /**
     * Parses a submitted value strictly.
     *
     * @throws OperationException {@code site.invalid-search-engines} for anything but {@code visible} or
     *                            {@code hidden}
     */
    static SearchEngines parse(String value) {
        return SearchEngines.parseStrict(value).orElseThrow(() -> new OperationException(Kind.INVALID,
                "site.invalid-search-engines", "'searchEngines' is `visible` or `hidden`.", "searchEngines",
                Map.of()));
    }

    private Site existing(String siteId) {
        return sites.find(siteId).orElseThrow(() -> new OperationException(Kind.NOT_FOUND, "site.not-found",
                "There is no site '" + siteId + "'."));
    }
}
