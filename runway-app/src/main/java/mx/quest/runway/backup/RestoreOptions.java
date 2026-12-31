package mx.quest.runway.backup;

import java.util.Objects;
import java.util.function.BiConsumer;
import mx.quest.runway.site.Site;

/**
 * How a restore treats the accounts and the routing the archive carries.
 *
 * <p>Today's console behaviour is {@link Users#REPLACE} with {@link Routing#ARCHIVE} on the platform and
 * {@link Routing#KEEP} for a site manager. Both choices exist because a restore that brings the source's accounts in
 * active, and from the platform its hosts, can leave a production site running on a development server's accounts and
 * routing until someone notices.
 *
 * @param users         what becomes of the site's people, roles and permissions, and of how they sign in
 * @param routing       whose hosts and base URL the restored site answers on
 * @param keepLiveState the restored site keeps its current suspended state and maintenance mode (a site-realm restore:
 *                      a site manager never lifts a platform suspension by restoring)
 * @param searchEngines whether the restored site is hidden from search engines as the archive says, or as the site is
 *                      now
 * @param routingCheck  asked, for {@link Routing#ARCHIVE}, whether the site may take the archive's hosts and base URL:
 *                      it gets the record as stored now ({@code null} when unreadable) and as it would be, and refuses
 *                      by throwing. Asked in a dry run too, and in a restore at the moment of the swap
 * @param fromSite      the other site the archive must be of, when its content is brought in on purpose ({@link
 *                      #fromOtherSite}); {@code null}: the archive must be of the site itself
 * @param bySite        the site's own administrator asks, who may have written the archive: a link to a sign-in provider in
 *                      it is taken only when the site has the same one now. Such a link lets somebody in even where the
 *                      platform refuses passwords, and says whether the provider's rule must still admit them
 */
