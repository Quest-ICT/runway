package mx.quest.protection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.CidrSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The mutable blocklist's contract: manual blocks persist and round-trip across a fresh instance over the same
 * file; auto blocks are in-memory only (never written); loopback and the configured allowlist are unblockable;
 * expired entries prune lazily. All with an injectable clock so expiry is deterministic.
 */
class IpBlocklistTest {

    @TempDir
    Path dir;

    private final AtomicLong clock = new AtomicLong(1_000L); // epoch seconds

    private IpBlocklist blocklist(CidrSet allowlist) {
        return new IpBlocklist(dir.resolve("blocklist.yml"), new YamlStore(), allowlist, clock::get);
    }

    private IpBlocklist blocklist() {
        return blocklist(CidrSet.of(List.of()));
    }

    @Test
    void aManualBlockIsReportedBlockedAndUnblockRemovesIt() {
        IpBlocklist b = blocklist();
        assertTrue(b.block("203.0.113.7", 900, "abuse", true));
        assertTrue(b.isBlocked("203.0.113.7"));
        assertEquals(1, b.list().size());

        b.unblock("203.0.113.7");
        assertFalse(b.isBlocked("203.0.113.7"));
        assertTrue(b.list().isEmpty());
    }

    @Test
    void aManualBlockPersistsAndSurvivesAFreshInstanceOverTheSameFile() {
        IpBlocklist first = blocklist();
        first.block("198.51.100.4", 3_600, "manual ban", true);
        assertTrue(Files.isRegularFile(dir.resolve("blocklist.yml")), "manual block wrote the file");

        // A fresh instance over the same file (same not-yet-advanced clock) re-reads the persisted manual block.
        IpBlocklist reloaded = blocklist();
        assertTrue(reloaded.isBlocked("198.51.100.4"), "the persisted manual block survived a restart");
        assertEquals("manual ban", reloaded.list().get(0).reason());
        assertTrue(reloaded.list().get(0).manual());
    }

    @Test
    void unblockingAManualEntryRewritesTheFileSoItDoesNotComeBack() {
        IpBlocklist first = blocklist();
        first.block("198.51.100.4", 3_600, "x", true);
        first.unblock("198.51.100.4");

        IpBlocklist reloaded = blocklist();
        assertFalse(reloaded.isBlocked("198.51.100.4"), "unblock rewrote the file — the entry does not resurrect");
    }

    @Test
    void anAutoBlockIsInMemoryOnlyAndIsNeverWrittenToTheFile() throws IOException {
        IpBlocklist b = blocklist();
        assertTrue(b.block("192.0.2.9", 900, "auto: rate-limit", false));
        assertTrue(b.isBlocked("192.0.2.9"), "the auto block is live in memory");

        Path file = dir.resolve("blocklist.yml");
        if (Files.isRegularFile(file)) {
            String yaml = Files.readString(file);
            assertFalse(yaml.contains("192.0.2.9"), "an auto block must NEVER be persisted");
        }
        // And a fresh instance does not see it (it was never on disk).
        assertFalse(blocklist().isBlocked("192.0.2.9"), "an auto block does not survive a restart");
    }

    @Test
    void loopbackIsAlwaysAllowlistedAndNeverBlockable() {
        IpBlocklist b = blocklist();
        assertTrue(b.isAllowlisted("127.0.0.1"));
        assertTrue(b.isAllowlisted("::1"));
        assertFalse(b.block("127.0.0.1", 900, "nope", true), "loopback is refused (unblockable)");
        assertFalse(b.isBlocked("127.0.0.1"));
    }

    @Test
    void aConfiguredAllowlistedIpIsNeverBlockable() {
        IpBlocklist b = blocklist(CidrSet.of(List.of("10.0.0.0/8")));
        assertTrue(b.isAllowlisted("10.1.2.3"));
        assertFalse(b.block("10.1.2.3", 900, "nope", true), "an allowlisted IP is refused (manual)");
        assertFalse(b.block("10.1.2.3", 900, "auto", false), "an allowlisted IP is refused (auto too)");
        assertFalse(b.isBlocked("10.1.2.3"));
    }

