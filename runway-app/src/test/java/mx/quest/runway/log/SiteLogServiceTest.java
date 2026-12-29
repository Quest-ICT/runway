package mx.quest.runway.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The async log capture engine: write, anonymize, audit, injection-safety, tail, retention prune. */
class SiteLogServiceTest {

    @TempDir
    Path external;
    private StorageLayout layout;
    private SiteLogConfigService configs;
    private LogProperties props;

    @BeforeEach
    void setUp() throws IOException {
        StorageProperties sp = new StorageProperties();
        sp.setExternal(external);
        layout = StorageLayout.from(sp);
        configs = new SiteLogConfigService(layout, new YamlStore());
        props = new LogProperties();
        for (String site : List.of("acme", "other")) {
            Files.createDirectories(layout.siteDir(site));
            Files.writeString(layout.siteDir(site).resolve("site.yml"), "id: " + site + "\n");
        }
    }

    /** Offers events, then flushes deterministically by stopping the daemon (which drains what remains). */
    private SiteLogService started() {
        SiteLogService svc = new SiteLogService(layout, configs, props);
        svc.start();
        return svc;
    }

    @Test
    void accessIsCapturedAnonymizedByDefaultAndTailable() {
        SiteLogService svc = started();
        svc.access("acme", "1.2.3.4", "GET", "/about", 200);
        svc.stop();

        List<String> lines = svc.tail("acme", LogKind.ACCESS, 10);
        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("1.2.3.0"), lines.get(0)); // last octet masked
        assertFalse(lines.get(0).contains("1.2.3.4"), "the full IP is never persisted when anonymizing");
        assertTrue(lines.get(0).contains("GET\t/about\t200"), lines.get(0));
    }

    @Test
    void anonymizationCanBeTurnedOff() throws IOException {
        configs.save("acme", new SiteLogConfig(false, null));
        SiteLogService svc = started();
        svc.access("acme", "1.2.3.4", "GET", "/x", 200);
        svc.stop();
        assertTrue(svc.tail("acme", LogKind.ACCESS, 10).get(0).contains("1.2.3.4"));
    }

    @Test
    void auditIsCapturedInItsOwnLogSeparateFromAccess() {
        SiteLogService svc = started();
        svc.audit("acme", "admin", "login.success", "");
        svc.stop();
        assertTrue(svc.tail("acme", LogKind.AUDIT, 10).get(0).contains("admin\tlogin.success"));
        assertTrue(svc.tail("acme", LogKind.ACCESS, 10).isEmpty(), "audit does not leak into the access log");
    }

    @Test
    void crlfInAFieldCannotInjectANewLogLine() {
        SiteLogService svc = started();
        svc.access("acme", "1.2.3.4", "GET", "/x\r\nFAKE 500 injected", 200);
        svc.stop();
        assertEquals(1, svc.tail("acme", LogKind.ACCESS, 10).size(), "the CRLF was stripped — still one line");
    }

    @Test
    void logsAreScopedToTheirSite() {
        SiteLogService svc = started();
        svc.access("other", "9.9.9.9", "GET", "/x", 200);
        svc.stop();
        assertTrue(svc.tail("acme", LogKind.ACCESS, 10).isEmpty(), "acme never sees other's log");
    }

    @Test
    void auditLinesCarryAnOffsetWhileAccessLinesKeepTheirShape() {
        SiteLogService svc = started();
        svc.audit("acme", "admin", "page.published", "home");
        svc.access("acme", "1.2.3.4", "GET", "/", 200);
        svc.stop();
        String audit = svc.tail("acme", LogKind.AUDIT, 1).get(0);
        String access = svc.tail("acme", LogKind.ACCESS, 1).get(0);
        assertTrue(audit.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}(Z|[+-]\\d{2}:\\d{2})\\t.*"), audit);
        assertTrue(access.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\t.*"),
                "the access log is unchanged (operators may parse it): " + access);
    }

    @Test
    void queryAuditReadsOnlyThatSitesJournal() {
        SiteLogService svc = started();
        svc.audit("acme", "admin", "page.saved", "home");
        svc.audit("other", "intruder", "page.deleted", "secret");
        svc.stop();
        AuditPage acme = svc.queryAudit("acme", AuditQuery.ALL, 0, 10);
        assertEquals(1, acme.rows().size());
        assertEquals("page.saved", acme.rows().get(0).action());
        assertTrue(acme.rows().get(0).offsetKnown());
        assertEquals("intruder", svc.queryAudit("other", AuditQuery.ALL, 0, 10).rows().get(0).actor());
    }

    @Test
    void queryAuditOfAnUnsafeSiteIdReadsNothing() {
        SiteLogService svc = started();
        svc.audit("acme", "admin", "page.saved", "home");
        svc.stop();
        assertTrue(svc.queryAudit("../acme", AuditQuery.ALL, 0, 10).rows().isEmpty());
        assertTrue(svc.queryAudit("acme/../acme", AuditQuery.ALL, 0, 10).rows().isEmpty());
    }

    @Test
    void retentionPrunesDayFilesOlderThanTheClampedWindow() throws IOException {
        Path dir = Files.createDirectories(layout.siteDir("acme").resolve("logs"));
        Path old = Files.writeString(dir.resolve("access-2020-01-01.log"), "old\n");
        LocalDate today = LocalDate.now();
        Path recent = Files.writeString(dir.resolve("access-" + today.minusDays(1) + ".log"), "recent\n");
        configs.save("acme", new SiteLogConfig(null, 5)); // keep 5 days

        SiteLogService svc = new SiteLogService(layout, configs, props);
        svc.pruneAll(today);

        assertFalse(Files.exists(old), "a file older than the retention window is pruned");
        assertTrue(Files.exists(recent), "a recent file is kept");
    }

    @Test
    void maskIpHandlesIpv4AndIpv6() {
        assertEquals("203.0.113.0", SiteLogService.maskIp("203.0.113.45"));
        assertEquals("2001:db8:1::", SiteLogService.maskIp("2001:db8:1:2:3:4:5:6"));
    }

    @Test
    void tailOfAnOversizedDayFileReadsOnlyTheEndAndReturnsTheLastLines() throws IOException {
        // A day-file well over the 512 KiB tail window must not be pulled whole into the heap.
        Path dir = Files.createDirectories(layout.siteDir("acme").resolve("logs"));
        LocalDate today = LocalDate.now();
        Path file = dir.resolve("access-" + today + ".log");
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 20_000; i++) { // ~20k lines of ~40 bytes ≈ 800 KB > 512 KiB window
            big.append("2026-07-02 00:00:00\t10.0.0.1\tGET\t/page-").append(i).append("\t200\n");
        }
        Files.writeString(file, big.toString());

        SiteLogService svc = new SiteLogService(layout, configs, props);
        List<String> lines = svc.tail("acme", LogKind.ACCESS, 3);
        assertEquals(3, lines.size());
        assertTrue(lines.get(2).endsWith("/page-19999\t200"), lines.get(2)); // the newest line survives
    }

    @Test
    void underAFloodAccessLinesAreDroppedBeforeAuditLines() {
        props.setQueueCapacity(16); // reserve: 16 / 8 = 2 slots for audit only
        SiteLogService svc = new SiteLogService(layout, configs, props);
        svc.acceptWithoutWriting();
        for (int i = 0; i < 20; i++) {
            svc.access("acme", "203.0.113.9", "POST", "/login", 302);
        }
        assertEquals(14, svc.queued(), "access lines stop short of the audit reserve");
        assertEquals(6, svc.droppedCount());
        svc.audit("acme", "-", "login.failure", "user=a");
        svc.audit("acme", "-", "login.failure", "user=b");
        assertEquals(16, svc.queued(), "the reserve takes the audit lines the flood would have crowded out");
        assertEquals(6, svc.droppedCount());
        svc.audit("acme", "-", "login.failure", "user=c");
        assertEquals(7, svc.droppedCount(), "a full queue drops an audit line too: the reserve is not unbounded");
    }

    @Test
    void anOperationsAuditLineIsOnDiskWhenTheCallReturnsEvenWithTheQueueFull() {
        props.setQueueCapacity(16);
        SiteLogService svc = new SiteLogService(layout, configs, props);
        svc.acceptWithoutWriting();
        for (int i = 0; i < 40; i++) {
            svc.audit("acme", "-", "login.failure", "user=" + i); // a flood fills the queue; nothing is written
        }
        assertTrue(svc.tail("acme", LogKind.AUDIT, 10).isEmpty(), "the queued lines are not on disk yet");
        long dropped = svc.droppedCount();
        svc.auditNow("acme", "api:t_1", "user.created", "bob (OPERATOR) via=api token=agent");
        List<String> lines = svc.tail("acme", LogKind.AUDIT, 10);
        assertEquals(1, lines.size(), "the operation's line bypassed the full queue");
        assertTrue(lines.get(0).contains("api:t_1\tuser.created\tbob (OPERATOR) via=api token=agent"));
        assertEquals(dropped, svc.droppedCount(), "nothing dropped for it");
    }

    @Test
    void aLineForADeletedSiteDoesNotBringItsFolderBack() {
        SiteLogService svc = started();
        svc.access("gone", "1.2.3.4", "GET", "/", 200); // queued before the deletion, written after it
        svc.auditNow("gone", "root", "site.deleted", "");
        svc.stop();

        assertFalse(Files.exists(layout.siteDir("gone")));
    }

    @Test
    void aNodePrunesByTheStoredRetentionAndNotByTheOneItRemembers() throws IOException {
        SiteLogConfigService otherNode = new SiteLogConfigService(layout, new YamlStore());
        assertTrue(configs.get("acme").retentionDays() == null); // this node remembers the default, 30 days
        otherNode.save("acme", new SiteLogConfig(null, 90));
        LocalDate today = LocalDate.now();
        Path dir = Files.createDirectories(layout.siteDir("acme").resolve("logs"));
        Path audit = Files.writeString(dir.resolve("audit-" + today.minusDays(60) + ".log"), "who did it\n");

        new SiteLogService(layout, configs, props).pruneAll(today);

        assertTrue(Files.exists(audit), "kept for 90 days");
    }

    @Test
    void whileTheSettingsCannotBeReadNoLogIsDeleted() throws IOException {
        Files.writeString(layout.siteDir("acme").resolve("log.yml"), "retentionDays: 90\n\tanonymizeIp: true\n");
        LocalDate today = LocalDate.now();
        for (String site : List.of("acme", "other")) {
            Files.writeString(Files.createDirectories(layout.siteDir(site).resolve("logs"))
                    .resolve("audit-" + today.minusDays(60) + ".log"), "x\n");
        }

        new SiteLogService(layout, configs, props).pruneAll(today);

        assertTrue(Files.exists(layout.siteDir("acme").resolve("logs/audit-" + today.minusDays(60) + ".log")));
        assertFalse(Files.exists(layout.siteDir("other").resolve("logs/audit-" + today.minusDays(60) + ".log")),
                "the other sites are pruned as always");
    }

    @Test
    void anotherNodesAnonymizeSwitchIsFollowed() throws IOException {
        SiteLogConfigService otherNode = new SiteLogConfigService(layout, new YamlStore());
        configs.save("acme", new SiteLogConfig(false, null));
        assertFalse(configs.get("acme").anonymize());
        otherNode.save("acme", new SiteLogConfig(true, null));
        configs.onSiteChanged(new mx.quest.runway.site.SiteChangedEvent("acme",
                mx.quest.runway.site.SiteChangedEvent.Kind.UPDATED));
        assertTrue(configs.get("acme").anonymize());
    }
}
