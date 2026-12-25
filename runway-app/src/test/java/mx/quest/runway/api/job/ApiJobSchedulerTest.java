package mx.quest.runway.api.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

/** Job lanes, the platform barrier, reports, failures, log capture and crash recovery. */
class ApiJobSchedulerTest {

    @TempDir
    Path tmp;

    private ApiJobStore store;
    private ApiJobScheduler scheduler;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(tmp);
        store = new ApiJobStore(StorageLayout.from(props), new YamlStore());
        scheduler = new ApiJobScheduler(store, new JobLogCapture());
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        scheduler.shutdown();
    }

    @Test
    void aJobRunsAndItsReportIsStored() throws Exception {
        ApiJob queued = submit("s1", id -> Map.of("restored", true));
        assertThat(queued.state()).isEqualTo(ApiJob.QUEUED);
        assertThat(queued.id()).matches("j_[A-Za-z0-9]{22}");
        ApiJob done = awaitEnd(queued.id());
        assertThat(done.state()).isEqualTo(ApiJob.SUCCEEDED);
        assertThat(done.report()).containsEntry("restored", true);
        assertThat(done.startedAt()).isNotNull();
        assertThat(done.endedAt()).isNotNull();
    }

    @Test
    void aJobWhoseTokenNoLongerPassesFailsWithoutRunning() throws Exception {
        java.util.concurrent.atomic.AtomicInteger ran = new java.util.concurrent.atomic.AtomicInteger();
        scheduler.setAdmission(tokenId -> {
            if (tokenId.equals("revoked")) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "auth.invalid-token", "no longer valid");
            }
        });
        ApiJob refused = scheduler.submit("site.restore", "platform", "s1", "revoked", "RESTORE_SITES",
                ApiJobScheduler.Lane.site("s1"), id -> Map.of("ran", ran.incrementAndGet()));
        ApiJob admitted = scheduler.submit("site.restore", "platform", "s2", "valid", "RESTORE_SITES",
                ApiJobScheduler.Lane.site("s2"), id -> Map.of("ran", ran.incrementAndGet()));
        assertThat(awaitEnd(refused.id()).error()).isEqualTo(new ApiJob.JobError("auth.invalid-token",
                "no longer valid"));
        assertThat(awaitEnd(admitted.id()).state()).as("positive control").isEqualTo(ApiJob.SUCCEEDED);
        assertThat(ran.get()).as("only the admitted job's work ran").isEqualTo(1);
    }

    @Test
    void aRefusalBecomesTheJobsErrorAndAFaultHidesItsMessage() throws Exception {
        ApiJob refused = submit("s1", id -> {
            throw new ApiException(HttpStatus.CONFLICT, "backup.site-mismatch", "The archive is another site's.");
        });
        ApiJob broken = submit("s2", id -> {
            throw new IllegalStateException("secret path /opt/x");
        });
        assertThat(awaitEnd(refused.id()).error()).isEqualTo(
                new ApiJob.JobError("backup.site-mismatch", "The archive is another site's."));
        ApiJob failed = awaitEnd(broken.id());
        assertThat(failed.error().code()).isEqualTo("internal.error");
        assertThat(failed.error().detail()).doesNotContain("/opt/x");
    }

    @Test
    void jobsOnOneSiteRunInOrderAndOtherSitesRunAlongside() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch otherRan = new CountDownLatch(1);
        ApiJob first = submit("s1", id -> {
            release.await(10, TimeUnit.SECONDS);
            return Map.of();
        });
        ApiJob second = submit("s1", id -> Map.of());
        submit("s2", id -> {
            otherRan.countDown();
            return Map.of();
        });
        assertThat(otherRan.await(5, TimeUnit.SECONDS)).as("another site's lane is free").isTrue();
        Thread.sleep(100);
        assertThat(store.find(second.id()).orElseThrow().state()).as("waits behind the first, in its lane")
                .isEqualTo(ApiJob.QUEUED);
        release.countDown();
        assertThat(awaitEnd(first.id()).state()).isEqualTo(ApiJob.SUCCEEDED);
        assertThat(awaitEnd(second.id()).state()).isEqualTo(ApiJob.SUCCEEDED);
    }

    @Test
    void aPlatformJobWaitsForRunningSiteJobsAndHoldsNewOnesBack() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ApiJob site = submit("s1", id -> {
            release.await(10, TimeUnit.SECONDS);
            return Map.of();
        });
        awaitState(site.id(), ApiJob.RUNNING);
        ApiJob platform = scheduler.submit("plugin.install", "platform", null, null, "MANAGE_PLUGINS",
                ApiJobScheduler.Lane.PLATFORM, id -> Map.of());
        ApiJob later = submit("s2", id -> Map.of());
        Thread.sleep(150);
        assertThat(store.find(platform.id()).orElseThrow().state()).isEqualTo(ApiJob.QUEUED);
        assertThat(store.find(later.id()).orElseThrow().state())
                .as("a new site job waits behind the platform job").isEqualTo(ApiJob.QUEUED);
        assertThat(scheduler.active()).contains(platform.id(), later.id());
        release.countDown();
        ApiJob platformDone = awaitEnd(platform.id());
        ApiJob laterDone = awaitEnd(later.id());
        assertThat(laterDone.startedAt()).isGreaterThanOrEqualTo(platformDone.endedAt());
    }

    @Test
    void anAcceptedRestartLetsRunningAndEarlierPlatformJobsFinishAndStartsNothingElse() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> ran = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        ApiJob backup = submit("s1", id -> {
            running.countDown();
            release.await();
            ran.add("backup");
            return Map.of();
        });
        running.await();
        ApiJob waiting = submit("s1", id -> Map.of("ran", ran.add("waiting")));
        ApiJob install = scheduler.submit("plugin.install", "platform", null, null, "MANAGE_PLUGINS",
                ApiJobScheduler.Lane.PLATFORM, id -> Map.of("ran", ran.add("install")));
        ApiJob behind = submit("s2", id -> Map.of("ran", ran.add("behind")));
        java.util.concurrent.CompletableFuture<Thread> worker = new java.util.concurrent.CompletableFuture<>();
        ApiJob restart = scheduler.submitRestart("platform.restart", null, "RESTART", id -> {
            worker.complete(Thread.currentThread());
            return Map.of("ran", ran.add("restart"));
        });

        for (Runnable late : List.<Runnable>of(() -> submit("s3", id -> Map.of()),
                () -> scheduler.submitRestart("platform.restart", null, "RESTART", id -> Map.of()))) {
            assertThatThrownBy(late::run).isInstanceOfSatisfying(ApiException.class, refused -> {
                assertThat(refused.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(refused.code()).isEqualTo("job.shutting-down");
            });
        }
        release.countDown();
        // Once the restart's thread is done, whatever it was going to start next is running; and stopping waits for
        // what runs. So when both are over, every job that was ever going to start has ended.
        worker.get().join();
        scheduler.shutdown();
        assertThat(store.find(restart.id()).orElseThrow().state()).isEqualTo(ApiJob.SUCCEEDED);
        assertThat(ran).containsExactly("backup", "install", "restart");
        assertThat(store.find(backup.id()).orElseThrow().state()).isEqualTo(ApiJob.SUCCEEDED);
        assertThat(store.find(install.id()).orElseThrow().state()).isEqualTo(ApiJob.SUCCEEDED);
        assertThat(store.find(waiting.id()).orElseThrow().state()).isEqualTo(ApiJob.QUEUED);
        assertThat(store.find(behind.id()).orElseThrow().state()).isEqualTo(ApiJob.QUEUED);

        // The next start: they ended without running, and the record says so.
        new ApiJobScheduler(store, new JobLogCapture()).recover();
        for (ApiJob left : List.of(waiting, behind)) {
            ApiJob.JobError error = store.find(left.id()).orElseThrow().error();
            assertThat(error.code()).isEqualTo("job.interrupted");
            assertThat(error.detail()).contains("before this job started");
        }
    }

    @Test
    void aRestartThatFailsGivesTheQueuesBack() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        submit("s1", id -> {
            running.countDown();
            release.await();
            return Map.of();
        });
        running.await();
        ApiJob waiting = submit("s1", id -> Map.of());
        ApiJob restart = scheduler.submitRestart("platform.restart", null, "RESTART", id -> {
            throw new ApiException(HttpStatus.FORBIDDEN, "auth.forbidden", "No longer.");
        });
        release.countDown();
        assertThat(awaitEnd(restart.id()).state()).isEqualTo(ApiJob.FAILED);
        assertThat(awaitEnd(waiting.id()).state()).as("no restart after all").isEqualTo(ApiJob.SUCCEEDED);
        assertThat(awaitEnd(submit("s2", id -> Map.of()).id()).state()).isEqualTo(ApiJob.SUCCEEDED);
    }

    @Test
    void aStopFinishesWhatRunsAndStartsNothingThatWaits() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ApiJob first = submit("s1", id -> {
            running.countDown();
            release.await();
            return Map.of();
        });
        running.await();
        ApiJob waiting = submit("s1", id -> Map.of());
        ApiJob platform = scheduler.submit("plugin.install", "platform", null, null, "MANAGE_PLUGINS",
                ApiJobScheduler.Lane.PLATFORM, id -> Map.of());
        Thread stop = Thread.ofPlatform().start(() -> {
            try {
                scheduler.shutdown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        // The stop holds the lock until it waits for the running job: once it waits, it has stopped accepting.
        while (stop.getState() != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait();
        }
        release.countDown();
        stop.join();
        assertThat(store.find(first.id()).orElseThrow().state()).isEqualTo(ApiJob.SUCCEEDED);
        assertThat(store.find(waiting.id()).orElseThrow().state()).isEqualTo(ApiJob.QUEUED);
        assertThat(store.find(platform.id()).orElseThrow().state()).isEqualTo(ApiJob.QUEUED);
    }

    @Test
    void kernelLogLinesOfTheJobThreadAreCapturedAndPluginLinesAreNot() throws Exception {
        ApiJob job = submit("s1", id -> {
            LoggerFactory.getLogger("mx.quest.runway.backup.BackupService").info("restoring {}", "s1");
            LoggerFactory.getLogger("mx.quest.blog.BlogPlugin").info("plugin text that may hold anything");
            return Map.of();
        });
        List<String> lines = awaitEnd(job.id()).serverLog();
        assertThat(lines).anySatisfy(line -> assertThat(line).contains("BackupService - restoring s1"));
        assertThat(lines).noneSatisfy(line -> assertThat(line).contains("plugin text"));
    }

    @Test
    void jobsLeftUnfinishedByTheLastRunAreMarkedInterrupted() {
        ApiJob orphan = new ApiJob("j_AAAAAAAAAAAAAAAAAAAAAA", "site.restore", "platform", "s1", ApiJob.RUNNING,
                "2026-12-17T10:00:00-06:00", "2026-12-17T10:00:01-06:00", null, null, List.of(), null, "t1",
                hostName(), "RESTORE_SITES");
        store.save(orphan);
        scheduler.recover();
        ApiJob after = store.find(orphan.id()).orElseThrow();
        assertThat(after.state()).isEqualTo(ApiJob.FAILED);
        assertThat(after.error().code()).isEqualTo("job.interrupted");
    }

    /** A full disk keeps the record from saying the job ended; what waits for the job must not wait for ever. */
    @Test
    void aJobWhoseEndCannotBeWrittenIsNotPending() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean full = new java.util.concurrent.atomic.AtomicBoolean();
        StorageProperties props = new StorageProperties();
        props.setExternal(tmp);
        ApiJobStore filling = new ApiJobStore(StorageLayout.from(props), new YamlStore()) {
            @Override
            public void save(ApiJob job) {
                if (full.get()) {
                    throw new java.io.UncheckedIOException(new java.io.IOException("No space left on device"));
                }
                super.save(job);
            }
        };
        ApiJobScheduler onFullDisk = new ApiJobScheduler(filling, new JobLogCapture());
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        ApiJob job = onFullDisk.submit("plugin.install", "platform", null, null, "NONE",
                ApiJobScheduler.Lane.PLATFORM, id -> {
                    go.await();
                    return Map.of();
                });
        ApiJob waiting = onFullDisk.submit("plugin.install", "platform", null, null, "NONE",
                ApiJobScheduler.Lane.PLATFORM, id -> Map.of());
        assertThat(onFullDisk.pending(job.id())).as("running").isTrue();
        assertThat(onFullDisk.pending(waiting.id())).as("queued").isTrue();
        full.set(true);
        go.countDown();
        onFullDisk.shutdown(); // waits for what runs
        assertThat(store.find(job.id()).orElseThrow().ended()).as("the record never learnt it").isFalse();
        assertThat(onFullDisk.pending(job.id())).isFalse();
    }

    @Test
    void anotherNodesJobIsPendingAsItsRecordSays() {
        for (String state : List.of(ApiJob.QUEUED, ApiJob.RUNNING, ApiJob.SUCCEEDED)) {
            ApiJob other = new ApiJob("j_CCCCCCCCCCCCCCCCCCCCCC", "plugin.install", "platform", null, state,
                    "2026-12-17T10:00:00-06:00", null, null, null, List.of(), null, "t1", "another-node", "NONE");
            store.save(other);
            assertThat(scheduler.pending(other.id())).as(state).isEqualTo(!ApiJob.SUCCEEDED.equals(state));
        }
    }

    @Test
    void endedJobsArePrunedAfterSevenDays() {
        ApiJob old = new ApiJob("j_BBBBBBBBBBBBBBBBBBBBBB", "site.backup", "site", "s1", ApiJob.SUCCEEDED,
                "2026-01-01T10:00:00-06:00", "2026-01-01T10:00:01-06:00", "2026-01-01T10:00:02-06:00", Map.of(),
                List.of(), null, "t1", "elsewhere", "MANAGE_BACKUPS");
        store.save(old);
        scheduler.prune();
        assertThat(store.find(old.id())).isEmpty();
    }

    private ApiJob submit(String site, ApiJobScheduler.Work work) {
        return scheduler.submit("site.restore", "platform", site, "t1", "RESTORE_SITES",
                ApiJobScheduler.Lane.site(site), work);
    }

    private ApiJob awaitEnd(String id) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            ApiJob job = store.find(id).orElseThrow();
            if (job.ended()) {
                return job;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("job " + id + " did not end");
    }

    private void awaitState(String id, String state) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline && !state.equals(store.find(id).orElseThrow().state())) {
            Thread.sleep(10);
        }
    }

    private static String hostName() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "node";
        }
    }
}