    @Test
    void anExpiredEntryPrunesLazilyOnTheNextCheck() {
        IpBlocklist b = blocklist();
        b.block("203.0.113.50", 60, "temp", true); // until = 1000 + 60 = 1060
        assertTrue(b.isBlocked("203.0.113.50"));

        clock.set(1_100L); // past the expiry
        assertFalse(b.isBlocked("203.0.113.50"), "an expired block is pruned on the next check");
        assertTrue(b.list().isEmpty());
    }

    @Test
    void anIndefiniteBlockNeverExpires() {
        IpBlocklist b = blocklist();
        b.block("203.0.113.99", 0, "forever", true); // 0 seconds = indefinite
        clock.set(Long.MAX_VALUE / 2);
        assertTrue(b.isBlocked("203.0.113.99"), "an indefinite block never lapses");
        assertTrue(b.list().get(0).indefinite());
    }

    @Test
    void aCidrBlockMatchesEveryAddressInTheRange() {
        IpBlocklist b = blocklist();
        b.block("203.0.113.0/24", 900, "range ban", true);
        assertTrue(b.isBlocked("203.0.113.1"));
        assertTrue(b.isBlocked("203.0.113.254"));
        assertFalse(b.isBlocked("203.0.114.1"), "an address outside the range is not blocked");
    }

    @Test
    void aMalformedFileFailsSoftToAnEmptyBlocklist() throws IOException {
        Files.writeString(dir.resolve("blocklist.yml"), "this: is: not: a: valid: blocklist: [[[");
        IpBlocklist b = blocklist(); // must not throw at construction
        assertTrue(b.list().isEmpty(), "a corrupt file degrades to an empty blocklist (fail-soft)");
        // And it still works after the bad load.
        assertTrue(b.block("192.0.2.1", 900, "ok", true));
        assertTrue(b.isBlocked("192.0.2.1"));
    }

    @Test
    void anAlreadyExpiredPersistedEntryIsDroppedOnLoad() {
        IpBlocklist first = blocklist();
        first.block("192.0.2.7", 60, "temp", true); // until 1060
        clock.set(2_000L); // both instances now see it as expired
        IpBlocklist reloaded = blocklist();
        assertFalse(reloaded.isBlocked("192.0.2.7"), "an expired persisted entry is dropped on load");
    }

    /**
     * A bare {@code 403} is not diagnosable: an operator ban and a system auto-escalation look identical on the
     * wire but call for opposite responses — investigate the client, versus check whether your own thresholds
     * are too tight. {@code blockKind} is what lets the rejection log and the metric tell them apart.
     */
    @Test
    void blockKindDistinguishesManualFromAutoFromCidr() {
        IpBlocklist blocklist = blocklist();
        blocklist.block("203.0.113.10", 60, "operator ban", true);
        blocklist.block("203.0.113.11", 60, "escalated", false);
        blocklist.block("198.51.100.0/24", 60, "range", true);

        assertEquals("blocklist-manual", blocklist.blockKind("203.0.113.10"));
        assertEquals("blocklist-auto", blocklist.blockKind("203.0.113.11"));
        assertEquals("blocklist-cidr", blocklist.blockKind("198.51.100.7"));
        assertNull(blocklist.blockKind("203.0.113.99"), "an unblocked address has no kind");
    }

    /**
     * {@code isBlocked} delegates to {@code blockKind}, so the two can never drift — the fail-open contract, the
     * allowlist precedence and the lazy prune all live in one implementation. Asserted across every shape,
     * because a second copy of this logic is exactly how a security check and its diagnostic disagree.
     */
    @Test
    void isBlockedAndBlockKindAlwaysAgree() {
        IpBlocklist blocklist = blocklist();
        blocklist.block("203.0.113.20", 60, "manual", true);
        blocklist.block("203.0.113.21", 60, "auto", false);
        blocklist.block("198.51.100.0/24", 60, "range", true);

        for (String ip : new String[] {"203.0.113.20", "203.0.113.21", "198.51.100.5", "203.0.113.99",
                "127.0.0.1", "", "  "}) {
            assertEquals(blocklist.isBlocked(ip), blocklist.blockKind(ip) != null,
                    "isBlocked and blockKind disagree for: " + ip);
        }
        assertNull(blocklist.blockKind(null));
    }

