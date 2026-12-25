package mx.quest.protection;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Says when it is time to look whether a file changed, at most once every {@value #INTERVAL_SECONDS} seconds however
 * many requests ask, so that a change saved by another node that shares the data folder is taken over without a
 * restart. Between two looks a call costs one clock read; the caller that gets {@code true} compares the file's
 * {@link Stamp} with the one it last read.
 */
final class FileWatch {

    /** How long a look is good for, in seconds. */
    static final long INTERVAL_SECONDS = 5;

    private static final long INTERVAL_NANOS = INTERVAL_SECONDS * 1_000_000_000L;

    private final LongSupplier nanoTime;
    private final AtomicLong next;

    /** @param nanoTime a monotonic clock, as {@link System#nanoTime()} */
    FileWatch(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
        this.next = new AtomicLong(nanoTime.getAsLong() + INTERVAL_NANOS);
    }

    /** Whether this caller is the one that should look now. */
    boolean due() {
        long now = nanoTime.getAsLong();
        long at = next.get();
        return now - at >= 0 && next.compareAndSet(at, now + INTERVAL_NANOS);
    }

    /**
     * What tells one version of a file from another. Every save replaces the file by a rename, so a new version has a
     * new time and, where the file system has one, a new file key.
     */
    record Stamp(FileTime modified, long size, Object fileKey) {

        /** The file's stamp, or {@code null} when it is absent or cannot be read. */
        static Stamp of(Path file) {
            try {
                BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
                return new Stamp(a.lastModifiedTime(), a.size(), a.fileKey());
            } catch (IOException | RuntimeException absent) {
                return null;
            }
        }
    }
}