public record RestoreOptions(Users users, Routing routing, boolean keepLiveState, SearchEnginesChoice searchEngines,
                             BiConsumer<Site, Site> routingCheck, String fromSite, boolean bySite) {

    /** Options of the platform's. */
    public RestoreOptions(Users users, Routing routing, boolean keepLiveState, SearchEnginesChoice searchEngines,
                          BiConsumer<Site, Site> routingCheck, String fromSite) {
        this(users, routing, keepLiveState, searchEngines, routingCheck, fromSite, false);
    }

    /** Options for an archive of the site itself: any other site's is refused. */
    public RestoreOptions(Users users, Routing routing, boolean keepLiveState, SearchEnginesChoice searchEngines,
                          BiConsumer<Site, Site> routingCheck) {
        this(users, routing, keepLiveState, searchEngines, routingCheck, null);
    }

    /** Options whose routing nobody checks: for a caller allowed to change where the site's links point. */
    public RestoreOptions(Users users, Routing routing, boolean keepLiveState, SearchEnginesChoice searchEngines) {
        this(users, routing, keepLiveState, searchEngines, null);
    }

    /**
     * Whether the restored site is hidden from search engines. {@link #FROM_BACKUP} is the default: a restore brings
     * the site back as it was when the archive was taken, this setting included, and an archive from before the
     * setting existed restores the site as visible. {@link #KEEP} is for copying a site between servers, such as a
     * production site restored onto a staging server that must stay hidden: the copy keeps the target's setting
     * whatever the archive says. {@link #HIDDEN} is the same need for a new site made from a backup: it starts hidden
     * whatever the archive says, so a staging copy of a public site is never indexable, not even for a moment.
     */
    public enum SearchEnginesChoice {
        /** The archive's setting (visible when the archive does not record one). */
        FROM_BACKUP,
        /** The site's setting as it is before the restore. Restore only. */
        KEEP,
        /** Hidden, whatever the archive says. Create-from-backup only. */
        HIDDEN;

        /** The API and form key: {@code from-backup}, {@code keep} or {@code hidden}. */
        public String key() {
            return name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        }

        /** Parses a key ({@code from-backup}, {@code keep}, {@code hidden}), case-insensitively; empty otherwise. */
        public static java.util.Optional<SearchEnginesChoice> parse(String key) {
            if (key == null) {
                return java.util.Optional.empty();
            }
            String wanted = key.strip().toLowerCase(java.util.Locale.ROOT);
            for (SearchEnginesChoice choice : values()) {
                if (choice.key().equals(wanted)) {
                    return java.util.Optional.of(choice);
                }
            }
            return java.util.Optional.empty();
        }
    }

    /** Options that take the archive's search-engines setting (the default). */
    public RestoreOptions(Users users, Routing routing, boolean keepLiveState) {
        this(users, routing, keepLiveState, SearchEnginesChoice.FROM_BACKUP);
    }

    /** What becomes of the site's people ({@code users.yml}), roles ({@code roles.yml}) and grants. */
    public enum Users {
        /** The archive's accounts, roles and grants replace the site's, as they were when it was taken. */
        REPLACE,
        /** The site keeps its own accounts, roles and grants; the archive's are ignored. Restore only. */
        KEEP,
        /** The archive's accounts come in, every one disabled until someone enables it. */
        DISABLE,
        /** No accounts come in: the new site starts with none but its superadmins. Create-from-backup only. */
        NONE
    }

    /** Whose hosts and base URL the restored site answers on. */
    public enum Routing {
        /** The site keeps the hosts and base URL it has now. */
        KEEP,
        /** The archive's hosts and base URL, less any host another site answers on now. */
        ARCHIVE
    }

    public RestoreOptions {
        Objects.requireNonNull(users, "users");
        Objects.requireNonNull(routing, "routing");
        searchEngines = searchEngines == null ? SearchEnginesChoice.FROM_BACKUP : searchEngines;
        routingCheck = routingCheck == null ? (before, after) -> { } : routingCheck;
        if (users == Users.NONE) {
            throw new IllegalArgumentException("users: none is for creating a site from a backup");
        }
        if (fromSite != null && (routing != Routing.KEEP || !keepLiveState
                || searchEngines != SearchEnginesChoice.KEEP)) {
            throw new IllegalArgumentException("a restore of another site's backup keeps the site's own hosts, status "
                    + "and search-engines setting");
        }
    }

    /** A platform restore. */
    public static RestoreOptions platform(Users users, Routing routing) {
        return new RestoreOptions(users, routing, false);
    }

    /** A site manager's restore: routing, suspension and maintenance always stay as they are. */
    public static RestoreOptions site(Users users) {
        return new RestoreOptions(users, Routing.KEEP, true, SearchEnginesChoice.FROM_BACKUP, null, null, true);
    }

    /**
     * A platform restore of the backup of another site, {@code fromSite}, over this one: its content comes in and this
     * site stays itself. It keeps its id, name, hosts, base URL, console address, suspension, maintenance and
     * search-engines setting: they say which site this is and who sees it, and taking a development site's would hide
     * production or send its links elsewhere. An archive of any site but {@code fromSite} is refused, this site's own
     * included, so a wrong file is noticed.
     */
    public static RestoreOptions fromOtherSite(Users users, String fromSite) {
        return new RestoreOptions(users, Routing.KEEP, true, SearchEnginesChoice.KEEP, null,
                Objects.requireNonNull(fromSite, "fromSite"));
    }

    /** These options with the given search-engines choice ({@code null}: {@link SearchEnginesChoice#FROM_BACKUP}). */
    public RestoreOptions withSearchEngines(SearchEnginesChoice choice) {
        return new RestoreOptions(users, routing, keepLiveState, choice, routingCheck, fromSite, bySite);
    }

    /** These options with {@code check} deciding whether the archive's hosts and base URL may be taken. */
    public RestoreOptions withRoutingCheck(BiConsumer<Site, Site> check) {
        return new RestoreOptions(users, routing, keepLiveState, searchEngines, check, fromSite, bySite);
    }
}
