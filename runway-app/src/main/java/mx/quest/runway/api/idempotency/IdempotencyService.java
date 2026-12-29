package mx.quest.runway.api.idempotency;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.job.ApiJob;
import mx.quest.runway.api.job.ApiJobStore;
import mx.quest.runway.api.job.JobView;
import mx.quest.runway.storage.AtomicFiles;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.Yaml;
import mx.quest.runway.storage.YamlStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code Idempotency-Key} for the admin API's {@code POST}s. A {@code POST} that creates or changes something runs through
 * here; the few that do not are listed for clients in {@code docs/API-STABILITY.md}.
 *
 * <ul>
 *   <li><b>Scope:</b> (token id, method, path, key). Two tokens never share a key's record.</li>
 *   <li><b>Reserved before the operation runs,</b> by creating the record file exclusively, so two copies of the same
 *       request arriving together run once: the second sees the reservation.</li>
 *   <li><b>Replay:</b> a retry with the same key and the same request returns the original answer. For a job, that
 *       is the job as it is now (even if it failed); running the operation again needs a new key.</li>
 *   <li><b>Mismatch:</b> the same key with a different request is {@code 409 idempotency.mismatch}. A secret
 *       (any field whose name contains {@code password} or {@code secret}) is not part of the comparison: the record
 *       on disk must never hold a fast digest of a password, which would be cheap to guess offline. A retry that
 *       changes only a secret is therefore answered with the first answer.</li>
 *   <li><b>In flight:</b> a retry while a synchronous call with the key is still running is
 *       {@code 409 idempotency.in-flight}; retry it after a moment.</li>
 *   <li><b>Server faults are not kept:</b> when the operation fails with a {@code 5xx}, the reservation is released,
 *       so a retry with the same key runs again. Refusals ({@code 4xx}) are kept like successes, except two kinds
 *       that a retry may get past: a forbidden call ({@code auth.*}), and a refusal about an upload
 *       ({@link #notStored}).</li>
 *   <li><b>A token holds at most {@link #MAX_PER_TOKEN} records.</b> Past that, a new key is
 *       {@code 429 idempotency.too-many-keys} with {@code Retry-After}; keys it already used still replay, and calls
 *       without a key are not limited.</li>
 *   <li>Records live in {@code external/api-idempotency/} for {@link #RETENTION}. A key's use starts a sweep of the
 *       expired ones at most once an hour, on a thread of its own (the kernel schedules nothing by default).</li>
 * </ul>
 */
@Component
public class IdempotencyService {

    /** The header. */
    public static final String HEADER = "Idempotency-Key";

    /** How long a record is kept. */
    public static final Duration RETENTION = Duration.ofDays(7);

    /** The most records one token may hold: over 6,000 keyed calls a day, every day. */
    public static final int MAX_PER_TOKEN = 50_000;

    /** The allowed shape of a key. */
    public static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:-]{8,128}");

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /** A stored record. */
    public record Entry(String requestHash, String createdAt, String state, Integer status, String body,
                        String jobId) {
        static final String RESERVED = "reserved";
        static final String DONE = "done";
    }

    private final Path directory;
    private final YamlStore yaml;
    private final ApiJobStore jobs;
    private final IdempotencyTally tally;
    private final Executor background;
    private final AtomicLong lastPrune = new AtomicLong(System.nanoTime() - TimeUnit.HOURS.toNanos(2));
    private final AtomicBoolean pruning = new AtomicBoolean();

    @Autowired
    public IdempotencyService(StorageLayout layout, YamlStore yaml, ApiJobStore jobs) {
        this(layout, yaml, jobs, MAX_PER_TOKEN, Clock.systemUTC(),
                sweep -> Thread.ofVirtual().name("idempotency-sweep").start(sweep));
    }

    /** For tests: another cap, clock, and thread for the sweep. */
    IdempotencyService(StorageLayout layout, YamlStore yaml, ApiJobStore jobs, int maxPerToken, Clock clock,
                       Executor background) {
        this.directory = layout.external().resolve("api-idempotency");
        this.yaml = yaml;
        this.jobs = jobs;
        this.tally = new IdempotencyTally(directory.resolve("tally"), maxPerToken, clock);
        this.background = background;
    }

    /**
     * Runs {@code operation} at most once for this key, or replays its answer.
     *
     * @param tokenId   the calling token's id
     * @param method    the HTTP method
     * @param path      the request path
     * @param key       the {@code Idempotency-Key} header, or {@code null} to run without one
     * @param request   the parsed request (body and parameters), whose JSON identifies "the same request"
     * @param operation the call; a job's answer is {@code 202} with the {@link JobView} as body
     */
    public ResponseEntity<?> run(String tokenId, String method, String path, String key, Object request,
                                 Supplier<ResponseEntity<?>> operation) {
        if (key == null) {
            return operation.get();
        }
        if (!KEY.matcher(key).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "idempotency.invalid-key",
                    "An Idempotency-Key is 8 to 128 letters, digits, '.', '_', ':' or '-'; a random UUID is ideal.",
                    HEADER, java.util.Map.of());
        }
        pruneIfDue();
        Path file = directory.resolve(sha256(tokenId + "|" + method + "|" + path + "|" + key) + ".yml");
        String requestHash = sha256(JSON.writeValueAsString(withoutSecrets(JSON.valueToTree(request))));
        Optional<Entry> existing = reserve(file, requestHash, tokenId);
        if (existing.isPresent()) {
            return replay(existing.get(), requestHash);
        }
        ResponseEntity<?> answer;
        try {
            try {
                answer = operation.get();
            } catch (mx.quest.runway.ops.OperationException refused) {
                throw ApiException.from(refused);   // an operation's refusal is stored like the API's own
            }
        } catch (NotStored passing) {
            release(file); // a refusal about a state that changes (an upload not complete yet): retry can succeed
            throw passing;
        } catch (ApiException refused) {
            if (refused.status().is5xxServerError() || refused.code().startsWith("auth.")) {
                release(file); // a fault, or a caller without the permission: nothing ran, so nothing to replay
            } else {
                tally.add(tokenId);
                write(file, new Entry(requestHash, now(), Entry.DONE, refused.status().value(),
                        JSON.writeValueAsString(refused.toProblem(path)), null));
            }
            throw refused;
        } catch (RuntimeException | Error fault) {
            release(file); // an Error too (no memory left): a reservation nobody ends would refuse every retry
            throw fault;
        }
        tally.add(tokenId);
        String jobId = answer.getBody() instanceof JobView job ? job.id() : null;
        write(file, new Entry(requestHash, now(), Entry.DONE, answer.getStatusCode().value(),
                jobId == null ? JSON.writeValueAsString(answer.getBody()) : null, jobId));
        return answer;
    }

    /**
     * Marks a refusal raised inside {@link #run}'s operation as one about state that can change before a retry (an
     * upload not found or not complete yet): it is answered, but not kept under the key, so the same key retried once
     * the state has changed runs the operation instead of replaying the refusal. What is thrown is an
     * {@link ApiException} with the refusal's own status, code and detail, so it is answered the same with a key,
     * without one, and outside {@link #run}.
     */
    public static RuntimeException notStored(ApiException refusal) {
        return new NotStored(refusal);
    }

    /** Runs {@code lookup} inside {@link #run}'s operation, its refusals {@linkplain #notStored not stored}. */
    public static <T> T notStored(java.util.function.Supplier<T> lookup) {
        try {
            return lookup.get();
        } catch (ApiException refusal) {
            throw new NotStored(refusal);
        }
    }

    private static final class NotStored extends ApiException {

        NotStored(ApiException refusal) {
            super(refusal.status(), refusal.code(), refusal.getMessage(), refusal.field(), refusal.extra());
            if (refusal.retryAfterSeconds() > 0) {
                withRetryAfter(Duration.ofSeconds(refusal.retryAfterSeconds()));
            }
            initCause(refusal);
        }
    }

    private Optional<Entry> reserve(Path file, String requestHash, String tokenId) {
        if (!Files.exists(file)) {
            tally.full(tokenId).ifPresent(wait -> {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "idempotency.too-many-keys", "This token has used "
                        + "as many Idempotency-Keys as the server keeps for one token (each is kept for "
                        + RETENTION.toDays() + " days). Wait for the oldest to expire (Retry-After), or send the "
                        + "call without a key.", HEADER, java.util.Map.of()).withRetryAfter(wait);
            });
        }
        try {
            Files.createDirectories(directory);
            Files.createFile(file);
        } catch (FileAlreadyExistsException taken) {
            return Optional.of(read(file).orElse(new Entry(null, null, Entry.RESERVED, null, null, null)));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot reserve an idempotency record", e);
        }
        write(file, new Entry(requestHash, now(), Entry.RESERVED, null, null, null));
        return Optional.empty();
    }

    private ResponseEntity<?> replay(Entry entry, String requestHash) {
        if (entry.requestHash() != null && !entry.requestHash().equals(requestHash)) {
            throw new ApiException(HttpStatus.CONFLICT, "idempotency.mismatch",
                    "This Idempotency-Key was used with a different request. Use a new key for a new request.");
        }
        if (!Entry.DONE.equals(entry.state())) {
            throw new ApiException(HttpStatus.CONFLICT, "idempotency.in-flight",
                    "A request with this Idempotency-Key is still running. Retry it in a moment.");
        }
        if (entry.jobId() != null) {
            ApiJob job = jobs.find(entry.jobId()).orElseThrow(() -> new ApiException(HttpStatus.GONE,
                    "idempotency.expired", "The job this key started is no longer kept. Use a new key."));
            return ResponseEntity.status(HttpStatus.ACCEPTED).header("Location", jobLocation(job))
                    .header("Idempotent-Replayed", "true").body(JobView.of(job));
        }
        MediaType type = entry.status() != null && entry.status() >= 400
                ? MediaType.parseMediaType(mx.quest.runway.api.ApiProblem.MEDIA_TYPE) : MediaType.APPLICATION_JSON;
        return ResponseEntity.status(entry.status() == null ? 200 : entry.status()).contentType(type)
                .header("Idempotent-Replayed", "true")
                .body(entry.body() == null ? "" : entry.body());
    }

    /** The jobs path a job is read on. */
    public static String jobLocation(ApiJob job) {
        return ("site".equals(job.realm()) ? mx.quest.runway.api.ApiPaths.SITES + "/" + job.site()
                : mx.quest.runway.api.ApiPaths.APP) + "/jobs/" + job.id();
    }

    /** Starts {@link #prune} off this thread when the last one was over an hour ago; one caller wins. */
    private void pruneIfDue() {
        long last = lastPrune.get();
        long now = System.nanoTime();
        if (now - last > TimeUnit.HOURS.toNanos(1) && lastPrune.compareAndSet(last, now)) {
            background.execute(this::prune);
        }
    }

    /**
     * Deletes records older than {@link #RETENTION}, by the time their file was last written, so none is opened. One
     * sweep at a time on this node; another node sweeping the same folder does no harm (a file already gone is
     * skipped). Also removes what a write cut short by a crash left behind.
     */
    public void prune() {
        if (!Files.isDirectory(directory) || !pruning.compareAndSet(false, true)) {
            return;
        }
        Instant cutoff = Instant.now().minus(RETENTION);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.{yml,tmp}")) {
            for (Path file : stream) {
                try {
                    if (Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) {
                        Files.deleteIfExists(file);
                    }
                } catch (NoSuchFileException gone) {
                    log.debug("already gone: {}", file);
                }
            }
            tally.prune();
        } catch (IOException | RuntimeException e) {
            log.warn("cannot prune idempotency records: {}", e.toString());
        } finally {
            pruning.set(false);
        }
    }

    private Optional<Entry> read(Path file) {
        try {
            return yaml.read(file, Entry.class);
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** Only the call that reserved {@code file} writes it, so it needs no per-file lock (and leaves none behind). */
    private void write(Path file, Entry entry) {
        try {
            AtomicFiles.write(file, out -> Yaml.write(out, entry));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write an idempotency record", e);
        }
    }

    private void release(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("cannot release an idempotency record: {}", e.toString());
        }
    }

    private static String now() {
        return OffsetDateTime.now().toString();
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * {@code node} with the value of every field whose name contains {@code password} or {@code secret} (any case,
     * any depth) replaced by a constant, so the request's fingerprint is not derived from a secret.
     */
    static tools.jackson.databind.JsonNode withoutSecrets(tools.jackson.databind.JsonNode node) {
        if (node instanceof tools.jackson.databind.node.ObjectNode object) {
            for (String name : new java.util.ArrayList<>(object.propertyNames())) {
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("password") || lower.contains("secret")) {
                    object.put(name, "***");
                } else {
                    withoutSecrets(object.get(name));
                }
            }
        } else if (node != null && node.isArray()) {
            node.forEach(IdempotencyService::withoutSecrets);
        }
        return node;
    }
}