    /** An allowlisted address is never blocked, so it must report no kind either — not "blocked but allowed". */
    @Test
    void anAllowlistedAddressReportsNoBlockKind() {
        IpBlocklist blocklist = blocklist();
        blocklist.block("127.0.0.1", 60, "attempt", true);

        assertNull(blocklist.blockKind("127.0.0.1"));
        assertEquals(false, blocklist.isBlocked("127.0.0.1"));
    }

    // ---- a block that ends must leave a trace ---------------------------------------------------

    /**
     * An expired block appears in the history.
     *
     * <p>The default auto-block lasts fifteen minutes, so an operator asking "was the guard doing anything
     * when the site was slow at three?" arrives to an empty blocklist and cannot tell whether it acted at all
     * — the evidence deleted itself at exactly the rate that makes it hardest to catch.
     *
     * <p>Expiry is lazy, so the trace is written when something looks; {@code list()} is what looks.
     */
    @Test
    void anExpiredBlockIsRememberedWithItsReason(@TempDir Path dir) {
        long[] now = {1_000L};
        IpBlocklist blocklist = new IpBlocklist(dir.resolve("b.yml"), new YamlStore(), CidrSet.of(List.of()),
                () -> now[0]);
        blocklist.block("198.51.100.4", 900, "auto: 60 breaches in 60s", false);

        now[0] = 2_000L;
        blocklist.list();                                   // the lazy prune

        List<IpBlocklist.Lapsed> ended = blocklist.recentlyEnded();
        assertEquals(1, ended.size());
        assertEquals("198.51.100.4", ended.get(0).ip());
        assertEquals("auto: 60 breaches in 60s", ended.get(0).reason(),
                "the reason is the whole point — the rejection counter already says a rejection happened");
        assertFalse(ended.get(0).manual());
        assertEquals(2_000L, ended.get(0).endedAt());
    }

    /** An operator lifting a block is also an ending, and it is worth showing who did what. */
    @Test
    void anOperatorUnblockIsRecordedAsManual(@TempDir Path dir) {
        IpBlocklist blocklist = new IpBlocklist(dir.resolve("b.yml"), new YamlStore(), CidrSet.of(List.of()),
                () -> 1_000L);
        blocklist.block("203.0.113.7", 900, "banned by hand", true);

        blocklist.unblock("203.0.113.7");

        assertEquals(1, blocklist.recentlyEnded().size());
        assertTrue(blocklist.recentlyEnded().get(0).manual());
    }

    /** A live block is not in the history — the two lists must never show the same address at once. */
    @Test
    void aBlockStillInForceIsNotInTheHistory(@TempDir Path dir) {
        IpBlocklist blocklist = new IpBlocklist(dir.resolve("b.yml"), new YamlStore(), CidrSet.of(List.of()),
                () -> 1_000L);
        blocklist.block("198.51.100.5", 900, "auto", false);

        blocklist.list();

        assertTrue(blocklist.recentlyEnded().isEmpty());
    }

    /**
     * The history is bounded, newest first.
     *
     * <p>It runs during a flood, which is when an unbounded structure is most dangerous — and the addresses
     * in it are attacker-supplied. A diagnostic that answers "what happened recently" does not need, and must
     * not have, unbounded memory.
     */
    @Test
    void theHistoryIsBoundedAndNewestFirst(@TempDir Path dir) {
        long[] now = {1_000L};
        IpBlocklist blocklist = new IpBlocklist(dir.resolve("b.yml"), new YamlStore(), CidrSet.of(List.of()),
                () -> now[0]);
        for (int i = 0; i < 150; i++) {
            blocklist.block("198.51.100." + (i % 250), 10, "auto " + i, false);
            now[0] += 20;
            blocklist.list();                               // each one lapses before the next is applied
        }

        List<IpBlocklist.Lapsed> ended = blocklist.recentlyEnded();
        assertEquals(100, ended.size(), "bounded");
        assertTrue(ended.get(0).endedAt() > ended.get(ended.size() - 1).endedAt(), "newest first");
    }

    // ---- one address, however it is written ------------------------------------------------------

    /** Jetty reports an IPv6 peer in brackets and uncompressed; nobody types it so, and no entry names it so. */
    private static final String AS_JETTY_WRITES_IT = "[2001:db8:42:0:0:0:0:7]";

