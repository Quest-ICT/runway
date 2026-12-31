package mx.quest.demo;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * A sliding-window limit per client address, for the routes anybody can call. <b>When to use one:</b> on every public route
 * that stores something, sends something or makes the server wait. Key it by
 * {@link mx.quest.runway.spi.model.RouteRequest#clientIp()}, the address after the kernel's trusted-proxy gate, never by a
 * header. It counts on this server only: on a cluster each node allows as many again.
 */
final class DemoRateLimit {

    static final long WINDOW_MILLIS = TimeUnit.MINUTES.toMillis(1);
    /** Above this many tracked addresses, stale ones are swept (bounds the limiter's memory). */
    private static final int MAX_TRACKED = 10_000;

    private final int perWindow;
    private final LongSupplier clockMillis;
    private final ConcurrentMap<String, Deque<Long>> recent = new ConcurrentHashMap<>();

    DemoRateLimit(int perWindow, LongSupplier clockMillis) {
        this.perWindow = perWindow;
        this.clockMillis = clockMillis;
    }

    /** Counts one request; an unknown address shares one bucket (fail-safe). */
    boolean allow(String clientIp) {
        long now = clockMillis.getAsLong();
        if (recent.size() > MAX_TRACKED) {
            recent.entrySet().removeIf(e -> {
                synchronized (e.getValue()) {
                    return e.getValue().isEmpty() || now - e.getValue().peekLast() >= WINDOW_MILLIS;
                }
            });
        }
        Deque<Long> times = recent.computeIfAbsent(clientIp == null ? "unknown" : clientIp, k -> new ArrayDeque<>());
        synchronized (times) {
            while (!times.isEmpty() && now - times.peekFirst() >= WINDOW_MILLIS) {
                times.pollFirst();
            }
            if (times.size() >= perWindow) {
                return false;
            }
            times.addLast(now);
            return true;
        }
    }
}
