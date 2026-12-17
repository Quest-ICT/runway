package mx.quest.runway.api.job;

import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import mx.quest.runway.api.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;

/**
 * Runs long operations as jobs.
 *
 * <h2>Lanes</h2>
 * <ul>
 *   <li><b>One FIFO lane per site.</b> Jobs on the same site run one after another, in the order accepted; jobs on
 *       different sites run side by side. A job waiting in its lane holds no thread.</li>
 *   <li><b>The platform lane, with barrier semantics,</b> for work that touches the whole server (plugin changes,
 *       restart). A platform job starts only when no site job is running, and while one is waiting or running no
 *       new site job starts. Platform jobs run one at a time.</li>
 * </ul>
 * The backup service's per-site lock stays underneath, as the guard against the console acting on the same site.
 *
 * <h2>Lifetime</h2>
 * Jobs run on virtual threads. At shutdown the scheduler stops accepting work and <b>waits for running jobs to
 * finish; it never interrupts one</b>. Jobs this node left queued or running when it last stopped are marked failed
 * with {@code job.interrupted} when it starts again: an operation cut by a crash must be checked, never assumed done.
 */
public class ApiJobScheduler {

    /** A job's body: returns the operation's report. */
    @FunctionalInterface
    public interface Work {
        Map<String, Object> run(String jobId) throws Exception;
    }

    /**
     * Re-admits a job's token when the job starts: a job can wait in its lane long after the call that queued it,
     * and a token revoked, expired or suspended in between (its issuer suspended, deleted, re-passworded or demoted)
     * must not still run it. Throws {@link ApiException} to refuse; the job then fails with that code.
     */
    public interface Admission {
        void admit(String tokenId);
    }

    /** Where a job runs: a site's lane, or the platform lane. */
    public record Lane(String siteId) {
        /** The platform lane (barrier). */
        public static final Lane PLATFORM = new Lane(null);

        /** A site's lane. */
        public static Lane site(String siteId) {
            return new Lane(java.util.Objects.requireNonNull(siteId, "siteId"));
        }

        boolean platform() {
            return siteId == null;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(ApiJobScheduler.class);
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The MDC key that marks a job's log lines for {@link JobLogCapture}. */
    public static final String MDC_KEY = "runway.job";

    private final ApiJobStore store;
    private final JobLogCapture capture;
    private final String owner;
    private volatile Admission admission = tokenId -> { };
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    private final Object lock = new Object();
    private final Map<String, Deque<Pending>> siteQueues = new HashMap<>();
    private final Set<String> runningSites = new HashSet<>();
    private final Deque<Pending> platformQueue = new ArrayDeque<>();
    private boolean platformRunning;
    private boolean accepting = true;
    private int running;

    private record Pending(ApiJob job, Lane lane, Work work) {
    }

    public ApiJobScheduler(ApiJobStore store, JobLogCapture capture) {
        this.store = store;
        this.capture = capture;
        this.owner = nodeName();
    }

    /** Sets the check a job's token passes when the job starts (the API wires the token verifier in). */
    public void setAdmission(Admission admission) {
        this.admission = java.util.Objects.requireNonNull(admission, "admission");
    }

    /**
     * Accepts a job and returns its queued record. The record is written before this returns, so a client that
     * polls at once finds it.
     *
     * @param operation the operation's name, such as {@code site.restore}
     * @param realm     {@code platform} or {@code site}
     * @param site      the site the job works on, or {@code null}
     * @param tokenId    the token that started it, or {@code null} for a person
     * @param permission the permission key a token needs to read the job
     * @param lane       where it runs
     * @throws ApiException {@code 503 job.shutting-down} while the server is stopping
     */
    public ApiJob submit(String operation, String realm, String site, String tokenId, String permission, Lane lane,
                         Work work) {
        ApiJob job = new ApiJob(newId(), operation, realm, site, ApiJob.QUEUED, now(), null, null, null, List.of(),
                null, tokenId, owner, permission);
        synchronized (lock) {
            if (!accepting) {
                throw new ApiException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "job.shutting-down",
                        "The server is stopping and accepts no new jobs. Retry after it is back.");
            }
            if (System.nanoTime() - lastPrune > TimeUnit.HOURS.toNanos(1)) {
                prune();
            }
            store.save(job);
            Pending pending = new Pending(job, lane, work);
            if (lane.platform()) {
                platformQueue.addLast(pending);
            } else {
                siteQueues.computeIfAbsent(lane.siteId(), k -> new ArrayDeque<>()).addLast(pending);
            }
            dispatch();
        }
        return job;
    }

