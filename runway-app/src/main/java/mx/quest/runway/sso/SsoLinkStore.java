package mx.quest.runway.sso;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.FileCache;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.ClusterGuard;

/**
 * Which person at a provider is which account: {@code external/sso-links.yml} for platform accounts and site superadmins,
 * {@code sites/<id>/sso-links.yml} for a site's own users. A file of its own, like the second factors', so that a release
 * that does not know it leaves it alone.
 *
 * <p>A site's file comes back with a backup that a site administrator may have written. It says no more than the site's
 * {@code users.yml}: whoever reads a link looks its account up among that site's users.
 */
@Component
public class SsoLinkStore {

    public static final String FILE = "sso-links.yml";

    /**
     * One link.
     *
     * @param id         a random id, which a session made through the link carries
     * @param issuer     the provider's issuer, exactly; with {@code subject} it is the person
     * @param realm      the account's realm: one person may have a platform account and a site superadmin's
     * @param created    whether the account was made by a provider's rule, which must then still admit the person
     * @param linkedAt   when, in milliseconds
     * @param shownAs    what the provider called the person then, for people to read; never compared with anything
     */
    public record Link(String id, String issuer, String subject, Realm realm, String principalId, boolean created,
                       long linkedAt, String shownAs) {
        public Link {
            if (blank(id) || blank(issuer) || blank(subject) || realm == null || blank(principalId)) {
                throw new IllegalArgumentException("a link is incomplete");
            }
            shownAs = shownAs == null ? "" : shownAs;
        }

        private static boolean blank(String text) {
            return text == null || text.isBlank();
        }

        boolean isOf(String theirIssuer, String theirSubject) {
            return issuer.equals(theirIssuer) && subject.equals(theirSubject);
        }
    }

    /**
     * What a file holds.
     *
     * @param bound the principal ids of accounts made by a rule whose person unlinked them: linked again, they still answer
     *              to the rule
     */
    public record Links(List<Link> links, List<String> bound) {
        public Links(List<Link> links) {
            this(links, List.of());
        }

        public Links {
            bound = bound == null ? List.of() : List.copyOf(bound);
            if (links == null || links.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("the list of links is missing or incomplete");
            }
            links = List.copyOf(links);
        }
    }

    private final StorageLayout layout;
    private final YamlStore yaml;
    private final ClusterGuard cluster;
    private final ConcurrentMap<Path, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final FileCache<Links> cache = new FileCache<>(new Links(List.of()), this::read);

    public SsoLinkStore(StorageLayout layout, YamlStore yaml, ObjectProvider<ClusterGuard> cluster) {
        this.layout = Objects.requireNonNull(layout, "layout");
        this.yaml = Objects.requireNonNull(yaml, "yaml");
        this.cluster = cluster.getIfAvailable(ClusterGuard::singleNode);
    }

    /** The links in {@code siteId}'s file, or the platform's for {@code null}. */
    public List<Link> list(String siteId) {
        try {
            return cache.get(file(siteId)).links();
        } catch (IOException failed) {
            throw new UncheckedIOException("could not read " + FILE, failed);
        }
    }

    /** The accounts of one person in that file, the earliest link first. */
    public List<Link> of(String siteId, Realm realm, String issuer, String subject) {
        return list(siteId).stream().filter(link -> link.realm() == realm && link.isOf(issuer, subject)).toList();
    }

    public List<Link> of(AccountRef account, Realm realm) {
        return list(account.siteId()).stream()
                .filter(link -> link.realm() == realm && link.principalId().equals(account.principalId())).toList();
    }

    public Optional<Link> find(String siteId, String id) {
        return list(siteId).stream().filter(link -> link.id().equals(id)).findFirst();
    }

    /**
     * Links {@code person} to the account; the link that is there already, if there is one. An account made by a rule stays
     * bound to it: whatever else is linked to it later counts as made by a rule too, and is asked for at every sign-in.
     *
     * @return empty when the account is linked to somebody else at the same issuer
     */
    public Optional<Link> add(AccountRef account, Realm realm, ProvenIdentity person, boolean created, long now) {
        return add(account, realm, person.issuer(), person.subject(), person.shownAs(), created, now);
    }

