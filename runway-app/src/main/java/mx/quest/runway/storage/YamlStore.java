package mx.quest.runway.storage;

import java.io.CharConversionException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.JacksonIOException;

/**
 * Reads and writes typed, immutable records as YAML files, with crash-safe atomic writes and
 * per-file serialization of concurrent in-process writers.
 *
 * <p>Single-JVM by design: a per-path {@link ReentrantLock} serializes concurrent writers (and
 * deletes) to the same file within this process; there is no multi-process writer support (that
 * is the database pattern, which is out of the kernel). Reads are lock-free — they always see a
 * complete file thanks to the atomic rename, never a partial write.
 */
public final class YamlStore {

    private final ConcurrentMap<Path, ReentrantLock> locks = new ConcurrentHashMap<>();

    /**
     * Reads the record stored in {@code file}, or {@link Optional#empty()} if the file does not
     * exist (an absent store is a normal "not configured yet" state, not an error).
     *
     * @throws MalformedYamlException if what the file holds is not a {@code type}: malformed YAML, text that is not
     *                     UTF-8, a value outside the ones the type knows, a required one missing. Jackson reports those
     *                     as an unchecked exception; it is turned into an {@link IOException} here, so a caller that
     *                     goes on past an unreadable file goes on past a malformed one too
     * @throws IOException if the file exists but cannot be read
     */
    public <T> Optional<T> read(Path file, Class<T> type) throws IOException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(type, "type");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try (InputStream in = Files.newInputStream(file)) {
            return Optional.ofNullable(Yaml.read(in, type));
        } catch (JacksonIOException failed) {
            if (failed.getCause() instanceof CharConversionException notUtf8) {
                throw malformed(file, type, notUtf8.getMessage());
            }
            throw failed.getCause(); // the disk failed while the file was being read: nothing is known of its content
        } catch (JacksonException malformed) {
            throw malformed(file, type, malformed.getOriginalMessage());
        }
    }

    /**
     * The refusal, without the file's text: the parser's message quotes the lines around the fault, indented by four
     * spaces, and in a settings file such a line may hold a secret. This message goes to logs. For the same reason
     * the parser's own exception is not kept as the cause.
     */
    private static MalformedYamlException malformed(Path file, Class<?> type, String parserSays) {
        String why = parserSays == null ? "" : parserSays.lines().filter(line -> !line.startsWith("    "))
                .map(String::strip).filter(line -> !line.isEmpty()).collect(Collectors.joining(" "));
        return new MalformedYamlException(file.getFileName() + " is not a readable " + type.getSimpleName() + ": " + why);
    }

    /** What a file set aside has after its own name, before the time. Not {@code .yml}, so nothing loads it. */
    private static final String ASIDE = ".malformed-";

    private static final DateTimeFormatter ASIDE_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    /**
     * Keeps a copy of a malformed file next to it, as {@code <name>.malformed-<UTC time>}, so that saving over the
     * file loses nothing a person could still rescue from it. The copy has the file's permissions; an earlier copy is
     * never replaced. The file itself stays until it is written.
     *
     * @return the copy
     * @throws IOException if the copy cannot be made; the file must then not be written over
     */
    public Path setAside(Path file) throws IOException {
        ReentrantLock lock = lockFor(file);
        lock.lock();
        try {
            String name = file.getFileName() + ASIDE + ASIDE_TIME.format(Instant.now());
            for (int copy = 1; ; copy++) {
                Path aside = file.resolveSibling(copy == 1 ? name : name + "-" + copy);
                try {
                    return Files.copy(file, aside, StandardCopyOption.COPY_ATTRIBUTES);
                } catch (FileAlreadyExistsException taken) {
                    // set aside twice within a second: the next name
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** Whether {@code name}, a file name or path, is that of a copy {@link #setAside} made. */
    public static boolean isSetAside(String name) {
        return name.substring(name.lastIndexOf('/') + 1).contains(".yml" + ASIDE);
    }

    /**
     * Atomically writes {@code value} to {@code file}, serialized against other writers to the
     * same file in this process.
     *
     * @throws IOException if the write fails
     */
    public <T> void write(Path file, T value) throws IOException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(value, "value");
        ReentrantLock lock = lockFor(file);
        lock.lock();
        try {
            AtomicFiles.write(file, out -> Yaml.write(out, value));
        } finally {
            lock.unlock();
        }
    }

    /** Whether a store file exists at {@code file}. */
    public boolean exists(Path file) {
        return Files.isRegularFile(Objects.requireNonNull(file, "file"));
    }

    /**
     * Deletes the store file if present, serialized against writers to the same file.
     *
     * @return {@code true} if a file was deleted
     * @throws IOException if the delete fails
     */
    public boolean delete(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        ReentrantLock lock = lockFor(file);
        lock.lock();
        try {
            return Files.deleteIfExists(file);
        } finally {
            lock.unlock();
        }
    }

    private ReentrantLock lockFor(Path file) {
        return locks.computeIfAbsent(file.toAbsolutePath().normalize(), key -> new ReentrantLock());
    }
}
