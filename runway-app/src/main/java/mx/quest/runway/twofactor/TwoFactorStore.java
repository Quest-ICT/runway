package mx.quest.runway.twofactor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;
import mx.quest.runway.storage.FileCache;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Where second factors are kept: {@code external/two-factor.yml} for platform accounts and site superadmins, and
 * {@code external/sites/<id>/two-factor.yml} for a site's own users.
 *
 * <p><b>Apart from the user records on purpose.</b> A release that does not know this feature drops the fields it does not
 * know when it rewrites {@code users.yml}; a file of its own survives a rollback and the way forward again.
 *
 * <p><b>Not cached</b>, except the ids ({@link #enrolmentId}): it is read when someone signs in and on a few screens, and
 * on a cluster another node may have written it.
 *
 * <p><b>An unreadable file is an error, never "no second factor".</b> Every method then throws
 * {@link UncheckedIOException}, so a damaged file stops a sign-in instead of letting it through on the password alone.
 */
@Component
public class TwoFactorStore {

    /** The file's name, in the external folder and in a site's folder. */
    public static final String FILE = "two-factor.yml";

    private final StorageLayout layout;
    private final YamlStore yaml;
    private final ConcurrentMap<Path, ReentrantLock> locks = new ConcurrentHashMap<>();

    /** The enrolment ids of a file, by principal. */
    private final FileCache<Map<String, String>> ids = new FileCache<>(Map.of(), file -> {
        Map<String, String> byPrincipal = new HashMap<>();
        read(file).forEach(e -> byPrincipal.put(e.principalId(), e.id()));
        return Map.copyOf(byPrincipal);
    });

    private final ClusterGuard cluster;

    /** For one node, or a tool that runs without the server. */
    public TwoFactorStore(StorageLayout layout, YamlStore yaml) {
        this(layout, yaml, ClusterGuard.singleNode());
    }

    @Autowired
    public TwoFactorStore(StorageLayout layout, YamlStore yaml, ObjectProvider<ClusterGuard> cluster) {
        this(layout, yaml, cluster.getIfAvailable(ClusterGuard::singleNode));
    }

    public TwoFactorStore(StorageLayout layout, YamlStore yaml, ClusterGuard cluster) {
        this.cluster = Objects.requireNonNull(cluster, "cluster");
        this.layout = Objects.requireNonNull(layout, "layout");
        this.yaml = Objects.requireNonNull(yaml, "yaml");
    }

    /**
     * What a file holds. A file without the list, or with an entry without its id, was damaged or edited wrongly: it is
     * refused, since reading it as "nobody has a second factor" would let everyone in on the password alone.
     */
    public record Accounts(List<Enrolment> accounts) {
        public Accounts {
            if (accounts == null) {
                throw new IllegalArgumentException("the list of accounts is missing");
            }
            if (accounts.stream().anyMatch(e -> e == null || e.id().isBlank())) {
                throw new IllegalArgumentException("an account has no enrolment id");
            }
            accounts = List.copyOf(accounts);
        }
    }

    public Optional<Enrolment> find(AccountRef account) {
        return list(account.siteId()).stream().filter(e -> e.principalId().equals(account.principalId())).findFirst();
    }

    /**
     * The id of the account's enrolment, or an empty text when it has none. Asked on every request of a signed-in person,
     * so the file is read again only when it changed.
     */
    public String enrolmentId(AccountRef account) {
        try {
            return ids.get(file(account.siteId())).getOrDefault(account.principalId(), "");
        } catch (IOException failed) {
            throw new UncheckedIOException("could not read " + FILE, failed);
        }
    }

    /** Every second factor of {@code siteId}'s own users, or the platform's and the superadmins' for {@code null}. */
    public List<Enrolment> list(String siteId) {
        return read(file(siteId));
    }

    /**
     * Changes one account's entry under the file's lock, which every node of a cluster respects. {@code change} receives the entry as stored now, or {@code null}
     * when there is none, and returns the new one, or {@code null} for none.
     */
    public void update(AccountRef account, UnaryOperator<Enrolment> change) {
        Path file = file(account.siteId());
        ReentrantLock lock = locks.computeIfAbsent(file.toAbsolutePath().normalize(), key -> new ReentrantLock());
        lock.lock();
        try (ClusterGuard.Held held = cluster.hold(account.siteId() == null ? FILE : account.siteId() + "/" + FILE)) {
            List<Enrolment> entries = new ArrayList<>(read(file));
            Enrolment stored = entries.stream().filter(e -> e.principalId().equals(account.principalId())).findFirst()
                    .orElse(null);
            Enrolment next = change.apply(stored);
            if (Objects.equals(stored, next)) {
                return;
            }
            if (next != null && !next.principalId().equals(account.principalId())) {
                throw new IllegalArgumentException("a change cannot move a second factor to another account");
            }
            if (account.siteId() != null && !Files.isDirectory(file.getParent())) {
                throw new IllegalStateException("the site is gone"); // never bring a deleted site's folder back
            }
            entries.removeIf(e -> e.principalId().equals(account.principalId()));
            if (next != null) {
                entries.add(next);
            }
            yaml.write(file, new Accounts(entries));
        } catch (IOException failed) {
            throw new UncheckedIOException("could not write " + file.getFileName(), failed);
        } finally {
            lock.unlock();
        }
    }

    private List<Enrolment> read(Path file) {
        try {
            Optional<Accounts> read = yaml.read(file, Accounts.class);
            if (read.isEmpty() && Files.exists(file)) {
                throw new IOException(file.getFileName() + " holds nothing");
            }
            return read.map(Accounts::accounts).orElse(List.of());
        } catch (IOException failed) {
            throw new UncheckedIOException("could not read " + file.getFileName(), failed);
        }
    }

    private Path file(String siteId) {
        return (siteId == null ? layout.external() : layout.siteDir(siteId)).resolve(FILE);
    }
}
