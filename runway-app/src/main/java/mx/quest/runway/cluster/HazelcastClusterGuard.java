package mx.quest.runway.cluster;

import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.map.IMap;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.TimeUnit;
import mx.quest.runway.twofactor.ClusterGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The {@link ClusterGuard} over the grid. When the grid cannot answer, a change is refused rather than made alone. */
final class HazelcastClusterGuard implements ClusterGuard {

    private static final Logger log = LoggerFactory.getLogger(HazelcastClusterGuard.class);
    private static final long WAIT_SECONDS = 5;
    /** A node that dies holding a lock gives it up after this; a change takes milliseconds. */
    private static final long LEASE_SECONDS = 30;
    /** Longer than any code is accepted. */
    private static final long CLAIM_MINUTES = 5;

    private final HazelcastInstance hazelcast;

    HazelcastClusterGuard(HazelcastInstance hazelcast) {
        this.hazelcast = hazelcast;
    }

    @Override
    public Held hold(String name) {
        try {
            IMap<String, Boolean> locks = hazelcast.getMap("runway-two-factor-locks"); // throws too while a node stops
            if (locks.tryLock(name, WAIT_SECONDS, TimeUnit.SECONDS, LEASE_SECONDS, TimeUnit.SECONDS)) {
                return () -> {
                    try {
                        locks.unlock(name);
                    } catch (RuntimeException gone) {
                        log.warn("the cluster lock on {} was given up already: {}", name, gone.toString());
                    }
                };
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw refused("stopped while waiting for " + name + "; it was not changed", interrupted);
        } catch (RuntimeException unreachable) {
            throw refused("the cluster does not answer, so " + name + " was not changed", unreachable);
        }
        throw refused("another node holds " + name + "; it was not changed", null);
    }

    private static UncheckedIOException refused(String why, Exception cause) {
        return new UncheckedIOException(new IOException(why, cause));
    }

    @Override
    public boolean claim(String key) {
        try {
            return hazelcast.<String, Boolean>getMap("runway-two-factor-claims")
                    .putIfAbsent(key, Boolean.TRUE, CLAIM_MINUTES, TimeUnit.MINUTES) == null;
        } catch (RuntimeException unreachable) {
            log.warn("a two-factor code was refused because the cluster did not answer: {}", unreachable.toString());
            return false;
        }
    }
}
