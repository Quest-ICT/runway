package mx.quest.runway.twofactor;

/**
 * What the nodes of a cluster agree on about second factors. They share the files, and each code, right or wrong, writes
 * one: without a common lock, two nodes could each write a copy that lacks the other's change, and somebody's second factor
 * would be gone.
 */
public interface ClusterGuard {

    /**
     * Holds {@code name} for the calling thread until the result is closed.
     *
     * @throws java.io.UncheckedIOException when it cannot be had in a few seconds; the caller then changes nothing, as when
     *                                       the file cannot be written
     */
    Held hold(String name);

    /**
     * Whether the caller is the first to use {@code key}. The lock makes this true already where every node sees the
     * others' writes at once; a shared folder that shows them late is why it is asked too. An error counts as "no".
     */
    boolean claim(String key);

    /** A lock held; closing it never throws. */
    interface Held extends AutoCloseable {
        @Override
        void close();
    }

    /** For a single node: the store's own lock is enough. */
    static ClusterGuard singleNode() {
        return new ClusterGuard() {
            @Override
            public Held hold(String name) {
                return () -> { };
            }

            @Override
            public boolean claim(String key) {
                return true;
            }
        };
    }
}
