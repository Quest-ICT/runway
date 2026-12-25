package mx.quest.runway.site;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Locale;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SiteStoreTest {

    private static final Locale EN = Locale.ENGLISH;

    private static SiteStore storeIn(Path external) {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        return new SiteStore(StorageLayout.from(props), new YamlStore());
    }

    private static Site site(String id, String... hosts) {
        return new Site(id, id + " name", List.of(hosts), EN, List.of(EN), null, SiteStatus.ACTIVE);
    }

    @Test
    void savesAndReadsBack(@TempDir Path tmp) {
        SiteStore store = storeIn(tmp);
        Site s = site("acme", "acme.test");
        store.save(s);
        assertTrue(store.exists("acme"));
        assertEquals(s, store.find("acme").orElseThrow());
    }

    /**
     * Pins how {@code site.yml} writes languages and status, which the operator manual documents for hand edits: a
     * region language is a hyphenated tag ({@code pt-BR}), status is {@code ACTIVE} or {@code SUSPENDED}, and a hand
     * edit that writes the underscore form ({@code pt_BR}) still reads as the same language.
     */
    @Test
    void regionLanguagesAndStatusAsTheFileStoresThem(@TempDir Path tmp) throws IOException {
        SiteStore store = storeIn(tmp);
        Locale ptBr = Locale.forLanguageTag("pt-BR");
        store.save(new Site("acme", "Acme", List.of("acme.test"), ptBr, List.of(ptBr, EN), null, SiteStatus.SUSPENDED));
        Path file = tmp.resolve("sites").resolve("acme").resolve("site.yml");
        String yaml = Files.readString(file);
        assertTrue(yaml.contains("defaultLocale: \"pt-BR\""), yaml);
        assertTrue(yaml.contains("- \"pt-BR\""), yaml);
        assertTrue(yaml.contains("status: \"SUSPENDED\""), yaml);

        Files.writeString(file, yaml.replace("pt-BR", "pt_BR"));
        store.evict("acme");
        Site read = store.find("acme").orElseThrow();
        assertEquals(ptBr, read.defaultLocale());
        assertEquals(List.of(ptBr, EN), read.locales());
        assertEquals(SiteStatus.SUSPENDED, read.status());
    }

    @Test
    void findAbsentIsEmpty(@TempDir Path tmp) {
        assertTrue(storeIn(tmp).find("nope").isEmpty());
    }

    @Test
    void unsafeIdIsEmptyNotResolved(@TempDir Path tmp) {
        assertTrue(storeIn(tmp).find("..").isEmpty());
        assertFalse(storeIn(tmp).exists("../x"));
    }

    @Test
    void findAllIsOrderedById(@TempDir Path tmp) {
        SiteStore store = storeIn(tmp);
        store.save(site("beta", "beta.test"));
        store.save(site("alpha", "alpha.test"));
        assertEquals(List.of("alpha", "beta"), store.findAll().stream().map(Site::id).toList());
    }

    @Test
    void findAllSkipsFoldersWithoutSiteYml(@TempDir Path tmp) throws IOException {
        SiteStore store = storeIn(tmp);
        store.save(site("real", "real.test"));
        Files.createDirectories(tmp.resolve("sites").resolve("emptydir"));
        assertEquals(List.of("real"), store.findAll().stream().map(Site::id).toList());
    }

    @Test
    void evictDropsCacheSoOnDiskChangesAreSeen(@TempDir Path tmp) throws IOException {
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        assertTrue(store.find("acme").isPresent()); // populate cache
        // Remove the file out of band, then evict — find must now reflect the absence.
        Files.delete(tmp.resolve("sites").resolve("acme").resolve("site.yml"));
        store.evict("acme");
        assertTrue(store.find("acme").isEmpty());
    }

    /**
     * A cluster peer rewrites {@code site.yml} on the shared storage and this node only hears the replayed event:
     * the event alone must make the next read see the peer's record, or the node keeps serving the old one.
     */
    @Test
    void aSiteEventDropsTheCachedRecordSoAPeersChangeIsSeen(@TempDir Path tmp) throws IOException {
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        assertEquals(SearchEngines.VISIBLE, store.find("acme").orElseThrow().searchEngines()); // cached
        SiteStore peer = storeIn(tmp);
        peer.save(site("acme", "acme.test").withSearchEngines(SearchEngines.HIDDEN));
        assertEquals(SearchEngines.VISIBLE, store.find("acme").orElseThrow().searchEngines(), "still cached");
        store.onSiteChanged(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED));
        assertEquals(SearchEngines.HIDDEN, store.find("acme").orElseThrow().searchEngines());
    }

    /**
     * Two edits of different fields at the same moment both survive: the second waits for the first and reads its
     * result, instead of writing the first one's field back to its old value.
     */
    @Test
    void concurrentUpdatesOfDifferentFieldsBothSurvive(@TempDir Path tmp) throws Exception {
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        java.util.concurrent.CountDownLatch insideA = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch bStarted = new java.util.concurrent.CountDownLatch(1);
        Thread a = new Thread(() -> store.update("acme", s -> {
            insideA.countDown();
            try {
                bStarted.await();
                Thread.sleep(200); // B is now waiting for the lock (or, without it, has already saved)
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return s.withConfig("Renamed", s.defaultLocale(), s.locales());
        }));
        a.start();
        insideA.await();
        Thread b = new Thread(() -> {
            bStarted.countDown();
            store.update("acme", s -> s.withSearchEngines(SearchEngines.HIDDEN));
        });
        b.start();
        a.join(5000);
        b.join(5000);
        Site stored = storeIn(tmp).find("acme").orElseThrow();
        assertEquals("Renamed", stored.name());
        assertEquals(SearchEngines.HIDDEN, stored.searchEngines());
        SiteStore.Change noop = store.update("acme", s -> s);
        assertFalse(noop.changed(), "an equal record is not written");
        assertThrows(IllegalArgumentException.class, () -> store.update("nope", s -> s));
    }

    /** An unknown value in a hand-edited {@code site.yml} reads as hidden: a typo never exposes a hidden site. */
    @Test
    void anUnknownSearchEnginesValueInTheFileReadsAsHidden(@TempDir Path tmp) throws IOException {
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        Path file = tmp.resolve("sites").resolve("acme").resolve("site.yml");
        String yaml = Files.readString(file).lines().filter(line -> !line.startsWith("searchEngines:"))
                .collect(java.util.stream.Collectors.joining("\n", "", "\nsearchEngines: \"hiden\"\n"));
        Files.writeString(file, yaml);
        store.evict("acme");
        assertEquals(SearchEngines.HIDDEN, store.find("acme").orElseThrow().searchEngines());
    }

    @Test
    void anOverlongMaintenanceMessageIsCappedAndClearedWhenOff() {
        Site withHuge = new Site("acme", "Acme", List.of(), EN, List.of(EN), null, SiteStatus.ACTIVE,
                true, "x".repeat(5000));
        assertEquals(2000, withHuge.maintenanceMessage().length(), "message is capped to avoid bloating the 503 body");
        // Turning maintenance off drops the message entirely.
        assertEquals(null, withHuge.withMaintenance(false, "still here").maintenanceMessage());
    }

    /**
     * Upgrade path: a site.yml written by a pre-maintenance build (no maintenance keys) must still load,
     * defaulting maintenance off — otherwise upgrading would break every existing site.
     */
    @Test
    void legacySiteYmlWithoutMaintenanceKeysLoadsWithMaintenanceOff(@TempDir Path tmp) throws IOException {
        Path dir = tmp.resolve("sites").resolve("legacy");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("site.yml"),
                "id: legacy\nname: Legacy\nhosts:\n  - legacy.test\ndefaultLocale: en\nlocales:\n  - en\n"
                        + "status: ACTIVE\n");
        SiteStore store = storeIn(tmp);
        Site loaded = store.find("legacy").orElseThrow();
        assertFalse(loaded.maintenance(), "missing maintenance key defaults to off");
        assertEquals(null, loaded.maintenanceMessage());
    }

    /**
     * A site whose folder cannot be searched is "cannot tell", never "no such site": a plugin that takes a missing
     * site for a deleted one would drop its data. A listing still goes on past it.
     */
    @Test
    void aSiteFolderThatCannotBeSearchedIsAnErrorNotAMissingSite(@TempDir Path tmp) throws IOException {
        Assumptions.assumeTrue(!"root".equals(System.getProperty("user.name")), "root reads any folder");
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        store.save(site("beta", "beta.test"));
        Path dir = tmp.resolve("sites").resolve("acme");
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rw-------"));
        try {
            store.evict("acme");
            assertThrows(UncheckedIOException.class, () -> store.find("acme"));
            assertEquals(List.of("beta"), store.findAll().stream().map(Site::id).toList());
            assertTrue(store.find("gone").isEmpty(), "a site that is not there is still simply missing");
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
        store.evict("acme");
        assertTrue(store.find("acme").isPresent());
    }

    /**
     * One record that is YAML but no site record takes only its own site out: the others stay listed and routed, and
     * reading the broken one says "cannot tell", never "no such site".
     */
    @Test
    void aRecordThatIsNoSiteLeavesTheOtherSitesListedAndRouted(@TempDir Path tmp) throws IOException {
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        store.save(site("beta", "beta.test"));
        Path file = tmp.resolve("sites").resolve("acme").resolve("site.yml");
        String good = Files.readString(file);
        for (String bad : List.of(good.replace("ACTIVE", "SUSPENDE"),
                good.lines().filter(line -> !line.startsWith("name:")).reduce("", (a, b) -> a + b + "\n"),
                "id: [unclosed")) {
            Files.writeString(file, bad);
            store.evict("acme");
            assertThrows(java.io.UncheckedIOException.class, () -> store.find("acme"));
            assertEquals(List.of("beta"), store.findAll().stream().map(Site::id).toList());
            StorageProperties props = new StorageProperties();
            props.setExternal(tmp);
            SiteResolver resolver = new SiteResolver(store, new mx.quest.runway.platform.PlatformSettingsStore(
                    StorageLayout.from(props), new YamlStore()));
            assertEquals("beta", resolver.resolve("beta.test").orElseThrow().id());
            assertTrue(resolver.resolve("acme.test").isEmpty());
        }
    }

    /** An update starts from the file: a peer's change made since this node cached the record is kept. */
    @Test
    void anUpdateReadsTheFileNotTheCachedRecord(@TempDir Path tmp) {
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        assertEquals(SearchEngines.VISIBLE, store.find("acme").orElseThrow().searchEngines()); // cached
        storeIn(tmp).save(site("acme", "acme.test").withSearchEngines(SearchEngines.HIDDEN)); // a peer, no event yet
        SiteStore.Change change = store.update("acme", s -> s.withConfig("Renamed", s.defaultLocale(), s.locales()));
        assertEquals(SearchEngines.HIDDEN, change.before().searchEngines());
        Site stored = storeIn(tmp).find("acme").orElseThrow();
        assertEquals("Renamed", stored.name());
        assertEquals(SearchEngines.HIDDEN, stored.searchEngines());
    }

    /** An update that meets a deletion waits for it and then finds no site: it never writes one back. */
    @Test
    void anUpdateDuringADeletionDoesNotBringTheSiteBack(@TempDir Path tmp) throws Exception {
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        java.util.concurrent.atomic.AtomicReference<Throwable> refused = new java.util.concurrent.atomic.AtomicReference<>();
        Thread edit = new Thread(() -> {
            try {
                store.update("acme", s -> s.withSearchEngines(SearchEngines.HIDDEN));
            } catch (RuntimeException e) {
                refused.set(e);
            }
        });
        store.locked("acme", () -> {
            edit.start();
            // The edit is at the lock: only then is the file removed, so without the lock it would have read it.
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (edit.getState() != Thread.State.BLOCKED && edit.isAlive() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(Thread.State.BLOCKED, edit.getState(), "the update waits for the work under the lock");
            Files.delete(tmp.resolve("sites").resolve("acme").resolve("site.yml"));
            return null;
        });
        edit.join(10_000);
        assertTrue(refused.get() instanceof IllegalArgumentException, "no such site");
        assertFalse(store.exists("acme"));
    }

    /**
     * As the application wires it: a site event from a peer reaches the store before the host index, so the next
     * request is answered from the peer's record.
     */
    @Test
    void theContextDeliversASiteEventToTheStoreBeforeTheHostIndex(@TempDir Path tmp) {
        StorageProperties props = new StorageProperties();
        props.setExternal(tmp);
        StorageLayout layout = StorageLayout.from(props);
        storeIn(tmp).save(site("acme", "acme.test"));
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.registerBean(StorageLayout.class, () -> layout);
            context.registerBean(YamlStore.class, () -> new YamlStore());
            context.registerBean(mx.quest.runway.platform.PlatformSettingsStore.class);
            context.registerBean(SiteResolver.class);
            context.registerBean(SiteStore.class);
            context.refresh();
            SiteResolver resolver = context.getBean(SiteResolver.class);
            assertEquals(SearchEngines.VISIBLE, resolver.resolve("acme.test").orElseThrow().searchEngines());
            storeIn(tmp).save(site("acme", "moved.test").withSearchEngines(SearchEngines.HIDDEN)); // the peer
            context.publishEvent(new SiteChangedEvent("acme", SiteChangedEvent.Kind.UPDATED));
            assertEquals(SearchEngines.HIDDEN, resolver.resolve("moved.test").orElseThrow().searchEngines());
            assertTrue(resolver.resolve("acme.test").isEmpty());
        }
    }

    @Test
    void anUnreadableSiteWhoseFolderIsRemovedByHandIsForgotten(@TempDir Path tmp) throws IOException {
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        Path folder = tmp.resolve("sites").resolve("acme");
        Files.writeString(folder.resolve("site.yml"), "id: [half written");
        store.evict("acme");
        store.findAll();
        assertEquals(java.util.Set.of("acme"), store.unreadable());
        Files.delete(folder.resolve("site.yml"));
        Files.delete(folder);
        store.findAll();
        assertEquals(java.util.Set.of(), store.unreadable());
    }

    /** A site whose file was unreadable for a moment answers again by itself, and the others are served meanwhile. */
    @Test
    void aSiteReadableAgainIsRoutedAgainWithoutAnEvent(@TempDir Path tmp) throws IOException {
        SiteStore store = storeIn(tmp);
        store.save(site("acme", "acme.test"));
        store.save(site("beta", "beta.test"));
        Path file = tmp.resolve("sites").resolve("acme").resolve("site.yml");
        String good = Files.readString(file);
        Files.writeString(file, "id: [half written");
        store.evict("acme");
        StorageProperties props = new StorageProperties();
        props.setExternal(tmp);
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE - 5);
        SiteResolver resolver = new SiteResolver(store, new mx.quest.runway.platform.PlatformSettingsStore(
                StorageLayout.from(props), new YamlStore()), clock::get);
        assertTrue(resolver.resolve("acme.test").isEmpty());
        assertEquals("beta", resolver.resolve("beta.test").orElseThrow().id());
        assertEquals(java.util.Set.of("acme"), store.unreadable());

        Files.writeString(file, good);
        assertTrue(resolver.resolve("acme.test").isEmpty(), "the index is not built again for every request");
        clock.addAndGet(SiteResolver.INCOMPLETE_FOR); // wraps around, as a monotonic clock may
        assertEquals("acme", resolver.resolve("acme.test").orElseThrow().id());
        assertEquals(java.util.Set.of(), store.unreadable());
    }
}