    @Test
    void aBlockMatchesHoweverTheAddressIsWritten() {
        for (String typed : List.of("2001:db8:42::7", "2001:DB8:42::7", "2001:db8:42:0:0:0:0:7", "[2001:db8:42::7]")) {
            IpBlocklist b = blocklist();
            assertTrue(b.block(typed, 0, "abuse", true));
            assertEquals("blocklist-manual", b.blockKind(AS_JETTY_WRITES_IT), typed);
            assertEquals("blocklist-manual", b.blockKind("2001:db8:42::7"), typed);
            assertNull(b.blockKind("[2001:db8:42:0:0:0:0:8]"), "one address, not its neighbours");
            assertEquals("2001:db8:42::7", b.list().get(0).ip());
            b.unblock("2001:db8:0042::0007");
            assertFalse(b.isBlocked(AS_JETTY_WRITES_IT), "unblocked by yet another form");
        }
        IpBlocklist b = blocklist();
        b.block("::ffff:203.0.113.7", 0, "x", true);
        assertTrue(b.isBlocked("203.0.113.7"), "an IPv4-mapped address is the IPv4 one");
        b.block("2001:db8:43::1/48", 0, "x", true);
        assertEquals("blocklist-cidr", b.blockKind("[2001:db8:43:9:0:0:0:1]"));
        assertNotNull(b.named("2001:DB8:43::/48"));
    }

    @Test
    void theAllowlistRecognizesEveryFormToo() {
        IpBlocklist b = blocklist(CidrSet.of(List.of("fe80::/10", "2001:db8:42::/48")));
        assertTrue(b.isAllowlisted(AS_JETTY_WRITES_IT));
        assertTrue(b.isAllowlisted("[fe80::1%eth0]"));
        assertTrue(b.isAllowlisted("[0:0:0:0:0:0:0:1]"));
        assertTrue(b.isAllowlisted("::ffff:127.0.0.1"));
        assertFalse(b.block(AS_JETTY_WRITES_IT, 0, "x", true));
    }

    @Test
    void theFileMayWriteAnAddressInAnyForm() throws IOException {
        Files.writeString(dir.resolve("blocklist.yml"), """
                entries:
                  - { ip: "2001:DB8:42:0::7", reason: "short", untilEpochSeconds: 5000 }
                  - { ip: "[2001:db8:42::7]", reason: "for good", untilEpochSeconds: 0 }
                  - { ip: "2001:db8:42:0:0:0:0:7", reason: "longer", untilEpochSeconds: 6000 }
                  - { ip: "203.0.113.9/24", reason: "range", untilEpochSeconds: 0 }
                  - { ip: "somewhere", reason: "typo", untilEpochSeconds: 0 }
                """);
        IpBlocklist b = blocklist();
        assertTrue(b.isBlocked(AS_JETTY_WRITES_IT));
        assertTrue(b.isBlocked("203.0.113.200"));
        assertEquals(List.of("2001:db8:42::7", "203.0.113.0/24", "somewhere"),
                b.list().stream().map(IpBlocklist.Entry::ip).toList());
        assertEquals("for good", b.list().get(0).reason(), "of three entries for one address, the longest");
        b.unblock("somewhere");
        assertEquals(2, b.list().size(), "a mistyped entry can be removed");
    }

    // ---- automatic blocks --------------------------------------------------------------------------

    /** Rotating addresses inside one network is one client: one entry, and no fresh start. */
    @Test
    void anAutomaticBlockHoldsForTheWholeIpv6Network() {
        IpBlocklist b = blocklist(CidrSet.of(List.of("2001:db8:42::aa")));
        b.block("[2001:db8:42:0:1:2:3:4]", 900, "auto", false);
        b.block("2001:db8:42::5", 900, "auto", false);
        assertEquals(List.of("2001:db8:42::/64"), b.list().stream().map(IpBlocklist.Entry::ip).toList());
        assertEquals(new IpBlocklist.Match("blocklist-auto", 900), b.match("[2001:db8:42:0:ffff:0:0:1]"));
        assertNull(b.match("2001:db8:42:1::1"), "the next network is another client");
        assertNull(b.match("2001:db8:42::aa"), "an allowlisted host in the network is still served");
        assertTrue(b.isBlocked("2001:db8:42::/64"), "as the offenders list asks");
        assertFalse(b.block("2001:db8::/32", 900, "auto", false), "an automatic block never names a wider range");

        assertEquals("2001:db8:42::/64", b.named("2001:db8:42::5").ip(), "a member names its network's block");
        b.unblock("2001:db8:42:0::99");
        assertNull(b.match("2001:db8:42::5"));
    }