    /** The jobs queued or running on this node, by id (for {@code 409 job.busy}). */
    public List<String> active() {
        synchronized (lock) {
            List<String> ids = new ArrayList<>();
            platformQueue.forEach(p -> ids.add(p.job().id()));
            siteQueues.values().forEach(q -> q.forEach(p -> ids.add(p.job().id())));
            store.all().stream().filter(j -> ApiJob.RUNNING.equals(j.state()) && owner.equals(j.owner()))
                    .forEach(j -> ids.add(j.id()));
            return ids;
        }
    }

    /** Starts whatever may start now. Called under {@link #lock}. */
    private void dispatch() {
        if (platformRunning) {
            return;
        }
        if (!platformQueue.isEmpty()) {
            if (runningSites.isEmpty()) {
                Pending next = platformQueue.removeFirst();
                platformRunning = true;
                start(next);
            }
            return; // the barrier: no new site job while a platform job waits
        }
        for (Map.Entry<String, Deque<Pending>> lane : siteQueues.entrySet()) {
            if (!lane.getValue().isEmpty() && !runningSites.contains(lane.getKey())) {
                runningSites.add(lane.getKey());
                start(lane.getValue().removeFirst());
            }
        }
        siteQueues.values().removeIf(Deque::isEmpty);
    }

    private void start(Pending pending) {
        running++;
        executor.execute(() -> run(pending));
    }

    private void run(Pending pending) {
        ApiJob job = pending.job().running(now());
        store.save(job);
        MDC.put(MDC_KEY, job.id());
        capture.begin(job.id());
        try {
            if (job.tokenId() != null) {
                admission.admit(job.tokenId());
            }
            Map<String, Object> report = pending.work().run(job.id());
            store.save(job.succeeded(now(), report, capture.end(job.id())));
        } catch (ApiException refused) {
            store.save(job.failed(now(), new ApiJob.JobError(refused.code(), refused.getMessage()),
                    capture.end(job.id())));
        } catch (mx.quest.runway.ops.OperationException refused) {
            // An operation's refusal reached only once the job ran (a lane wait can outlast a precondition).
            store.save(job.failed(now(), new ApiJob.JobError(refused.code(), refused.getMessage()),
                    capture.end(job.id())));
        } catch (Exception | Error unexpected) {
            log.error("job {} ({}) failed", job.id(), job.operation(), unexpected);
            store.save(job.failed(now(), new ApiJob.JobError("internal.error",
                    "The job failed on the server. The server log has the details."), capture.end(job.id())));
        } finally {
            MDC.remove(MDC_KEY);
            synchronized (lock) {
                running--;
                if (pending.lane().platform()) {
                    platformRunning = false;
                } else {
                    runningSites.remove(pending.lane().siteId());
                }
                dispatch();
                lock.notifyAll();
            }
        }
    }

    /** Marks the jobs this node left queued or running at its last stop as interrupted; prunes old records. */
    @EventListener(ContextRefreshedEvent.class)
    public void recover() {
        for (ApiJob job : store.all()) {
            if (!job.ended() && owner.equals(job.owner())) {
                store.save(job.failed(now(), new ApiJob.JobError("job.interrupted",
                        "The server stopped while this job was " + job.state() + ". Check the site's state before "
                                + "starting the operation again."), job.serverLog()));
            }
        }
        prune();
    }

    /**
     * Deletes records of jobs that ended more than 7 days ago. Run at startup and, at most once an hour, when a job
     * is submitted: the kernel schedules nothing by default.
     */
    public void prune() {
        lastPrune = System.nanoTime();
        store.prune(OffsetDateTime.now());
    }

    private volatile long lastPrune = System.nanoTime();

    /** Stops accepting jobs and waits for the running ones to finish. Never interrupts a job. */
    @PreDestroy
    public void shutdown() throws InterruptedException {
        synchronized (lock) {
            accepting = false;
            while (running > 0) {
                log.info("waiting for {} running admin API job(s) to finish before stopping", running);
                lock.wait(10_000);
            }
        }
        executor.shutdown();
    }

    private static String newId() {
        StringBuilder id = new StringBuilder("j_");
        for (int i = 0; i < 22; i++) {
            id.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return id.toString();
    }

    private static String now() {
        return OffsetDateTime.now().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    private static String nodeName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "node";
        }
    }
}
