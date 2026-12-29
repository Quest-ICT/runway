package mx.quest.runway.platform;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import mx.quest.runway.event.ClusterReplay;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Reads and writes {@code external/platform.yml} — the {@link PlatformSettings}. A single small file at the
 * external root (part of the trusted computing base: never web-served, and deliberately <b>outside every
 * tenant folder</b> so the platform's own decisions never leak into a tenant backup). Cached in-process and
 * refreshed on write; an absent file reads as {@link PlatformSettings#EMPTY}.
 *
 * <p>Read-hot on the site-resolution fallback path ({@link mx.quest.runway.site.SiteResolver} consults the
 * catch-all default site for every unmatched host), hence the cache.
 *
 * <h2>One file, one monitor: every change goes through {@link #update}</h2>
 * Many screens write this one file (Platform settings, Server settings, site quotas, embed hosts, log levels), and
 * so does the site-deletion listener. A change is a read-modify-write: {@link #update} runs it under this store's
 * monitor, against the latest settings, so two changes to different fields made at the same moment both survive.
 * There is deliberately no public "save this whole record": {@code save(get().withX(..))} reads outside the lock
 * and silently loses whatever another writer saved in between.
 *
 * <h2>When the file cannot be read</h2>
 * At the start there is nothing to go on with, so the server does not start. Later, when another node's change makes this
 * one read the file again, the settings it has stay in force until the file can be read: it is tried again every few
 * seconds, and the log says so once. Nothing is written over a file that could not be read.
 *
 * <p>The third-party hosts are read through {@link #hosts()}, which leaves out what no policy can take.
 */
@Component
public class PlatformSettingsStore {

    private static final Logger log = LoggerFactory.getLogger(PlatformSettingsStore.class);
    private static final String FILE = "platform.yml";
    /** How long a file that cannot be read is left alone before the next try. */
    static final long RETRY_NANOS = 5_000_000_000L;

    /** The settings in force and what they say of third-party hosts, always of one reading. */
    private record Snapshot(PlatformSettings settings, ThirdPartyHosts hosts) {
    }

    private final StorageLayout layout;
    private final YamlStore store;
    private final ApplicationEventPublisher events;
    private final LongSupplier nanoTime;
    private volatile Snapshot cached;
    /** Another node wrote the file: read it again, from {@link #readAt} on. */
    private volatile boolean stale;
    private volatile long readAt;
    /** What was last logged about the file, so that it is said once and not at every try or save. */
    private String unreadable;
    private Set<String> warned = Set.of();

    /** Without anyone to tell about a change (a tool or a test). */
    public PlatformSettingsStore(StorageLayout layout, YamlStore store) {
        this(layout, store, event -> { });
    }

    /** @param events told of every change with a {@link PlatformSettingsChangedEvent}, so other nodes read the file again */
    @Autowired
    public PlatformSettingsStore(StorageLayout layout, YamlStore store, ApplicationEventPublisher events) {
        this(layout, store, events, System::nanoTime);
    }

    PlatformSettingsStore(StorageLayout layout, YamlStore store, ApplicationEventPublisher events,
                          LongSupplier nanoTime) {
        this.events = Objects.requireNonNull(events, "events");
        this.layout = Objects.requireNonNull(layout, "layout");
        this.store = Objects.requireNonNull(store, "store");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    /** The current platform settings (never {@code null}; {@link PlatformSettings#EMPTY} when the file is absent). */
    public PlatformSettings get() {
        return snapshot().settings();
    }

    /** The third-party hosts of the current settings that a policy can take. */
    public ThirdPartyHosts hosts() {
        return snapshot().hosts();
    }

    private Snapshot snapshot() {
        Snapshot now = cached;
        if (now != null && !readAgain()) {
            return now;
        }
        synchronized (this) {
            if (cached == null) {
                accept(load());
            } else if (readAgain()) {
                try {
                    accept(load());
                } catch (UncheckedIOException e) {
                    readAt = nanoTime.getAsLong() + RETRY_NANOS;
                    String problem = LogSafe.value(String.valueOf(e.getCause()), 500);
                    if (!problem.equals(unreadable)) {
                        unreadable = problem;
                        log.warn("could not read {} after another node changed it: {}; the settings read before stay "
                                + "in force until it can be read", FILE, problem);
                    }
                }
            }
            return cached;
        }
    }

    private boolean readAgain() {
        return stale && nanoTime.getAsLong() - readAt >= 0;
    }

    /** Makes {@code settings} the ones in force; under this store's monitor. */
    private void accept(PlatformSettings settings) {
        Set<String> problems = new HashSet<>();
        ThirdPartyHosts hosts = ThirdPartyHosts.of(settings, problem -> {
            if (problems.add(problem) && !warned.contains(problem)) {
                log.warn("{}: {}", FILE, LogSafe.value(problem, 500));
            }
        });
        warned = problems;
        unreadable = null;
        stale = false;
        cached = new Snapshot(settings, hosts);
    }

    /**
     * Atomically changes the settings: {@code change} receives the latest settings and returns the new ones, which
     * are written to disk and are what every later reader sees. Runs under this store's monitor, so keep
     * {@code change} pure and cheap (no events; a check that must see the latest state, such as whether a site still
     * exists, may read it); if it throws, nothing is written. A change that returns the settings unchanged (the same
     * object, or equal ones) writes nothing: a screen that saves the same value again does not rewrite the file.
     *
     * @return the settings now in force
     */
    public PlatformSettings update(UnaryOperator<PlatformSettings> change) {
        Objects.requireNonNull(change, "change");
        if (write(change)) {
            events.publishEvent(new PlatformSettingsChangedEvent()); // outside the monitor
        }
        return get();
    }

    /** Has the file read again when another node changed it; this node's own change is already in the cache. */
    @EventListener
    public void onChanged(PlatformSettingsChangedEvent event) {
        if (ClusterReplay.active()) {
            synchronized (this) {
                readAt = nanoTime.getAsLong();
                stale = true;
            }
        }
    }

    private synchronized boolean write(UnaryOperator<PlatformSettings> change) {
        if (cached == null || stale) {
            accept(load()); // never build on, or write over, what another node saved and this one could not read
        }
        PlatformSettings current = cached.settings();
        PlatformSettings next = Objects.requireNonNull(change.apply(current), "change result");
        if (next == current || next.equals(current)) {
            return false;
        }
        try {
            store.write(file(), next);
        } catch (IOException e) {
            throw new UncheckedIOException("writing platform.yml", e);
        }
        accept(next);
        return true;
    }

    private PlatformSettings load() {
        try {
            return store.read(file(), PlatformSettings.class).orElse(PlatformSettings.EMPTY);
        } catch (IOException e) {
            throw new UncheckedIOException("reading platform.yml", e);
        }
    }

    private Path file() {
        return layout.external().resolve(FILE);
    }
}
