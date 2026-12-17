package mx.quest.runway.api.token;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import mx.quest.runway.storage.OwnerOnlyFiles;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * When and from where each API token was last used, per node.
 *
 * <p>Kept apart from the token records on purpose: a write here can never overwrite a revocation in
 * {@code api-tokens.yml}. Each node writes only its own file, {@code external/api-token-usage/<node>.yml}, at most
 * once a minute and at shutdown; the console merges every node's file with this node's unwritten entries and shows
 * the most recent use. A crash loses at most the last minute of "last used" times, never a token. Nothing is scheduled:
 * the write happens on a call that finds the last one more than a minute old.
 */
@Component
public class ApiTokenUsage {

    /** The directory under the external directory. */
    public static final String DIRECTORY = "api-token-usage";

    private static final Logger log = LoggerFactory.getLogger(ApiTokenUsage.class);

    /** One use: when (ISO 8601 with offset), from which client address, on which node. */
    public record Use(String at, String address, String node) {
    }

    /** One node's file. */
    public record UsageFile(Map<String, Use> tokens) {
        public UsageFile {
            tokens = tokens == null ? Map.of() : Map.copyOf(tokens);
        }
    }

    private final Path directory;
    private final YamlStore yaml;
    private final String node;
    private final Map<String, Use> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean dirty = new AtomicBoolean();
    private final AtomicLong lastFlush = new AtomicLong(System.nanoTime());

    private static final long FLUSH_INTERVAL_NANOS = java.time.Duration.ofMinutes(1).toNanos();

    public ApiTokenUsage(StorageLayout layout, YamlStore yaml) {
        this.directory = layout.external().resolve(DIRECTORY);
        this.yaml = yaml;
        this.node = nodeKey();
    }

    /**
     * Records a use of token {@code id} now, from {@code address}. Cheap: memory, plus this node's file rewritten at
     * most once a minute, on the calling thread (the kernel schedules nothing by default, so there is no timer).
     */
    public void record(String id, String address) {
        pending.put(id, new Use(OffsetDateTime.now().toString(), address, node));
        dirty.set(true);
        long now = System.nanoTime();
        long last = lastFlush.get();
        if (now - last >= FLUSH_INTERVAL_NANOS && lastFlush.compareAndSet(last, now)) {
            flush();
        }
    }

    /** The most recent use of {@code id} across every node's file and this node's unwritten entries. */
    public Optional<Use> lastUse(String id) {
        Use best = pending.get(id);
        for (UsageFile file : files().values()) {
            Use use = file.tokens().get(id);
            if (use != null && (best == null || newer(use, best))) {
                best = use;
            }
        }
        return Optional.ofNullable(best);
    }

    /** Writes this node's file if anything changed since the last write; also at shutdown. */
    @PreDestroy
    public void flush() {
        if (!dirty.getAndSet(false)) {
            return;
        }
        Path file = directory.resolve(node + ".yml");
        try {
            Files.createDirectories(directory);
            Map<String, Use> merged = new HashMap<>(yaml.read(file, UsageFile.class)
                    .map(UsageFile::tokens).orElse(Map.of()));
            merged.putAll(pending);
            yaml.write(file, new UsageFile(merged));
            OwnerOnlyFiles.restrictToOwner(file);
        } catch (IOException | RuntimeException e) {
            dirty.set(true); // try again next time
            log.warn("cannot write API token usage to {}: {}", file, e.toString());
        }
    }

    /** Drops a token's entries from this node's memory (the files keep theirs until the next write merges). */
    public void forget(String id) {
        pending.remove(id);
    }

    private Map<Path, UsageFile> files() {
        Map<Path, UsageFile> files = new HashMap<>();
        if (!Files.isDirectory(directory)) {
            return files;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.yml")) {
            for (Path file : stream) {
                try {
                    yaml.read(file, UsageFile.class).ifPresent(usage -> files.put(file, usage));
                } catch (IOException | RuntimeException unreadable) {
                    log.debug("skipping unreadable token usage file {}", file);
                }
            }
        } catch (IOException e) {
            log.debug("cannot list {}", directory);
        }
        return files;
    }

    private static boolean newer(Use a, Use b) {
        return OffsetDateTime.parse(a.at()).isAfter(OffsetDateTime.parse(b.at()));
    }

    /** This node's file name: the host name made path-safe. */
    private static String nodeKey() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            host = "node";
        }
        String safe = host.replaceAll("[^A-Za-z0-9._-]", "_");
        return PathSafety.isSafeId(safe) ? safe : "node";
    }
}
