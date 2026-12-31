package mx.quest.runway.security;

import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.site.SiteResolver;

/** Where one realm's sign-in writes: the platform's activity log, or the audit log of the site bound to the request. */
final class SignInJournal {

    private final AppActivityLog activity;
    private final SiteResolver sites;
    private final SiteLogService siteLog;

    private SignInJournal(AppActivityLog activity, SiteResolver sites, SiteLogService siteLog) {
        this.activity = activity;
        this.sites = sites;
        this.siteLog = siteLog;
    }

    static SignInJournal platform(AppActivityLog activity) {
        return new SignInJournal(activity, null, null);
    }

    static SignInJournal site(SiteResolver sites, SiteLogService siteLog) {
        return new SignInJournal(null, sites, siteLog);
    }

    void record(String actor, String action, String detail) {
        if (activity != null) {
            activity.record(actor, action, detail);
        } else {
            sites.current().ifPresent(site -> siteLog.audit(site.id(), actor, action, detail));
        }
    }
}
