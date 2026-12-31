package mx.quest.runway.security;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import mx.quest.runway.event.KernelEventOrder;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.storage.FileStamp;
import mx.quest.runway.twofactor.ClusterGuard;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import mx.quest.runway.storage.StoreCache;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * The realm-agnostic user-store primitive — typed read/find/list/save/delete over a
 * {@link UserFile} YAML file, built on {@link YamlStore} (atomic writes + per-file write
 * serialization), a {@link StoreCache} over hot reads, and a per-file lock that makes each
 * read-modify-write upsert atomic against concurrent writers in this process. It mirrors
 * {@link mx.quest.runway.site.SiteStore} but operates on an explicit file {@link Path} per call, so
 * one instance serves the application store, the tenant-master store, and every per-tenant store; the
 * three concrete realm stores (later slices) bind their own files.
 *
 * <p>Identity within a file is the {@link User#principalId()}: {@link #save(Path, User)} upserts by
 * principal id, and {@link #findByUsername(Path, String)} matches the login name case-insensitively. Login
 * names are unique within a file ({@link #save} refuses to introduce a duplicate); uniqueness <em>across</em>
 * files (a site user against the tenant superadmins assigned to that site) is the realm stores' check.
 * This layer does no realm or master-pin validation — that is the concrete stores' fail-closed load
 * check; here an absent file is simply an {@linkplain UserFile#empty() empty} store.
 */
@Component
public class UserStore {

    private static final Logger log = LoggerFactory.getLogger(UserStore.class);

    private final YamlStore yaml;
    private final ClusterGuard cluster;
    /** The accounts with a reserved name already logged, so that each is said once. */
    private final Set<String> reported = ConcurrentHashMap.newKeySet();
    private final StoreCache<String, Cached> cache = new StoreCache<>(256);
    private final ConcurrentMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    /** For one node, or a tool that runs without the server. */
    public UserStore(YamlStore yaml) {
        this(yaml, ClusterGuard.singleNode());
    }

    @Autowired
    public UserStore(YamlStore yaml, ObjectProvider<ClusterGuard> cluster) {
        this(yaml, cluster.getIfAvailable(ClusterGuard::singleNode));
    }

    private UserStore(YamlStore yaml, ClusterGuard cluster) {
        this.yaml = Objects.requireNonNull(yaml, "yaml");
        this.cluster = cluster;
    }

    /**
     * The file's name for the grid's lock, the same on every node. A first sign-in through a provider writes these files too,
     * on whichever node it lands, and must not undo what an administrator stores on another at the same moment.
     */
    private static String gridName(Path file) {
        return "users|" + file.toAbsolutePath().normalize().getParent().getFileName() + "/" + file.getFileName();
    }

    /**
     * A site delete/restore rewrites that site's {@code users.yml} wholesale. This store is keyed by file path
     * and realm-agnostic, so it drops its whole cache — no stale user file (which could keep an old credential
     * alive after a restore) may survive. Rare event; the small cache re-warms on the next read.
     */
    @EventListener
    @Order(KernelEventOrder.STORES)
    public void onSiteChanged(SiteChangedEvent event) {
        if (event.isWholesaleReplacement()) {
            cache.invalidateAll();
        }
    }

    /** Every user in {@code file}, in file order (empty when the file is absent). */
    public List<User> list(Path file) {
        return cached(file).users();
    }

    /** The user in {@code file} whose login name matches {@code username} (case-insensitive), or empty. */
    public Optional<User> findByUsername(Path file, String username) {
        if (username == null || username.isBlank()) {
            return Optional.empty();
        }
        String wanted = username.trim();
        return list(file).stream().filter(user -> user.username().equalsIgnoreCase(wanted)).findFirst();
    }

    /** The user in {@code file} with this stable principal id, or empty. */
    public Optional<User> findByPrincipalId(Path file, String principalId) {
        if (principalId == null) {
            return Optional.empty();
        }
        return list(file).stream().filter(user -> user.principalId().equals(principalId)).findFirst();
    }

    /**
     * Changes the stored user with {@code principalId}: {@code change} receives the record as it is in the file now
     * and returns the new one, read and written under the file's lock. This is how every change of an existing user is
     * made. A change built on a record read earlier would write back every field as it was then: a suspension made in
     * between would be undone, and a user deleted in between would come back. Here the change sees the suspension, and
     * nothing is written when the user is gone.
     *
     * <p>Keep {@code change} quick (hash a password before the call, not inside it). If it throws, nothing is written.
     *
     * @return the record now stored (the unchanged one when {@code change} returned an equal one), or empty when no
     *         user has this id
     * @throws UsernameTakenException if the change would introduce a login name another principal holds
     */
    public Optional<User> update(Path file, String principalId, UnaryOperator<User> change) {
        Objects.requireNonNull(change, "change");
        if (principalId == null) {
            return Optional.empty();
        }
        // Dropped even when nothing is written: the record in the file may be newer than the one cached here (another
        // node of a cluster wrote it), and a caller that finds it changed must read the new one next time.
        cache.invalidate(key(file));
        User next;
        ReentrantLock lock = lockFor(file);
        lock.lock();
        try (ClusterGuard.Held held = cluster.hold(gridName(file))) {
            List<User> current = read(file).users();
            cache.invalidate(key(file)); // the change may read the store: it must see the file as it is
            User stored = current.stream().filter(user -> user.principalId().equals(principalId)).findFirst()
                    .orElse(null);
            if (stored == null) {
                return Optional.empty();
            }
            next = Objects.requireNonNull(change.apply(stored), "change result");
            if (!next.principalId().equals(principalId)) {
                throw new IllegalArgumentException("a change cannot give a user another principal id");
            }
            if (next.equals(stored)) {
                return Optional.of(stored);
            }
            requireFreeName(current, stored, next);
            User replacement = next;
            write(file, new UserFile(current.stream().map(user -> user == stored ? replacement : user).toList()));
            cache.invalidate(key(file)); // before the lock goes: the next change must not see the list from before
        } finally {
            lock.unlock();
        }
        return Optional.of(next);
    }

    /**
     * Stores a <b>new</b> {@code user} in {@code file} atomically, then evicts the cache. A user already stored under
     * the same principal id is replaced; to change one, use {@link #update}, which works on the record as it is now.
     *
     * <p><b>Login names are unique within a file.</b> When the save <em>introduces</em> a name — a new principal,
     * or an existing one whose username changes other than in case — and another principal in the same file
     * already answers to it (case-insensitive, trimmed; {@link #findByUsername}'s match), the save is refused
     * under the file lock, so two concurrent creates of the same name cannot both land. A clash already on disk
     * does not block a save that keeps the name (a password reset or a suspend of either account).
     *
     * @throws UsernameTakenException if the save would introduce a login name another principal holds
     */
    public void save(Path file, User user) {
        Objects.requireNonNull(user, "user");
        ReentrantLock lock = lockFor(file);
        lock.lock();
        try (ClusterGuard.Held held = cluster.hold(gridName(file))) {
            List<User> current = read(file).users();
            Optional<User> previous = current.stream()
                    .filter(existing -> existing.principalId().equals(user.principalId())).findFirst();
            requireFreeName(current, previous.orElse(null), user);
            List<User> updated = new ArrayList<>();
            boolean replaced = false;
            for (User existing : current) {
                if (existing.principalId().equals(user.principalId())) {
                    updated.add(user);
                    replaced = true;
                } else {
                    updated.add(existing);
                }
            }
            if (!replaced) {
                updated.add(user);
            }
            write(file, new UserFile(updated));
        } finally {
            lock.unlock();
        }
        cache.invalidate(key(file));
    }

    /**
     * Refuses {@code user} when it introduces a login name another principal of {@code current} holds, or one that reads
     * as an API token's or the server's ({@link User#reservedUsername}).
     */
    private static void requireFreeName(List<User> current, User previous, User user) {
        if (claimsNewName(Optional.ofNullable(previous), user) && User.reservedUsername(user.username())) {
            throw new IllegalArgumentException("a username cannot start with '" + User.RESERVED_USERNAME_PREFIX
                    + "', nor be 'system' or 'cli': the audit log writes API tokens and the server itself that way");
        }
        if (claimsNewName(Optional.ofNullable(previous), user) && current.stream()
                .anyMatch(other -> !other.principalId().equals(user.principalId())
                        && looksLike(other.username(), user.username()))) {
            throw new UsernameTakenException(user.username());
        }
    }

    /** The same name for {@link #findByUsername}, or one with the same lower-case form: earlier releases do not start with both. */
    private static boolean looksLike(String one, String other) {
        return one.equalsIgnoreCase(other) || one.toLowerCase(Locale.ROOT).equals(other.toLowerCase(Locale.ROOT));
    }

    /**
     * Removes the user with {@code principalId} from {@code file} atomically.
     *
     * @return {@code true} if a user was removed
     */
    public boolean delete(Path file, String principalId) {
        return delete(file, principalId, user -> { });
    }

    /**
     * {@link #delete(Path, String)}, provided {@code check} accepts the record as it is stored now: it runs under the
     * file's lock and refuses by throwing, so what it verified still holds when the user goes.
     */
    public boolean delete(Path file, String principalId, Consumer<User> check) {
        if (principalId == null) {
            return false;
        }
        ReentrantLock lock = lockFor(file);
        lock.lock();
        try (ClusterGuard.Held held = cluster.hold(gridName(file))) {
            List<User> current = read(file).users();
            cache.invalidate(key(file)); // the check may read the store: it must see the file as it is
            current.stream().filter(user -> user.principalId().equals(principalId)).findFirst().ifPresent(check);
            List<User> updated = current.stream().filter(u -> !u.principalId().equals(principalId)).toList();
            if (updated.size() == current.size()) {
                return false;
            }
            write(file, new UserFile(updated));
            cache.invalidate(key(file)); // before the lock goes, as in update
        } finally {
            lock.unlock();
        }
        cache.invalidate(key(file));
        return true;
    }

    /**
     * Whether saving {@code updated} over {@code previous} (the same principal's stored record, if any) gives
     * that principal a login name it did not already answer to — a new principal, or a rename that is more than
     * a change of case. Only such a save is checked for clashes, so an existing on-disk clash never blocks an
     * unrelated edit.
     */
    static boolean claimsNewName(Optional<User> previous, User updated) {
        return previous.isEmpty() || !previous.get().username().equalsIgnoreCase(updated.username());
    }

    /** Drops {@code file}'s cache entry (call when its contents change out of band). */
    public void evict(Path file) {
        cache.invalidate(key(file));
    }

    /** A file's users, for as long as the file is the same one: another node of a cluster writes it too. */
    private UserFile cached(Path file) {
        Cached known = cache.get(key(file), k -> load(file));
        if (!known.stamp().isCurrent()) {
            cache.invalidate(key(file));
            known = cache.get(key(file), k -> load(file));
        }
        return known.users();
    }

    private Cached load(Path file) {
        FileStamp stamp = FileStamp.of(file); // before the read: a write in between shows as a change
        return new Cached(stamp, read(file));
    }

    private record Cached(FileStamp stamp, UserFile users) {
    }

    private UserFile read(Path file) {
        try {
            UserFile content = yaml.read(file, UserFile.class).orElseGet(UserFile::empty);
            for (User user : content.users()) {
                if (User.reservedUsername(user.username()) && reported.add(key(file) + '|' + user.principalId())) {
                    log.warn("the account '{}' in {} has a reserved name: it keeps working, but in the audit log it reads "
                            + "as an API token or as the server itself. Give the person an account with another name",
                            LogSafe.value(user.username(), 80), file);
                }
            }
            return content;
        } catch (IOException e) {
            throw new UncheckedIOException("reading user store " + file, e);
        }
    }

    private void write(Path file, UserFile content) {
        try {
            yaml.write(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException("writing user store " + file, e);
        }
    }

    private static String key(Path file) {
        return file.toAbsolutePath().normalize().toString();
    }

    private ReentrantLock lockFor(Path file) {
        return locks.computeIfAbsent(key(file), k -> new ReentrantLock());
    }
}
