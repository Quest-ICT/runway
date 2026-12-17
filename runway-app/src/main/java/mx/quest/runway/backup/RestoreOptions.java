package mx.quest.runway.backup;

import java.util.Objects;

/**
 * How a restore treats the accounts and the routing the archive carries.
 *
 * <p>Today's console behaviour is {@link Users#REPLACE} with {@link Routing#ARCHIVE} on the platform and
 * {@link Routing#KEEP} for a site manager. Both choices exist because a restore that brings the source's accounts in
 * active, and from the platform its hosts, can leave a production site running on a development server's accounts and
 * routing until someone notices.
 *
 * @param users         what becomes of the site's people, roles and permissions
 * @param routing       whose hosts and base URL the restored site answers on
 * @param keepLiveState the restored site keeps its current suspended state and maintenance mode (a site-realm restore:
 *                      a site manager never lifts a platform suspension by restoring)
 */
public record RestoreOptions(Users users, Routing routing, boolean keepLiveState) {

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
        if (users == Users.NONE) {
            throw new IllegalArgumentException("users: none is for creating a site from a backup");
        }
    }

    /** A platform restore. */
    public static RestoreOptions platform(Users users, Routing routing) {
        return new RestoreOptions(users, routing, false);
    }

    /** A site manager's restore: routing, suspension and maintenance always stay as they are. */
    public static RestoreOptions site(Users users) {
        return new RestoreOptions(users, Routing.KEEP, true);
    }
}
