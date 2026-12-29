package mx.quest.runway.storage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;

/**
 * A file on its way into a site: its size, known before anything is read, and its bytes, read only when it is stored.
 * Everything that decides whether a file may be stored (its name, its type, its size, the room left) needs the size
 * alone, so a refused file and a dry run read nothing, and a stored one is copied through a small buffer instead of
 * being held in memory.
 */
public final class IncomingFile {

    private static final int BUFFER = 64 * 1024;

    /** Opens the bytes, from the first one. */
    @FunctionalInterface
    public interface Source {
        InputStream open() throws IOException;
    }

    private final long size;
    private final Source source;

    private IncomingFile(long size, Source source) {
        this.size = size;
        this.source = Objects.requireNonNull(source, "source");
    }

    /** A file of {@code size} bytes that {@code source} gives. */
    public static IncomingFile of(long size, Source source) {
        return new IncomingFile(size, source);
    }

    /** A file already in memory: a small text sent inside a request. */
    public static IncomingFile of(byte[] bytes) {
        return new IncomingFile(bytes.length, () -> new ByteArrayInputStream(bytes));
    }

    /** Its size in bytes. */
    public long size() {
        return size;
    }

    /**
     * Copies the bytes to {@code out}, through a buffer of fixed size.
     *
     * @throws IOException when the source gives fewer or more bytes than {@link #size()}: what was checked is then not
     *                     what would be stored
     */
    public void copyTo(OutputStream out) throws IOException {
        byte[] buffer = new byte[BUFFER];
        long copied = 0;
        try (InputStream in = source.open()) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                copied += read;
                if (copied > size) {
                    throw new IOException("the file has more than the " + size + " bytes it was announced with");
                }
                out.write(buffer, 0, read);
            }
        }
        if (copied != size) {
            throw new IOException("the file has " + copied + " bytes, not the " + size + " it was announced with");
        }
    }

    /**
     * The bytes, in memory, for what cannot work on a stream (drawing an image). Check {@link #size()} against a small
     * limit first: that check is what bounds the memory.
     *
     * @throws IOException as {@link #copyTo}
     */
    public byte[] readAll() throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.toIntExact(size));
        copyTo(out);
        return out.toByteArray();
    }
}
