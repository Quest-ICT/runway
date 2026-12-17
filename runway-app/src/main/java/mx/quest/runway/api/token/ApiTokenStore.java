package mx.quest.runway.api.token;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;
import mx.quest.runway.storage.OwnerOnlyFiles;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.springframework.stereotype.Component;

/**
 * The API token records, {@code external/api-tokens.yml}.
 *
 * <ul>
 *   <li><b>Outside every site folder,</b> so no backup carries a token and no restore brings one in.</li>
 *   <li><b>Owner-only</b> ({@code rw-------}) after every write. It holds only hashes, but its token ids and names
 *       are still nobody else's business.</li>
 *   <li><b>Read-latest-modify-write under one lock:</b> {@link #update} re-reads the file if it changed on disk,
 *       applies the change and writes atomically, so a revocation is never lost to a concurrent edit in this
 *       process.</li>
 *   <li><b>Freshness by modification time:</b> every read checks the file's modification time and re-reads it
 *       when another node (clustering, shared data directory) has written it, so a revocation made on one node
 *       holds on every node from its next call.</li>
 * </ul>
 *
 * <p>Last-used data is never written here (it is per node, in {@link ApiTokenUsage}), so a background usage write
 * can never overwrite a revocation.
 */
@Component
public class ApiTokenStore {

    /** The file's name under the external directory. */
    public static final String FILE_NAME = "api-tokens.yml";

    /** The file's shape: one list. */
    public record TokenFile(List<ApiToken> tokens) {
        public TokenFile {
            tokens = tokens == null ? List.of() : List.copyOf(tokens);
        }
    }

    private final Path file;
    private final YamlStore yaml;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile Snapshot snapshot = new Snapshot(List.of(), null);

    private record Snapshot(List<ApiToken> tokens, FileTime stamp) {
    }

    public ApiTokenStore(StorageLayout layout, YamlStore yaml) {
        this.file = layout.external().resolve(FILE_NAME);
        this.yaml = yaml;
    }

    /** Every token record, in file order. */
    public List<ApiToken> all() {
        return current().tokens();
    }

    /** The record with this id. */
    public Optional<ApiToken> find(String id) {
        return all().stream().filter(token -> token.id().equals(id)).findFirst();
    }

    /**
     * Applies {@code change} to the latest records and writes the result. The change runs under the store lock and
     * must not call back into this store.
     *
     * @return the records as written
     * @throws UncheckedIOException if the file cannot be read or written
     */
    public List<ApiToken> update(UnaryOperator<List<ApiToken>> change) {
        lock.lock();
        try {
            List<ApiToken> latest = new ArrayList<>(current().tokens());
            List<ApiToken> changed = List.copyOf(change.apply(latest));
            yaml.write(file, new TokenFile(changed));
            OwnerOnlyFiles.restrictToOwner(file);
            snapshot = new Snapshot(changed, stamp());
            return changed;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + file, e);
        } finally {
            lock.unlock();
        }
    }

    /** The cached records, re-read when the file's modification time differs from the one cached. */
    private Snapshot current() {
        Snapshot cached = snapshot;
        FileTime onDisk = stamp();
        if (java.util.Objects.equals(onDisk, cached.stamp())) {
            return cached;
        }
        lock.lock();
        try {
            onDisk = stamp();
            if (java.util.Objects.equals(onDisk, snapshot.stamp())) {
                return snapshot;
            }
            List<ApiToken> read = onDisk == null ? List.of()
                    : yaml.read(file, TokenFile.class).map(TokenFile::tokens).orElse(List.of());
            snapshot = new Snapshot(read, onDisk);
            return snapshot;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        } finally {
            lock.unlock();
        }
    }

    private FileTime stamp() {
        try {
            return Files.exists(file) ? Files.getLastModifiedTime(file) : null;
        } catch (IOException e) {
            return null;
        }
    }
}
