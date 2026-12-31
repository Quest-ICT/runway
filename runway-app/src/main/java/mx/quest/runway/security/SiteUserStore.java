package mx.quest.runway.security;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.web.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * A tenancy's own sub-user store — {@code external/sites/<id>/users.yml}, the per-tenancy
 * {@code ADMIN}/{@code OPERATOR} accounts created by that tenancy's superadmin. Living inside the
 * site folder, these users ride the tenant backup and restore with it. The path is resolved through
 * {@link StorageLayout#siteDir(String)}, so the {@code siteId} is traversal-safe and can never reach
 * another tenancy's file.
 *
 * <p>This store does <b>not</b> hold the tenant superadmin: that is a global identity in the
 * {@link TenantMasterStore}, application-managed and merely assigned to the tenancy. A tenancy can
 * therefore never delete or demote its own superadmin from within the tenant realm — it writes only
 * this file, never {@code site-users.yml}.
 *
 * <p><b>The file is the site's, so it is not believed about more than the site.</b> A restore brings it from an archive that
 * a site administrator may have written. A record in it that calls itself a superadmin, or names other sites, is read as an
 * ordinary user of this site: elsewhere those two decide whose second factor an account has and where it may sign in. A record
 * with the id of a superadmin is left out altogether, and taken out of the file when the site's users next change: its name
 * would otherwise stay taken by somebody no screen shows. Each such record is named once in the server's log.
 *
 * <p>So every read asks {@code site-users.yml} as well, and fails when that file is damaged: until it is repaired nobody
 * enters a site, and people who are signed in to one get an error. Without it nobody can tell whose id a record has.
 */
@Component
public class SiteUserStore {

    private static final Logger log = LoggerFactory.getLogger(SiteUserStore.class);
    private static final String FILE = "users.yml";

    /** The records already logged for what they claim, so that each is said once. */
    private final Set<String> reported = ConcurrentHashMap.newKeySet();
    private final StorageLayout layout;
    private final UserStore users;

    public SiteUserStore(StorageLayout layout, UserStore users) {
        this.layout = Objects.requireNonNull(layout, "layout");
        this.users = Objects.requireNonNull(users, "users");
    }

    /** The sub-user of {@code siteId} with this login name (case-insensitive), or empty. */
    public Optional<User> findByUsername(String siteId, String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        String wanted = username.trim();
        return list(siteId).stream().filter(user -> user.username().equalsIgnoreCase(wanted)).findFirst();
    }

    /** The sub-user of {@code siteId} with this stable principal id, or empty. */
    public Optional<User> findByPrincipalId(String siteId, String principalId) {
        return users.findByPrincipalId(file(siteId), principalId).flatMap(record -> believed(siteId, record, superadminIds()));
    }

    /** Every sub-user of {@code siteId}. */
    public List<User> list(String siteId) {
        Set<String> superadmins = superadminIds(); // asked once: it looks at the disk
        return users.list(file(siteId)).stream().flatMap(record -> believed(siteId, record, superadmins).stream()).toList();
    }

    /**
     * Changes the stored sub-user with {@code principalId} ({@link UserStore#update}: {@code change} sees the record as
     * it is now, and nothing is written when the user is gone).
     *
     * @return the record now stored, or empty when no user of the site has this id
     * @throws UsernameTakenException if the change would introduce a login name already in use on this site
     */
    public Optional<User> update(String siteId, String principalId, java.util.function.UnaryOperator<User> change) {
        if (isSuperadminsId(principalId)) {
            return Optional.empty();
        }
        dropSuperadminsRecords(siteId);
        return users.update(file(siteId), principalId, stored -> {
            User next = change.apply(stored.asSiteUser()).asSiteUser();
            requireNotASuperadminsName(siteId, Optional.of(stored), next);
            return next;
        });
    }

    /**
     * Stores a new sub-user in {@code siteId}'s store; to change one, use {@link #update}.
     *
     * <p>A site user and the tenant superadmins assigned to the site sign in on the same form, so a login name
     * is refused when the save introduces it ({@link UserStore#claimsNewName}: a new user, or a rename) and it is
     * already held — case-insensitively, trimmed — by another user of this site ({@link UserStore#save}) or by a
     * tenant superadmin assigned to this site (directly or through {@code "*"}). Without the second check a holder
     * of {@code MANAGE_USERS} could create a user named like the superadmin and sign in under that name. The
     * cross-file check is not atomic with an application-realm assignment made at the same instant; sign-in
     * resolves such a clash in favour of the superadmin ({@link SiteUserDetailsService}).
     *
     * @throws UsernameTakenException if the save would introduce a login name already in use on this site
     */
    public void save(String siteId, User user) {
        Objects.requireNonNull(user, "user");
        Path file = file(siteId);
        dropSuperadminsRecords(siteId);
        requireNotASuperadminsName(siteId, users.findByPrincipalId(file, user.principalId()), user);
        users.save(file, user);
    }

    /** Refuses a login name {@code user} introduces when a superadmin assigned to the site already signs in with it. */
    private void requireNotASuperadminsName(String siteId, Optional<User> previous, User user) {
        if (UserStore.claimsNewName(previous, user)) {
            boolean superadminHoldsIt = users.list(TenantMasterStore.file(layout)).stream()
                    .anyMatch(master -> master.assignedTo(siteId) && master.username().equalsIgnoreCase(user.username()));
            if (superadminHoldsIt) {
                throw new UsernameTakenException(user.username());
            }
        }
    }

    /** Removes a sub-user from {@code siteId}'s store. */
    public boolean delete(String siteId, String principalId) {
        return users.delete(file(siteId), principalId);
    }

    /** {@link #delete(String, String)}, provided {@code check} accepts the record as stored now (refusing by throwing). */
    public boolean delete(String siteId, String principalId, java.util.function.Consumer<User> check) {
        return users.delete(file(siteId), principalId, stored -> check.accept(stored.asSiteUser()));
    }

    /** Drops what was read of the site's file, for a test that writes it itself. */
    void evictForTest(String siteId) {
        users.evict(file(siteId));
    }

    /**
     * What is believed of a record of a site's file. One with a superadmin's id is left out everywhere, as if it were not
     * there: whatever is remembered by id (a reset link, a session, an API token) would otherwise lead from the site's
     * record to the superadmin, or the other way round.
     */
    private Optional<User> believed(String siteId, User record, Set<String> superadmins) {
        if (superadmins.contains(record.principalId())) {
            if (firstTime(siteId, record)) {
                log.warn("{} has a user '{}' with the id of a site superadmin ({}): it is ignored, and removed when the "
                        + "site's users next change. No release writes such a record: find out who edited the file or "
                        + "restored it", file(siteId), LogSafe.value(record.username(), 80), record.principalId());
            }
            return Optional.empty();
        }
        User believed = record.asSiteUser();
        if (believed != record && firstTime(siteId, record)) {
            log.warn("the user '{}' in {} calls itself a superadmin or names other sites: it is an ordinary user of this "
                    + "site", LogSafe.value(record.username(), 80), file(siteId));
        }
        return Optional.of(believed);
    }

    private boolean firstTime(String siteId, User record) {
        return reported.add(siteId + '|' + record.principalId());
    }

    /** Takes the records with a superadmin's id out of the site's file: nothing reads them, and their names are free. */
    private void dropSuperadminsRecords(String siteId) {
        for (User record : users.list(file(siteId))) {
            if (isSuperadminsId(record.principalId()) && users.delete(file(siteId), record.principalId())) {
                log.warn("removed the user '{}' from {}: it had the id of a site superadmin ({})",
                        LogSafe.value(record.username(), 80), file(siteId), record.principalId());
            }
        }
    }

    private Set<String> superadminIds() {
        return users.list(TenantMasterStore.file(layout)).stream().map(User::principalId).collect(Collectors.toSet());
    }

    private boolean isSuperadminsId(String principalId) {
        return superadminIds().contains(principalId);
    }

    private Path file(String siteId) {
        return file(layout, siteId);
    }

    /** {@code siteId}'s {@code users.yml} under {@code layout} (traversal-safe: {@code siteDir} validates the id). */
    static Path file(StorageLayout layout, String siteId) {
        return layout.siteDir(siteId).resolve(FILE);
    }
}