    @Test
    void anOffendersNetworkCountsAsBlockedOnlyWhenAllOfItIs() {
        IpBlocklist b = blocklist();
        b.block("2001:db8:42::/80", 0, "part", true);
        assertFalse(b.isBlocked("2001:db8:42::/64"));
        b.block("2001:db8::/32", 0, "all", true);
        assertTrue(b.isBlocked("2001:db8:42::/64"));
    }

    @Test
    void automaticBlocksAreBoundedAndTheSoonestToEndMakesRoom() {
        IpBlocklist b = blocklist();
        b.block("203.0.113.1", 0, "by hand", true);
        for (int i = 0; i < IpBlocklist.MAX_AUTOMATIC; i++) {
            b.block("10." + (i >> 16) + "." + (i >> 8 & 255) + "." + (i & 255), 900 + i, "auto", false);
        }
        assertTrue(b.isBlocked("10.0.0.0"));
        b.block("198.51.100.1", 5_000, "auto", false);
        assertFalse(b.isBlocked("10.0.0.0"), "the one that would have ended first gave way");
        assertTrue(b.isBlocked("10.0.0.1"));
        assertTrue(b.isBlocked("198.51.100.1"));
        assertTrue(b.isBlocked("203.0.113.1"), "a manual block never gives way");
        IpBlocklist.Page page = b.page(null, 10, null);
        assertEquals(IpBlocklist.MAX_AUTOMATIC, page.automaticTotal());
        assertEquals(1, page.manualTotal());
        assertEquals("10.0.0.0", b.recentlyEnded().get(0).ip());

        clock.addAndGet(1_000_000); // and those that ended leave by themselves when the next one comes
        b.block("198.51.100.2", 900, "auto", false);
        assertEquals(1, b.page(false, 10, null).automaticTotal());
    }

    @Test
    void anAutomaticBlockNeverTakesAManualOnesPlaceAndAManualOneTakesIts() {
        IpBlocklist b = blocklist();
        b.block("203.0.113.1", 0, "by hand", true);
        b.block("203.0.113.1", 60, "auto", false);
        assertEquals("blocklist-manual", b.blockKind("203.0.113.1"));
        b.block("203.0.113.2", 60, "auto", false);
        b.block("203.0.113.2", 0, "by hand", true);
        assertEquals(2, b.list().size());
        assertTrue(b.list().stream().allMatch(IpBlocklist.Entry::manual));
        b.unblock("203.0.113.2");
        assertFalse(b.isBlocked("203.0.113.2"), "nothing is left behind the manual block");
    }

    // ---- pages -------------------------------------------------------------------------------------

    @Test
    void pagesListEveryBlockOnceInOrderAndSurviveAnEndedCursor() {
        IpBlocklist b = blocklist();
        for (int i = 0; i < 25; i++) {
            // Equal ends too, so the order within one second matters; and an IPv6 address inside a cursor.
            b.block(i % 5 == 0 ? "2001:db8:" + i + "::7" : "198.51.100." + i, i % 3 == 0 ? 0 : 100 + i / 4, "x",
                    i % 2 == 0);
        }
        List<String> seen = new java.util.ArrayList<>();
        String cursor = null;
        do {
            IpBlocklist.Page page = b.page(null, 4, cursor);
            assertTrue(page.entries().size() <= 4);
            assertEquals(13, page.manualTotal());
            assertEquals(12, page.automaticTotal());
            page.entries().forEach(e -> seen.add(e.ip()));
            cursor = page.next();
        } while (cursor != null);
        assertEquals(b.list().stream().map(IpBlocklist.Entry::ip).toList(), seen);
        assertEquals(12, b.page(false, 500, null).entries().size());
        assertTrue(b.page(true, 500, null).entries().stream().allMatch(IpBlocklist.Entry::manual));

        IpBlocklist.Page first = b.page(null, 4, null);
        String second = b.page(null, 4, first.next()).entries().get(0).ip();
        b.unblock(first.entries().getLast().ip());
        assertEquals(second, b.page(null, 4, first.next()).entries().get(0).ip(),
                "the place in the list outlives the block it was taken from");
        for (String junk : List.of("junk", ".x", "1x.y")) {
            assertThrows(IllegalArgumentException.class, () -> b.page(null, 4, junk), junk);
        }
    }

