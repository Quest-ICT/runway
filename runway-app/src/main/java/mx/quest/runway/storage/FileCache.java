package mx.quest.runway.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What was read from a file, for as long as the file is the same one ({@link FileStamp}). Every request of somebody who
 * signed in through a provider asks, and another node of a cluster may write.
 */
public final class FileCache<T> {

    @FunctionalInterface
    public interface Reader<T> {
        T read(Path file) throws IOException;
    }

    private record Entry<T>(FileStamp stamp, T value) {
    }

    private final Map<Path, Entry<T>> entries = new ConcurrentHashMap<>();
    private final Reader<T> reader;
    private final T absent;

    /** @param absent what a missing file stands for */
    public FileCache(T absent, Reader<T> reader) {
        this.absent = absent;
        this.reader = reader;
    }

    public T get(Path file) throws IOException {
        Entry<T> known = entries.get(file);
        if (known == null || !known.stamp().isCurrent()) {
            FileStamp stamp = FileStamp.of(file); // before the read: a write in between shows as a change
            known = new Entry<>(stamp, Files.notExists(file) ? absent : reader.read(file));
            entries.put(file, known);
        }
        return known.value();
    }
}