    public Optional<Link> add(AccountRef account, Realm realm, String issuer, String subject, String shownAs,
                              boolean created, long now) {
        AtomicReference<Link> result = new AtomicReference<>();
        change(account.siteId(), links -> {
            List<Link> own = links.stream().filter(link -> link.realm() == realm
                    && link.principalId().equals(account.principalId())).toList();
            Optional<Link> there = own.stream().filter(link -> link.issuer().equals(issuer)).findFirst();
            if (there.isPresent()) {
                result.set(there.get().isOf(issuer, subject) ? there.get() : null);
                return links;
            }
            result.set(new Link(UUID.randomUUID().toString(), issuer, subject, realm,
                    account.principalId(), created || own.stream().anyMatch(Link::created)
                    || bound(account.siteId()).contains(account.principalId()), now, shownAs));
            List<Link> more = new ArrayList<>(links);
            more.add(result.get());
            return more;
        });
        return Optional.ofNullable(result.get());
    }

    private List<String> bound(String siteId) {
        try {
            return cache.get(file(siteId)).bound();
        } catch (IOException failed) {
            throw new UncheckedIOException("could not read " + FILE, failed);
        }
    }

    /**
     * Removes one link of the account, by its own person; the sessions made through it end on their next request. An account
     * made by a rule stays bound to it ({@link Links#bound}); {@link #forget}, an administrator's, lets it go.
     */
    public boolean remove(AccountRef account, Realm realm, String id) {
        boolean[] removed = {false};
        changeAll(account.siteId(), all -> {
            Optional<Link> gone = all.links().stream().filter(link -> link.id().equals(id) && link.realm() == realm
                    && link.principalId().equals(account.principalId())).findFirst();
            removed[0] = gone.isPresent();
            if (gone.isEmpty()) {
                return all;
            }
            List<String> bound = new ArrayList<>(all.bound());
            if (gone.get().created() && !bound.contains(account.principalId())) {
                bound.add(account.principalId());
            }
            return new Links(all.links().stream().filter(link -> link != gone.get()).toList(), bound);
        });
        return removed[0];
    }

    /** Removes every link of an account that is deleted, or that an administrator unlinks, and what bound it to a rule. */
    public void forget(AccountRef account, Realm realm) {
        changeAll(account.siteId(), all -> new Links(all.links().stream().filter(link -> !(link.realm() == realm
                && link.principalId().equals(account.principalId()))).toList(),
                all.bound().stream().filter(id -> !id.equals(account.principalId())).toList()));
    }

    private void change(String siteId, UnaryOperator<List<Link>> change) {
        changeAll(siteId, all -> new Links(change.apply(all.links()), all.bound()));
    }

    private void changeAll(String siteId, UnaryOperator<Links> change) {
        Path file = file(siteId);
        ReentrantLock lock = locks.computeIfAbsent(file.toAbsolutePath().normalize(), key -> new ReentrantLock());
        lock.lock();
        try (ClusterGuard.Held held = cluster.hold(siteId == null ? FILE : siteId + "/" + FILE)) {
            Links before = Files.exists(file) ? read(file) : new Links(List.of());
            Links after = change.apply(before);
            if (after.equals(before)) {
                return;
            }
            if (siteId != null && !Files.isDirectory(file.getParent())) {
                throw new IOException("the site is gone"); // never bring a deleted site's folder back
            }
            yaml.write(file, after);
        } catch (IOException failed) {
            throw new UncheckedIOException("could not change " + FILE, failed);
        } finally {
            lock.unlock();
        }
    }

    private Links read(Path file) throws IOException {
        return yaml.read(file, Links.class).orElseThrow(() -> new IOException(FILE + " holds nothing"));
    }

    private Path file(String siteId) {
        return (siteId == null ? layout.external() : layout.siteDir(siteId)).resolve(FILE);
    }
}