    // ---- ending ------------------------------------------------------------------------------------

    /** Nobody needs to open the screen for a timed range to end. */
    @Test
    void aRangeStopsBlockingWhenItsTimeRunsOut() {
        IpBlocklist b = blocklist();
        b.block("198.51.100.0/24", 60, "for a minute", true);
        b.block("203.0.113.0/24", 0, "for good", true);
        assertTrue(b.isBlocked("198.51.100.9"));
        clock.set(1_060L);
        assertFalse(b.isBlocked("198.51.100.9"));
        assertTrue(b.isBlocked("203.0.113.9"));
        assertEquals("198.51.100.0/24", b.recentlyEnded().get(0).ip());
    }

    /** Blocks added while others run out are all in the file: ending one never writes an older list over it. */
    @Test
    void blocksAddedWhileOthersEndAreAllStored() throws Exception {
        IpBlocklist b = blocklist();
        int each = 60;
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
        Thread ending = new Thread(() -> {
            while (!done.get()) {
                clock.incrementAndGet();
                b.isBlocked("198.51.100.1");
                b.list();
            }
        });
        ending.start();
        List<Thread> adding = new java.util.ArrayList<>();
        for (int t = 0; t < 3; t++) {
            int net = t;
            Thread thread = new Thread(() -> {
                for (int i = 0; i < each; i++) {
                    b.block("10.0." + net + "." + i, 0, "kept", true);
                    b.block("10.1." + net + "." + i, 1, "brief", true);
                }
            });
            adding.add(thread);
            thread.start();
        }
        for (Thread thread : adding) {
            thread.join(60_000);
        }
        done.set(true);
        ending.join(10_000);
        long stored = blocklist().list().stream().filter(e -> "kept".equals(e.reason())).count();
        assertEquals(3 * each, stored);
        assertEquals(3 * each, b.list().stream().filter(e -> "kept".equals(e.reason())).count());
    }

    // ---- two nodes over one folder -----------------------------------------------------------------

    private final AtomicLong nanos = new AtomicLong();

    private IpBlocklist node() {
        return new IpBlocklist(dir.resolve("blocklist.yml"), new YamlStore(), CidrSet.of(List.of()), clock::get,
                nanos::get);
    }

    @Test
    void aChangeOnOneNodeKeepsWhatAnotherNodeStored() {
        IpBlocklist a = node();
        IpBlocklist b = node();
        a.block("203.0.113.0/24", 0, "on a", true);
        b.block("198.51.100.7", 0, "on b", true);
        assertEquals(2, node().list().size(), "both are in the file");
        assertTrue(b.isBlocked("203.0.113.9"), "b read a's block as the base of its own");
        a.unblock("198.51.100.7");
        assertEquals(List.of("203.0.113.0/24"), node().list().stream().map(IpBlocklist.Entry::ip).toList());
    }

    @Test
    void anotherNodesChangeIsTakenOverWithinSeconds() {
        IpBlocklist a = node();
        IpBlocklist b = node();
        a.block("203.0.113.7", 0, "on a", true);
        assertFalse(b.isBlocked("203.0.113.7"), "not looked yet: requests do not read the disk each time");
        nanos.addAndGet(FileWatch.INTERVAL_SECONDS * 1_000_000_000L);
        assertTrue(b.isBlocked("203.0.113.7"));
        a.unblock("203.0.113.7");
        nanos.addAndGet(FileWatch.INTERVAL_SECONDS * 1_000_000_000L);
        assertFalse(b.isBlocked("203.0.113.7"));
    }

