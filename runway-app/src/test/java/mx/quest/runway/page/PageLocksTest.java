package mx.quest.runway.page;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.TemplateCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The page locks never wait for each other in a circle. All pages of all sites share a fixed number of them, so two
 * calls about unrelated pages can meet on two locks; if each held one and waited for the other's, both would hang,
 * and with them every later call about a page behind either lock. Each test builds exactly that meeting: ids are
 * chosen by the lock they fall on, and both threads hold their first lock before either goes on.
 */
class PageLocksTest {

    private static final String SITE = "acme";
    private static final long PATIENCE_SECONDS = 20;

    @TempDir
    Path external;
    private PageWriteService writer;
    private PageStore pages;

    @BeforeEach
    void setUp() throws IOException {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        sites.save(new Site(SITE, "Acme", List.of("acme.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
        pages = new PageStore(layout, yaml);
        writer = new PageWriteService(layout, yaml, pages, mock(TemplateCacheService.class),
                new PageAuthoringValidator(sites, pages));
        Files.createDirectories(layout.siteDir(SITE).resolve("templates"));
    }

    private static Page page(String slug) {
        return new Page(slug, "/" + slug, Map.of(), List.of(), Map.of("en", "T"), Map.of(), "", "_master", true, false,
                null, null);
    }

    /** The first {@code prefix<n>} whose lock is, or is not, the one of {@code slug}. */
    private String idOn(String slug, String prefix, boolean same) {
        return writer.withPageLock(SITE, slug, () -> {
            Predicate<String> held = id -> writer.isPageLockHeldByCurrentThread(SITE, id);
            return IntStream.range(0, 100_000).mapToObj(n -> prefix + n).filter(same ? held : held.negate())
                    .findFirst().orElseThrow();
        });
    }

    /** Runs both at once, each on a thread of its own, and fails instead of hanging when they do not finish. */
    private static void together(Runnable one, Runnable two) throws Exception {
        CompletableFuture<?>[] both = {started(one), started(two)};
        CompletableFuture.allOf(both).get(PATIENCE_SECONDS, TimeUnit.SECONDS);
    }

    private static CompletableFuture<Void> started(Runnable work) {
        return CompletableFuture.runAsync(work, task -> Thread.ofPlatform().daemon().start(task));
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(PATIENCE_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** What the quality gate does while a save or an approval holds the page. */
    @Test
    void twoPagesRenderedUnderTheirLocksDoNotWaitForEachOther() throws Exception {
        String b = idOn("a", "b", false);
        String scratchOnA = idOn("a", PageAuthoringValidator.SCRATCH_SLUG_PREFIX, true);
        String scratchOnB = idOn(b, PageAuthoringValidator.SCRATCH_SLUG_PREFIX, true);
        CyclicBarrier bothHold = new CyclicBarrier(2);
        together(() -> underLock("a", scratchOnB, bothHold), () -> underLock(b, scratchOnA, bothHold));
        assertTrue(pages.find(SITE, scratchOnA).isEmpty(), "deleted again");
        assertTrue(pages.find(SITE, scratchOnB).isEmpty(), "deleted again");
    }

    private void underLock(String slug, String scratch, CyclicBarrier bothHold) {
        writer.withPageLock(SITE, slug, () -> {
            await(bothHold);
            writer.writeScratch(SITE, page(scratch), "<html/>", null);
            return writer.delete(SITE, scratch);
        });
    }

    @Test
    void theLocksOfTwoPagesAreTakenInOneOrderWhicheverIsNamedFirst() throws Exception {
        String b = idOn("a", "b", false);
        together(() -> manyTimes("a", b), () -> manyTimes(b, "a"));
    }

    private void manyTimes(String first, String second) {
        for (int i = 0; i < 20_000; i++) {
            writer.withPageLocks(SITE, first, second, () -> {
                Thread.onSpinWait();
                return null;
            });
        }
    }

    @Test
    void bothPagesAreHeldAlsoWhenTheyShareALock() {
        for (String other : List.of(idOn("a", "b", true), idOn("a", "b", false))) {
            assertEquals("done", writer.withPageLocks(SITE, "a", other, () -> {
                assertTrue(writer.isPageLockHeldByCurrentThread(SITE, "a"));
                assertTrue(writer.isPageLockHeldByCurrentThread(SITE, other));
                return "done";
            }));
            assertFalse(writer.isPageLockHeldByCurrentThread(SITE, "a"));
        }
    }

    /** An edit in progress finishes first and travels with the page; nothing it wrote is lost. */
    /** Each would find the address free while the other is still a draft; both published, it answers with an error. */
    @Test
    void twoPagesOnOneAddressAreNeverPublishedAtOnce() throws Exception {
        for (int round = 0; round < 40; round++) {
            String one = "one" + round;
            String two = "two" + round;
            for (String slug : List.of(one, two)) {
                writer.save("acme", new Page(slug, "/promo" + round, Map.of(), List.of(), Map.of("en", "T"), Map.of(), "",
                        "_master", true), "<p>x</p>", null);
            }
            CyclicBarrier together = new CyclicBarrier(2);
            together(() -> publish(one, together), () -> publish(two, together));
            assertEquals(1, pages.findAll("acme").stream().filter(Page::published)
                    .filter(p -> p.slug().equals(one) || p.slug().equals(two)).count());
        }
    }

    private void publish(String slug, CyclicBarrier together) {
        await(together);
        try {
            writer.setDraft("acme", slug, false);
        } catch (PageAuthoringException taken) {
            assertEquals("path-collision", taken.code());
        }
    }

    @Test
    void aRenameWaitsForTheEditInProgress() throws Exception {
        writer.create(SITE, page("offer"), "<p>old</p>", null);
        CyclicBarrier editing = new CyclicBarrier(2);
        together(() -> writer.withPageLock(SITE, "offer", () -> {
            await(editing);
            pause(); // long enough for a rename that did not wait to have read the old source
            writer.save(SITE, page("offer"), "<p>new</p>", null);
            return null;
        }), () -> {
            await(editing);
            writer.rename(SITE, "offer", "offers");
        });
        assertTrue(pages.find(SITE, "offer").isEmpty());
        assertEquals("<p>new</p>", writer.readBody(SITE, "offers").orElseThrow());
    }

    private static void pause() {
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** An id no page can have has a lock like any other: whether it is valid is for the action to say. */
    @Test
    void anIdNoPageCanHaveReachesTheActionsOwnCheck() {
        assertNotNull(writer.withPageLock(SITE, "a|b", () -> "ran"));
        PageAuthoringException refused = assertThrows(PageAuthoringException.class,
                () -> writer.create(SITE, page("a|b"), "<html/>", null));
        assertEquals("unsafe-slug", refused.code());
    }
}
