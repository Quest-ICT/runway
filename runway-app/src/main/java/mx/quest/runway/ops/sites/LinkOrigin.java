package mx.quest.runway.ops.sites;

import java.util.Map;
import java.util.Objects;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteViews;

/**
 * Who may change where a site's own links point: its base URL or, without one, its first host. The site's "Forgot
 * your password?" mails link there, so whoever chooses it can receive the reset tokens of the site's superadmins and
 * users; and with no console host configured the console's own reset links go to the default site's address. Such a
 * change needs {@code MANAGE_TENANCIES}, whatever operation makes it: an edit of the hosts, or a restore that takes
 * the hosts and base URL an archive carries (an archive is its uploader's to write).
 */
public final class LinkOrigin {

    private LinkOrigin() {
    }

    /**
     * Refuses the change when it moves the links (for the default site, when it changes hosts or base URL at all) and
     * the caller lacks {@code MANAGE_TENANCIES}.
     *
     * @param before      the record as stored now; {@code null} when it cannot be read, which counts as a move
     * @param after       the record the change would store
     * @param defaultSite whether it is the platform's default site
     * @throws OperationException {@code 403 site.link-origin}
     */
    public static void require(OperationGuard guard, Caller caller, Site before, Site after, boolean defaultSite) {
        boolean moves = before == null
                || !Objects.equals(SiteViews.toView(before).baseUrl(), SiteViews.toView(after).baseUrl())
                || !Objects.equals(before.consoleUrl(), after.consoleUrl())
                || defaultSite && !(before.hosts().equals(after.hosts())
                && Objects.equals(before.baseUrl(), after.baseUrl()));
        if (moves && !guard.may(caller, Permissions.MANAGE_TENANCIES)) {
            throw new OperationException(Kind.FORBIDDEN, "site.link-origin", "This changes the address the site's links "
                    + "point to (its base URL or, without one, its first host) or its console's own address, and with "
                    + "it where password-reset links go, so it "
                    + "needs the permission MANAGE_TENANCIES too. The other hosts can be changed without it"
                    + (defaultSite ? ", except those of the default site." : "."),
                    "baseUrl", Map.of()).withConsoleMessage("op.sites.hosts.linkOrigin");
        }
    }

    /**
     * Refuses to make another site the default (or none) unless the caller holds {@code MANAGE_TENANCIES}: without
     * {@code runway.console.hosts} the console's password-reset links go to the default site's address, so choosing the
     * site chooses who receives them.
     *
     * @throws OperationException {@code 403 site.link-origin}
     */
    public static void requireDefaultSite(OperationGuard guard, Caller caller, String before, String after) {
        if (!Objects.equals(before, after) && !guard.may(caller, Permissions.MANAGE_TENANCIES)) {
            throw new OperationException(Kind.FORBIDDEN, "site.link-origin", "The console's own password-reset links go "
                    + "to the default site's address, so changing which site is the default needs the permission "
                    + "MANAGE_TENANCIES too.", "defaultSiteId", Map.of())
                    .withConsoleMessage("op.settings.platform.defaultSite.refused");
        }
    }
}
