package mx.quest.runway.sso;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import mx.quest.runway.storage.FileCache;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.ClusterGuard;

/**
 * Reads and changes {@link SsoSettings}.
 *
 * <p>While the file cannot be read there is no single sign-on, and passwords work: refusing them as well would leave only
 * the pinned superadmin able to get in, on every console, for a damaged file.
 */
@Component
public class SsoSettingsStore {

    public static final String FILE = "sso.yml";
    private static final Logger log = LoggerFactory.getLogger(SsoSettingsStore.class);

    private final StorageLayout layout;
    private final YamlStore yaml;
    private final ClusterGuard cluster;
    /** The problem that was logged last, while it lasts. */
    private volatile String reported;
    private final FileCache<SsoSettings> cache = new FileCache<>(SsoSettings.NONE, file -> read());

    public SsoSettingsStore(StorageLayout layout, YamlStore yaml, ObjectProvider<ClusterGuard> cluster) {
        this.layout = Objects.requireNonNull(layout, "layout");
        this.yaml = Objects.requireNonNull(yaml, "yaml");
        this.cluster = cluster.getIfAvailable(ClusterGuard::singleNode);
    }

    public SsoSettings current() {
        try {
            return strict();
        } catch (UncheckedIOException unreadable) {
            String problem = unreadable.getCause().toString();
            if (!problem.equals(reported)) { // asked on every request: said once
                reported = problem;
                log.error("{} cannot be read, so nobody can sign in through a provider and passwords are accepted "
                        + "everywhere: {}", FILE, problem);
            }
            return SsoSettings.NONE;
        }
    }

    /** {@link #current()} for whoever must tell "no provider" from "cannot be read". */
    public SsoSettings strict() {
        try {
            SsoSettings read = cache.get(file());
            reported = null;
            return read;
        } catch (IOException unreadable) {
            throw new UncheckedIOException(FILE + " cannot be read", unreadable);
        }
    }

    public boolean readable() {
        try {
            read();
            return true;
        } catch (IOException unreadable) {
            return false;
        }
    }

    /**
     * Changes the settings as they are now, which no other change can come between.
     *
     * @throws UncheckedIOException when the file cannot be read or written; a damaged one is never written over
     */
    public synchronized SsoSettings change(UnaryOperator<SsoSettings> change) {
        try (ClusterGuard.Held held = cluster.hold(FILE)) {
            SsoSettings before = read();
            SsoSettings after = change.apply(before);
            if (!after.equals(before)) {
                yaml.write(file(), after);
            }
            return after;
        } catch (IOException failed) {
            throw new UncheckedIOException("could not change " + FILE, failed);
        }
    }

    private SsoSettings read() throws IOException {
        SsoSettings read = yaml.read(file(), SsoSettings.class).orElse(null);
        if (read == null && Files.exists(file())) {
            throw new IOException(FILE + " holds nothing");
        }
        return read == null ? SsoSettings.NONE : read;
    }

    private Path file() {
        return layout.external().resolve(FILE);
    }
}