    /** A file that vanishes or breaks while the service runs lifts no block, and the next change repairs it. */
    @Test
    void aMissingOrBrokenFileLiftsNoBlock() throws IOException {
        IpBlocklist b = node();
        b.block("203.0.113.7", 0, "x", true);
        for (String broken : new String[] {null, "entries: [[["}) {
            Path file = dir.resolve("blocklist.yml");
            if (broken == null) {
                Files.delete(file);
            } else {
                Files.writeString(file, broken);
            }
            nanos.addAndGet(FileWatch.INTERVAL_SECONDS * 1_000_000_000L);
            assertTrue(b.isBlocked("203.0.113.7"));
            b.block("203.0.113.8", 0, "x", true);
            assertEquals(2, node().list().size());
        }
    }

    /** With the disk full a block still works here, and is stored with the next change that can be. */
    @Test
    void aBlockThatCouldNotBeStoredIsKeptAndStoredLater() throws IOException {
        java.util.concurrent.atomic.AtomicBoolean full = new java.util.concurrent.atomic.AtomicBoolean();
        YamlStore yaml = org.mockito.Mockito.spy(new YamlStore());
        org.mockito.Mockito.doAnswer(call -> {
            if (full.get()) {
                throw new IOException("no space left");
            }
            return call.callRealMethod();
        }).when(yaml).write(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        IpBlocklist b = new IpBlocklist(dir.resolve("blocklist.yml"), yaml, CidrSet.of(List.of()), clock::get,
                nanos::get);
        b.block("203.0.113.1", 0, "x", true);
        full.set(true);
        b.block("203.0.113.2", 0, "x", true);
        nanos.addAndGet(FileWatch.INTERVAL_SECONDS * 1_000_000_000L);
        assertTrue(b.isBlocked("203.0.113.2"));
        full.set(false);
        b.block("203.0.113.3", 0, "x", true);
        assertEquals(3, node().list().size());
    }

    // ---- a file that fails -------------------------------------------------------------------------

    private enum Disk { WORKS, READ_FAILS, WRITE_FAILS }

    private final java.util.concurrent.atomic.AtomicReference<Disk> disk =
            new java.util.concurrent.atomic.AtomicReference<>(Disk.WORKS);

    /** A node whose reads or writes of the file fail while {@link #disk} says so. The file itself is untouched. */
    private IpBlocklist nodeWithDisk() throws IOException {
        YamlStore yaml = org.mockito.Mockito.spy(new YamlStore());
        org.mockito.Mockito.doAnswer(call -> {
            if (disk.get() == Disk.READ_FAILS) {
                throw new java.nio.file.AccessDeniedException("blocklist.yml");
            }
            return call.callRealMethod();
        }).when(yaml).read(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.doAnswer(call -> {
            if (disk.get() == Disk.WRITE_FAILS) {
                throw new IOException("no space left");
            }
            return call.callRealMethod();
        }).when(yaml).write(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        return new IpBlocklist(dir.resolve("blocklist.yml"), yaml, CidrSet.of(List.of()), clock::get, nanos::get);
    }

    private void secondsPass() {
        nanos.addAndGet(FileWatch.INTERVAL_SECONDS * 1_000_000_000L);
    }

    private static List<String> addresses(IpBlocklist b) {
        return b.list().stream().map(IpBlocklist.Entry::ip).sorted().toList();
    }

    /** After a failed write the node goes on taking over other nodes' changes, and its own reach the file later. */
    @Test
    void aFailedWriteNeitherHidesNorErasesAnotherNodesChanges() throws IOException {
        IpBlocklist a = nodeWithDisk();
        IpBlocklist b = node();
        a.block("192.0.2.1", 0, "first", true);
        a.block("192.0.2.2", 0, "first", true);
        disk.set(Disk.WRITE_FAILS);
        a.block("203.0.113.7", 0, "on a", true);
        a.unblock("192.0.2.1");
        assertTrue(a.isUnsaved("203.0.113.7") && a.isUnsaved("192.0.2.1"));
        assertFalse(a.isUnsaved("192.0.2.2"));

        b.block("198.51.100.0/24", 0, "on b", true);
        secondsPass();
        assertTrue(a.isBlocked("198.51.100.9"), "b's block is taken over although a's write failed");
        assertTrue(a.isBlocked("203.0.113.7"), "and a's own stays in force");
        assertFalse(a.isBlocked("192.0.2.1"), "as does its unblock");
        assertEquals(List.of("192.0.2.1", "192.0.2.2", "198.51.100.0/24"), addresses(node()), "not stored yet");

        disk.set(Disk.WORKS);
        secondsPass();
        a.isBlocked("192.0.2.99"); // any request
        assertEquals(List.of("192.0.2.2", "198.51.100.0/24", "203.0.113.7"), addresses(node()),
                "stored without waiting for another change, over what b stored meanwhile");
        assertFalse(a.isUnsaved("203.0.113.7") || a.isUnsaved("192.0.2.1"));
    }

    /** A file nobody could read is not written over; and it is read as soon as it can be, though it never changed. */
    @Test
    void aFileThatCannotBeReadIsNeverWrittenOverAndIsTriedAgain() throws IOException {
        node().block("192.0.2.1", 0, "already there", true);
        String before = Files.readString(dir.resolve("blocklist.yml"));
        disk.set(Disk.READ_FAILS);
        IpBlocklist b = nodeWithDisk();
        assertFalse(b.isBlocked("192.0.2.1"));
        b.block("203.0.113.7", 0, "meanwhile", true);
        assertTrue(b.isBlocked("203.0.113.7"), "it applies here at once");
        assertTrue(b.isUnsaved("203.0.113.7"), "and is known not to be stored");
        assertEquals(before, Files.readString(dir.resolve("blocklist.yml")));

        disk.set(Disk.WORKS);
        secondsPass();
        assertTrue(b.isBlocked("192.0.2.1"), "the same file, readable now");
        assertFalse(b.isUnsaved("203.0.113.7"));
        assertEquals(List.of("192.0.2.1", "203.0.113.7"), addresses(node()));
    }

    /** The same without a change waiting: only looking again can find out. */
    @Test
    void aFailedReadIsTriedAgainAtTheNextLook() throws IOException {
        IpBlocklist b = nodeWithDisk();
        node().block("192.0.2.1", 0, "x", true);
        disk.set(Disk.READ_FAILS);
        secondsPass();
        assertFalse(b.isBlocked("192.0.2.1"));
        disk.set(Disk.WORKS);
        secondsPass();
        assertTrue(b.isBlocked("192.0.2.1"));
    }

    private List<Path> setAside() throws IOException {
        try (var files = Files.list(dir)) {
            return files.filter(f -> YamlStore.isSetAside(f.getFileName().toString())).toList();
        }
    }

    /** A malformed file is replaced by the next change, and what it held is kept for a person to look at. */
    @Test
    void aMalformedFileIsKeptBesideTheOneThatReplacesIt() throws IOException {
        String malformed = "entries:\n  - { ip: 192.0.2.1, reason: \"typo }\n";
        Files.writeString(dir.resolve("blocklist.yml"), malformed);
        IpBlocklist b = node();
        secondsPass();
        b.list();
        assertTrue(setAside().isEmpty(), "reading alone changes nothing: someone may be editing it");
        assertEquals(malformed, Files.readString(dir.resolve("blocklist.yml")));
        b.block("203.0.113.7", 0, "x", true);
        assertFalse(b.isUnsaved("203.0.113.7"));
        assertEquals(List.of("203.0.113.7"), addresses(node()));
        assertEquals(1, setAside().size());
        assertEquals(malformed, Files.readString(setAside().get(0)));
    }

    /** {@code entries: []} is a list someone emptied; a file without a list is one still being written. */
    @Test
    void aHalfWrittenFileLiftsNothingAndAnEmptiedListLiftsAll() throws IOException {
        IpBlocklist b = node();
        b.block("203.0.113.7", 0, "x", true);
        for (String half : List.of("", "entries:", "entries:\n", "# blocked by hand\n", "entr: 1\n")) {
            Files.writeString(dir.resolve("blocklist.yml"), half);
            secondsPass();
            assertTrue(b.isBlocked("203.0.113.7"), "'" + half + "'");
        }
        Files.writeString(dir.resolve("blocklist.yml"), "entries: []\n");
        secondsPass();
        assertFalse(b.isBlocked("203.0.113.7"));
    }
}
