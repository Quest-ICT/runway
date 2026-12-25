package mx.quest.protection;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import mx.quest.runway.storage.MalformedYamlException;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.CidrSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The mutable set of currently-blocked IPs and CIDRs consulted on <b>every</b> request by the DoS floor
 * ({@link RateLimitEdgeGuard}), plus the auto-escalation target of {@link TokenBucketRateLimiter}. It is the
 * platform-realm abuse blocklist (never per-tenant): a directly-reachable abuser is turned away before the
 * security chain.
 *
 * <h2>Manual vs. auto blocks — two lifecycles</h2>
 * <ul>
 *   <li><b>Manual</b> blocks (an operator's deliberate ban from the {@code /__app/dos} screen or the admin API) are
 *       <b>persisted</b> to {@code external/blocklist.yml} so they survive a restart. Only manual blocks are
 *       ever written; the file is rewritten on every manual block and unblock.</li>
 *   <li><b>Auto</b> blocks (a rate-limit breach escalated by {@link TokenBucketRateLimiter}) are
 *       <b>in-memory only</b> — ephemeral by design: they expire by their own timer and are re-earned by a
 *       still-abusive IP after a restart, so a transient flood never leaves a stale ban on disk. An automatic block
 *       names one client ({@link IpAddresses#client}): an IPv4 address, or an IPv6 {@code /64}. At most
 *       {@value #MAX_AUTOMATIC} are in force; past that, a new one ends the one that would have ended soonest.</li>
 * </ul>
 *
 * <h2>One form for every address</h2>
 * Blocks are kept, looked up and listed in the canonical form of {@link IpAddresses}, so a block matches however the
 * operator, the file, Jetty or a proxy wrote the address.
 *
 * <h2>Several nodes over one data folder</h2>
 * A manual change starts from the stored file, never from what this node remembers, so it keeps the blocks another
 * node added; and each node looks every few seconds whether the file changed ({@link FileWatch}) and takes it over.
 *
 * <h2>When the file fails</h2>
 * Blocks in force never depend on the file. A block or unblock that cannot be stored applies on this node at once, is
 * reported as {@linkplain #isUnsaved unsaved}, and is tried again at each look. A file that cannot be read is never
 * written over; a malformed one is replaced only after a copy of it was kept ({@link YamlStore#setAside}).
 *
 * <h2>Allowlist / loopback — never blockable</h2>
 * Loopback ({@code 127.0.0.0/8}, {@code ::1}) and the configured allowlist CIDRs are <b>always allowlisted</b>:
 * {@link #isAllowlisted(String)} short-circuits {@link #isBlocked(String)} (an allowlisted IP is never reported
 * blocked even if an entry somehow names it), and {@link #block} refuses an allowlisted target outright. This is
 * the safety rail against auto-blocking a health probe, a trusted proxy, or the operator's own loopback.
 *
 * <h2>Hot-path cost</h2>
 * {@link #match} is two map lookups plus a membership test against the small {@link CidrSet} of manually blocked
 * ranges. The allowlist check is likewise a cheap loopback test + small {@link CidrSet} lookup. Fail-<b>open</b>: any
 * fault in the check path returns "not blocked" so a blocklist bug can never turn away legitimate traffic — the
 * rate-limit floor still applies.
 *
 * <p>Thread-safe. Reads take no lock: the manual blocks are an immutable snapshot, the automatic ones a concurrent
 * map. Each kind has its own lock for changes, so a flood of automatic blocks never waits for a write to disk.
 */
public final class IpBlocklist {

    private static final Logger log = LoggerFactory.getLogger(IpBlocklist.class);

    /** The most automatic blocks in force at once. */
    static final int MAX_AUTOMATIC = 10_000;

    /** The order blocks are listed in: indefinite first, then the latest to end; equal ends by address. */
    private static final Comparator<Entry> LISTED =
            Comparator.comparingLong(IpBlocklist::end).reversed().thenComparing(Entry::ip);

    private final Path file;
    private final YamlStore yaml;
    private final CidrSet allowlist;

    /** Injectable epoch-seconds clock so expiry is deterministically testable. */
    private final LongSupplier nowSeconds;

    /** The manual blocks in force: replaced whole on every change. */
    private volatile Manual manual = Manual.of(Map.of(), Set.of());

    /** Held by every change of the manual blocks, from reading the file to swapping the snapshot. */
    private final ReentrantLock manualLock = new ReentrantLock();
    private final FileWatch watch;
    /** The version of the file the snapshot was read from; {@code null} to read it at the next look. */
    private FileWatch.Stamp readStamp;
    /** The malformed version of the file last warned about. */
    private FileWatch.Stamp malformedStamp;
    /**
     * This node's changes that the file does not hold yet, because it could not be read or written: each key with its
     * block, or empty when it was lifted. Applied over whatever the file holds each time it is read, and written as
     * soon as that works. Guarded by {@link #manualLock}.
     */
    private final Map<String, Optional<Entry>> pending = new LinkedHashMap<>();
    /** Set while the file cannot be read or written, so the log says so once. */
    private boolean unreadable;
    private boolean unwritable;

    /** The automatic blocks in force, by client key. Lock-free on the read hot path. */
    private final ConcurrentHashMap<String, Entry> automatic = new ConcurrentHashMap<>();
    /** The same entries, the soonest to end first. Guarded by itself, as is every change of {@link #automatic}. */
    private final TreeSet<Entry> automaticByEnd =
            new TreeSet<>(Comparator.comparingLong(IpBlocklist::end).thenComparing(Entry::ip));

    /**
     * @param layout    the kernel storage layout (yields {@code external/blocklist.yml})
     * @param yaml      the shared YAML store (atomic, per-file-serialized writes)
     * @param allowlist the configured trusted CIDRs — never blockable (loopback is always added on top)
     */
    public IpBlocklist(StorageLayout layout, YamlStore yaml, CidrSet allowlist) {
        this(layout.blocklistFile(), yaml, allowlist, () -> System.currentTimeMillis() / 1000L);
    }

    /** Full constructor with an injectable clock, for tests. */
    IpBlocklist(Path file, YamlStore yaml, CidrSet allowlist, LongSupplier nowSeconds) {
        this(file, yaml, allowlist, nowSeconds, System::nanoTime);
    }

    /** As above, with the monotonic clock of the look at the file too. */
    IpBlocklist(Path file, YamlStore yaml, CidrSet allowlist, LongSupplier nowSeconds, LongSupplier nanoTime) {
        this.file = file;
        this.yaml = yaml;
        this.allowlist = allowlist != null ? allowlist : CidrSet.of(List.of());
        this.nowSeconds = nowSeconds;
        this.watch = new FileWatch(nanoTime);
        manualLock.lock();
        try {
            readBack(true);
        } finally {
            manualLock.unlock();
        }
    }

    /**
     * Whether {@code ip} is on the never-block allowlist: a loopback address ({@code 127.0.0.0/8} / {@code ::1})
     * or a member of the configured allowlist CIDRs. Fail-safe — a malformed literal is simply not allowlisted.
     */
    public boolean isAllowlisted(String ip) {
        if (ip == null || ip.isBlank()) {
            return false;
        }
        return allowlisted(IpAddresses.key(ip));
    }

    private boolean allowlisted(String address) {
        return IpAddresses.isLoopback(address) || allowlist.contains(address);
    }

    /**
     * Whether {@code ip}, an address in any form, is currently blocked; a range (a rate-limit offender's
     * {@code /64}) is when it is blocked as a whole. An allowlisted IP is <b>never</b> blocked. Fail-<b>open</b>: any
     * fault returns {@code false} (the rate-limit floor still applies).
     */
    public boolean isBlocked(String ip) {
        String key = ip == null ? "" : IpAddresses.key(ip);
        if (!IpAddresses.isRange(key)) {
            return blockKind(ip) != null;
        }
        long now = nowSeconds.getAsLong();
        Manual blocks = manual;
        if (inForce(automatic.get(key), now) || inForce(blocks.byKey().get(key), now)) {
            return true;
        }
        String[] ends = IpAddresses.canonical(key) == null ? new String[0] : IpAddresses.ends(key);
        return ends.length == 2 && blocks.ranges().contains(ends[0]) && blocks.ranges().contains(ends[1]);
    }

    /**
     * The same decision as {@link #isBlocked}, but reporting <b>which kind</b> of block matched — or
     * {@code null} when the address is not blocked.
     *
     * <p>Exists because a bare {@code 403} is not diagnosable. An operator seeing a rejection needs to know
     * whether <i>they</i> banned the address or whether the system escalated it after repeated throttling:
     * those look identical on the wire and call for opposite responses. The returned token is short and closed
     * ({@code blocklist-manual}, {@code blocklist-auto}, {@code blocklist-cidr}) because it becomes both a log
     * field and a metric tag. {@code blocklist-cidr} is a manually blocked range; an automatic block of an IPv6
     * {@code /64} is {@code blocklist-auto}.
     *
     * <p>{@link #isBlocked} delegates to this so the two can never disagree — the fail-open contract, the
     * allowlist precedence and the lazy prune all live in one place.
     */
    public String blockKind(String ip) {
        Match match = match(ip);
        return match == null ? null : match.kind();
    }

    /**
     * A matched block: which kind it is, and how long it still has to run.
     *
     * @param kind             {@code blocklist-manual}, {@code blocklist-auto} or {@code blocklist-cidr}
     * @param remainingSeconds seconds until the block lifts, or {@code 0} when it is indefinite
     */
    public record Match(String kind, long remainingSeconds) {

        /** Whether this block was escalated by the rate limiter rather than decided by an operator. */
        public boolean autoEscalated() {
            return "blocklist-auto".equals(kind);
        }
    }

    /**
     * {@link #blockKind} plus the block's <b>remaining duration</b> — everything the edge needs to answer.
     *
     * <p>The duration is what turns a rejection into a usable signal. An auto-block is the rate limiter
     * escalating, so it can honestly say "come back in N seconds"; an operator ban cannot, and should not
     * pretend to. Reading the remaining time here rather than at the call site keeps it consistent with the
     * expiry decision made three lines above it — computing it separately would let the two disagree at a
     * block's final second, which is precisely when it matters.
     */
    public Match match(String ip) {
        if (ip == null || ip.isBlank()) {
            return null;
        }
        return match(IpAddresses.client(ip));
    }

    /** {@link #match(String)} for a client already brought to its canonical form. */
    Match match(IpAddresses.Client client) {
        try {
            if (allowlisted(client.address())) {
                return null;
            }
            if (watch.due() && manualLock.tryLock()) {
                try {
                    look();
                } finally {
                    manualLock.unlock();
                }
            }
            long now = nowSeconds.getAsLong();
            if (manual.firstEnd() <= now && manualLock.tryLock()) {
                try {
                    pruneManual(now); // only when a timed block has just run out, and in memory only
                } finally {
                    manualLock.unlock();
                }
            }
            Manual blocks = manual;
            Entry exact = blocks.byKey().get(client.address());
            if (inForce(exact, now)) {
                return new Match("blocklist-manual", remaining(exact, now));
            }
            Entry auto = automatic.get(client.key());
            if (auto != null) {
                if (inForce(auto, now)) {
                    return new Match("blocklist-auto", remaining(auto, now));
                }
                removeAutomatic(auto);
            }
            return blocks.ranges().contains(client.address()) ? new Match("blocklist-cidr", 0) : null;
        } catch (RuntimeException failOpen) {
            log.warn("blocklist check failed for {} — failing open (rate-limit floor still applies): {}",
                    client.address(), failOpen.toString());
            return null;
        }
    }

    private static boolean inForce(Entry entry, long now) {
        return entry != null && !entry.isExpired(now);
    }

    private static long remaining(Entry entry, long now) {
        return entry.indefinite() ? 0 : Math.max(1, entry.untilEpochSeconds() - now);
    }

    /** When a block ends, for comparing: an indefinite one after every other. */
    private static long end(Entry entry) {
        return entry.indefinite() ? Long.MAX_VALUE : entry.untilEpochSeconds();
    }

    /**
     * Blocks {@code ipOrCidr} for {@code seconds} (a value {@code <= 0} means an indefinite block). An
     * <b>allowlisted</b> target is refused (returns {@code false}) — loopback and trusted CIDRs are unblockable.
     * A <b>manual</b> block is persisted to {@code blocklist.yml} ({@link #isUnsaved} says when it could not be); an <b>auto</b> block stays in memory only, and
     * blocks the whole client an address belongs to. An auto block never replaces a manual one.
     *
     * @param ipOrCidr the IP or CIDR to ban, in any form
     * @param seconds  the ban duration in seconds ({@code <= 0} ⇒ indefinite)
     * @param reason   a short human-readable reason (shown on the DoS screen)
     * @param manual   {@code true} for an operator block (persisted), {@code false} for an auto-escalated one
     * @return {@code true} if the block was applied, {@code false} if the target was refused (allowlisted/blank)
     */
    public boolean block(String ipOrCidr, long seconds, String reason, boolean manual) {
        if (ipOrCidr == null || ipOrCidr.isBlank()) {
            return false;
        }
        String key = IpAddresses.key(ipOrCidr);
        if (allowlisted(key)) {
            return false; // never block loopback or an allowlisted CIDR (safety rail)
        }
        String client = IpAddresses.isRange(key) ? key : IpAddresses.client(key).key();
        if (!manual && IpAddresses.isRange(client) && !(client.indexOf(':') >= 0 && client.endsWith("/64"))) {
            return false; // an automatic block names one client, never a wider range
        }
        long until = seconds <= 0 ? 0L : nowSeconds.getAsLong() + seconds;
        String why = reason == null ? "" : reason;
        if (manual) {
            changeManual(key, new Entry(key, why, until, true));
            removeAutomaticQuietly(key); // the operator's block takes its place
        } else {
            addAutomatic(new Entry(client, why, until, false));
        }
        return true;
    }

    /** Removes the block {@link #named(String)} finds for {@code ipOrCidr} (rewriting the file for a manual one). */
    public void unblock(String ipOrCidr) {
        Entry block = named(ipOrCidr);
        if (block == null) {
            return;
        }
        if (block.manual()) {
            changeManual(block.ip(), null);
        } else {
            removeAutomatic(block);
        }
    }

    /**
     * The block in force that {@code ipOrCidr} names: the one for exactly that address or range, written in any
     * form; or, for a single IPv6 address without one, the automatic block of its {@code /64}. {@code null} when
     * there is none.
     */
    public Entry named(String ipOrCidr) {
        if (ipOrCidr == null || ipOrCidr.isBlank()) {
            return null;
        }
        refresh();
        long now = nowSeconds.getAsLong();
        String key = IpAddresses.key(ipOrCidr);
        Entry exact = manual.byKey().get(key);
        if (inForce(exact, now)) {
            return exact;
        }
        Entry auto = automatic.get(IpAddresses.isRange(key) ? key : IpAddresses.client(key).key());
        return inForce(auto, now) ? auto : null;
    }

    /**
     * The active blocks, expired entries pruned, ordered by expiry (indefinite first, then latest expiry). A
     * snapshot copy — safe to render without holding any lock.
     */
    public List<Entry> list() {
        List<Entry> active = manualBlocks();
        Map<String, Entry> byKey = manual.byKey();
        pruneAutomatic(nowSeconds.getAsLong());
        for (Entry auto : automatic.values()) {
            if (!byKey.containsKey(auto.ip())) {
                active.add(auto);
            }
        }
        active.sort(LISTED);
        return active;
    }

    /**
     * Whether this node's last manual block or unblock of the canonical {@code key} is not in the file yet: other
     * nodes do not know it, and a restart would undo it.
     */
    public boolean isUnsaved(String key) {
        return manual.unsaved().contains(key);
    }

    /** The manual blocks in force, as the stored file has them now. A copy, in no particular order. */
    public List<Entry> manualBlocks() {
        refresh();
        return new ArrayList<>(manual.byKey().values());
    }

    /**
     * One page of the blocks in force, in the order of {@link #list()}.
     *
     * @param kind   {@code true} for the manual blocks only, {@code false} for the automatic ones, {@code null} for
     *               both
     * @param limit  the most entries on the page
     * @param cursor the {@link Page#next()} of the page before, or {@code null} for the first
     * @throws IllegalArgumentException for a cursor no page gave
     */
    public Page page(Boolean kind, int limit, String cursor) {
        Entry after = cursor == null || cursor.isBlank() ? null : position(cursor);
        List<Entry> all = list();
        int manualTotal = (int) all.stream().filter(Entry::manual).count();
        List<Entry> rest = all.stream().filter(e -> kind == null || e.manual() == kind)
                .filter(e -> after == null || LISTED.compare(e, after) > 0).toList();
        List<Entry> entries = rest.subList(0, Math.min(limit, rest.size()));
        String next = rest.size() > entries.size() ? entries.getLast().untilEpochSeconds() + "."
                + entries.getLast().ip() : null;
        return new Page(List.copyOf(entries), next, manualTotal, all.size() - manualTotal);
    }

    /** A cursor is a place in the order, not an entry, so it stays good when the block it came from ends. */
    private static Entry position(String cursor) {
        int dot = cursor.indexOf('.');
        if (dot < 1) {
            throw new IllegalArgumentException("not a cursor");
        }
        return new Entry(cursor.substring(dot + 1), "", Long.parseLong(cursor.substring(0, dot)), true);
    }

    /**
     * One page of the blocks in force.
     *
     * @param entries        the page's blocks
     * @param next           the cursor of the next page, {@code null} on the last
     * @param manualTotal    how many manual blocks are in force, on every page together
     * @param automaticTotal how many automatic ones
     */
    public record Page(List<Entry> entries, String next, int manualTotal, int automaticTotal) {
    }

    // ---------- automatic blocks (in memory only) ---------------------------------------------------------

    private void addAutomatic(Entry entry) {
        synchronized (automaticByEnd) {
            pruneAutomatic(nowSeconds.getAsLong());
            if (manual.byKey().containsKey(entry.ip())) {
                return;
            }
            Entry previous = automatic.put(entry.ip(), entry);
            if (previous != null) {
                automaticByEnd.remove(previous);
            }
            automaticByEnd.add(entry);
            while (automaticByEnd.size() > MAX_AUTOMATIC) {
                removeAutomatic(automaticByEnd.getFirst());
            }
        }
    }

    private void pruneAutomatic(long now) {
        synchronized (automaticByEnd) {
            while (!automaticByEnd.isEmpty() && automaticByEnd.getFirst().isExpired(now)) {
                removeAutomatic(automaticByEnd.getFirst());
            }
        }
    }

    private void removeAutomatic(Entry entry) {
        synchronized (automaticByEnd) {
            if (automatic.remove(entry.ip(), entry)) {
                automaticByEnd.remove(entry);
                recordLapsed(entry);
            }
        }
    }

    /** Removes the automatic block of {@code key} without recording an ending: the client stays blocked. */
    private void removeAutomaticQuietly(String key) {
        synchronized (automaticByEnd) {
            Entry entry = automatic.remove(key);
            if (entry != null) {
                automaticByEnd.remove(entry);
            }
        }
    }

    // ---------- manual blocks and their file --------------------------------------------------------------

    /**
     * The manual blocks at one moment.
     *
     * @param byKey    each block under its canonical address or range
     * @param ranges   the ranges among them
     * @param firstEnd when the first timed one ends, {@link Long#MAX_VALUE} without one
     * @param unsaved  the keys whose last change is not in the file yet
     */
    private record Manual(Map<String, Entry> byKey, CidrSet ranges, long firstEnd, Set<String> unsaved) {

        static Manual of(Map<String, Entry> blocks, Set<String> unsaved) {
            return new Manual(Map.copyOf(blocks),
                    CidrSet.of(blocks.keySet().stream().filter(IpAddresses::isRange).toList()),
                    blocks.values().stream().mapToLong(IpBlocklist::end).min().orElse(Long.MAX_VALUE),
                    Set.copyOf(unsaved));
        }
    }

    /** What reading the file came to. */
    private enum Read {
        /** Its blocks are in force (also when it had not changed since the last read). */
        DONE,
        /** There is no file. */
        ABSENT,
        /** It holds no list of blocks, so it may be replaced once a copy is kept. */
        MALFORMED,
        /** Nobody knows what it holds, so it must not be written over. */
        FAILED
    }

    /** Puts one change in force, a block or (with {@code null}) its removal, and saves it if that is possible now. */
    private void changeManual(String key, Entry block) {
        manualLock.lock();
        try {
            pending.put(key, Optional.ofNullable(block));
            save();
        } finally {
            manualLock.unlock();
        }
    }

    /** Takes over a change of the file made by another node, and tries again to save what could not be saved. */
    private void look() {
        if (pending.isEmpty()) {
            readBack(false);
        } else {
            save();
        }
    }

    /** {@link #look}, and drops the manual blocks that have ended. */
    private void refresh() {
        manualLock.lock();
        try {
            look();
            pruneManual(nowSeconds.getAsLong());
        } finally {
            manualLock.unlock();
        }
    }

    private void pruneManual(long now) {
        if (manual.firstEnd() <= now) {
            putInForce(manual.byKey());
        }
    }

    /** Applies the pending changes over the file as it is now, puts the result in force and writes it. */
    private void save() {
        Read read = readBack(true);
        if (read != Read.DONE) {
            putInForce(withPending(manual.byKey())); // without a file to start from, from what is in force
        }
        if (read == Read.FAILED) {
            return; // never over content nobody saw: the changes stay pending
        }
        List<StoredBlocklist.StoredEntry> stored = new ArrayList<>();
        for (Entry e : manual.byKey().values()) {
            stored.add(new StoredBlocklist.StoredEntry(e.ip(), e.reason(), e.untilEpochSeconds()));
        }
        try {
            if (read == Read.MALFORMED) {
                log.warn("{} is malformed and is replaced; what it held is kept in {}", file,
                        yaml.setAside(file).getFileName());
            }
            yaml.write(file, new StoredBlocklist(stored));
        } catch (IOException | RuntimeException e) {
            // A persistence failure must not break the live in-memory block; log and carry on.
            if (!unwritable) {
                log.warn("could not save manual blocks to {}; they apply on this node and are tried again every few "
                        + "seconds: {}", file, e.toString());
            }
            unwritable = true;
            return;
        }
        unwritable = false;
        pending.clear();
        // Read back at the next look, so a write by another node right after this one is not missed.
        readStamp = null;
        putInForce(manual.byKey());
    }

    private Map<String, Entry> withPending(Map<String, Entry> blocks) {
        Map<String, Entry> out = new LinkedHashMap<>(blocks);
        pending.forEach((key, block) -> block.ifPresentOrElse(entry -> out.put(key, entry), () -> out.remove(key)));
        return out;
    }

    /** Swaps the snapshot, without the blocks that have ended, and records every block that is no longer in force. */
    private void putInForce(Map<String, Entry> blocks) {
        long now = nowSeconds.getAsLong();
        Map<String, Entry> active = new LinkedHashMap<>();
        blocks.forEach((key, entry) -> {
            if (!entry.isExpired(now)) {
                active.put(key, entry);
            }
        });
        Map<String, Entry> before = manual.byKey();
        manual = Manual.of(active, pending.keySet());
        before.forEach((key, entry) -> {
            if (!active.containsKey(key)) {
                recordLapsed(entry);
            }
        });
    }

    /**
     * Reads the file, and this node's pending changes over it, into the snapshot when it changed since the last read,
     * or whenever {@code always}. A file that is absent, malformed or cannot be read changes nothing: blocks in force
     * are never dropped for it, and at startup it means no blocks (a corrupt blocklist must never stop the boot).
     */
    private Read readBack(boolean always) {
        FileWatch.Stamp current = FileWatch.Stamp.of(file);
        if (current == null) {
            return Read.ABSENT;
        }
        if (!always && current.equals(readStamp)) {
            return Read.DONE;
        }
        StoredBlocklist stored;
        try {
            stored = yaml.read(file, StoredBlocklist.class).orElse(null);
        } catch (MalformedYamlException e) {
            readStamp = current;
            if (!current.equals(malformedStamp)) { // once per version of the file: it is read again at every look
                malformedStamp = current;
                log.warn("{} — keeping the {} manual blocks in force", e.getMessage(), manual.byKey().size());
            }
            return Read.MALFORMED;
        } catch (IOException | RuntimeException e) {
            readStamp = null; // it may become readable without changing: try again at the next look
            if (!unreadable) {
                log.warn("could not read {} — keeping the {} manual blocks in force, and not writing to it until it "
                        + "can be read: {}", file, manual.byKey().size(), e.toString());
            }
            unreadable = true;
            return Read.FAILED;
        }
        readStamp = current;
        unreadable = false;
        if (stored == null || stored.getEntries() == null) {
            // Emptied on purpose it says "entries: []"; without a list it is a file someone is still writing.
            if (!current.equals(malformedStamp)) {
                malformedStamp = current;
                log.warn("{} holds no list of entries — keeping the {} manual blocks in force", file,
                        manual.byKey().size());
            }
            return Read.MALFORMED;
        }
        Map<String, Entry> blocks = new LinkedHashMap<>();
        for (StoredBlocklist.StoredEntry s : stored.getEntries()) {
            if (s == null || s.getIp() == null || s.getIp().isBlank()) {
                continue;
            }
            String key = IpAddresses.canonical(s.getIp());
            if (key == null) {
                key = s.getIp().trim(); // listed, so the operator sees it and can remove it
                log.warn("{}: '{}' is not an IP address or range, so it blocks nothing", file.getFileName(), key);
            }
            Entry entry = new Entry(key, s.getReason() == null ? "" : s.getReason(), s.getUntilEpochSeconds(),
                    true); // everything on disk is manual by construction
            // One address written two ways is one block: the one that lasts longest.
            blocks.merge(key, entry, (one, other) -> end(other) > end(one) ? other : one);
        }
        putInForce(withPending(blocks));
        return Read.DONE;
    }

    /**
     * One active block. {@code untilEpochSeconds == 0} is an indefinite block; {@code manual} distinguishes a
     * persisted operator ban from an ephemeral auto-escalated one.
     *
     * @param ip                the blocked IP or CIDR
     * @param reason            a short human-readable reason
     * @param untilEpochSeconds the epoch-second the block lapses ({@code 0} ⇒ indefinite)
     * @param manual            {@code true} for a persisted operator block, {@code false} for an auto block
     */
    public record Entry(String ip, String reason, long untilEpochSeconds, boolean manual) {

        /** Whether this block has lapsed at {@code nowEpochSeconds} (an indefinite block never expires). */
        public boolean isExpired(long nowEpochSeconds) {
            return untilEpochSeconds != 0 && untilEpochSeconds <= nowEpochSeconds;
        }

        /** Whether this is an indefinite block (no expiry). */
        public boolean indefinite() {
            return untilEpochSeconds == 0;
        }
    }

    // --- history of blocks that have ended ------------------------------------------------------------

    /** How many ended blocks are kept for the operator screen. Bounded: this is a diagnostic, not an audit log. */
    private static final int HISTORY_LIMIT = 100;

    /** Newest-first ring of blocks that have ended. Guarded by itself; only ever touched off the hot path. */
    private final java.util.Deque<Lapsed> history = new java.util.ArrayDeque<>();

    /**
     * A block that is no longer in force — expired on its own, or lifted by an operator.
     *
     * @param ip       the address or CIDR that was blocked
     * @param reason   the reason recorded when it was applied
     * @param manual   whether an operator applied it (as opposed to the limiter escalating)
     * @param endedAt  epoch seconds when it stopped being enforced
     */
    public record Lapsed(String ip, String reason, boolean manual, long endedAt) {
    }

    /**
     * Remembers a block that has just ended, so it leaves a trace on the operator screen.
     *
     * <h2>Why this exists</h2>
     * An auto-block lasts fifteen minutes by default. An operator investigating "the site was slow around
     * three o'clock" arrives long after, sees an empty blocklist, and has no way to tell whether the guard
     * acted at all — the evidence deleted itself at the exact rate that makes it hardest to catch. The
     * rejection counter says a rejection happened; only this says <b>who</b> and <b>why</b>.
     *
     * <p><b>In memory, bounded, per node, and lost on restart</b> — deliberately. Persisting it would turn a
     * flood into unbounded disk writes at precisely the moment the guard is trying to be cheap, and would
     * store attacker-supplied addresses indefinitely. This is a diagnostic that answers "what happened
     * recently", not an audit trail; the {@code runway.protect} log is where a durable record lives.
     */
    private void recordLapsed(Entry ended) {
        synchronized (history) {
            history.addFirst(new Lapsed(ended.ip(), ended.reason(), ended.manual(), nowSeconds.getAsLong()));
            while (history.size() > HISTORY_LIMIT) {
                history.removeLast();
            }
        }
    }

    /**
     * Blocks that have ended since this node started, newest first (at most {@value #HISTORY_LIMIT}).
     *
     * <p>Call {@link #list()} first if you want the history current: expiry is lazy, so a block that has run
     * out is recorded as ended at the moment something looks, not at the moment its timer ran down.
     */
    public List<Lapsed> recentlyEnded() {
        synchronized (history) {
            return List.copyOf(history);
        }
    }
}
