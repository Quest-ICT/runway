package mx.quest.runway.api.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.job.ApiJob;
import mx.quest.runway.api.job.ApiJobStore;
import mx.quest.runway.api.job.JobView;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Idempotency-Key: run once, replay, mismatch, in flight, refusals kept and faults released. */
class IdempotencyServiceTest {

    @TempDir
    Path tmp;

    private IdempotencyService service;
    private StorageLayout layout;
    private ApiJobStore jobs;
    private final AtomicInteger runs = new AtomicInteger();

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(tmp);
        layout = StorageLayout.from(props);
        jobs = new ApiJobStore(layout, new YamlStore());
        service = new IdempotencyService(layout, new YamlStore(), jobs);
    }

    @Test
    void theSameKeyAndRequestRunsOnceAndReplaysTheAnswer() {
        ResponseEntity<?> first = run("key-00000001", Map.of("a", 1), () -> ResponseEntity.status(201).body(
                Map.of("id", "x")));
        ResponseEntity<?> second = run("key-00000001", Map.of("a", 1), () -> ResponseEntity.ok(Map.of("id", "y")));
        assertThat(runs.get()).isEqualTo(1);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(second.getStatusCode().value()).isEqualTo(201);
        assertThat(second.getBody()).isEqualTo("{\"id\":\"x\"}");
        assertThat(second.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
    }

    @Test
    void aJobIsReplayedAsItIsNow() {
        ApiJob queued = new ApiJob("j_CCCCCCCCCCCCCCCCCCCCCC", "site.restore", "platform", "s1", ApiJob.QUEUED,
                "2026-12-17T10:00:00-06:00", null, null, null, List.of(), null, "t1", "n", "RESTORE_SITES");
        jobs.save(queued);
        run("key-00000002", Map.of(), () -> ResponseEntity.status(HttpStatus.ACCEPTED).body(JobView.of(queued)));
        jobs.save(new ApiJob(queued.id(), queued.operation(), "platform", "s1", ApiJob.SUCCEEDED, queued.queuedAt(),
                "2026-12-17T10:00:01-06:00", "2026-12-17T10:00:02-06:00", Map.of("ok", true), List.of(), null, "t1",
                "n", "RESTORE_SITES"));
        ResponseEntity<?> replay = run("key-00000002", Map.of(), () -> ResponseEntity.ok("must not run"));
        assertThat(replay.getStatusCode().value()).isEqualTo(202);
        assertThat(((JobView) replay.getBody()).state()).isEqualTo(ApiJob.SUCCEEDED);
        assertThat(replay.getHeaders().getFirst("Location")).isEqualTo("/__api/v1/app/jobs/" + queued.id());
    }

    @Test
    void theSameKeyWithAnotherRequestIsAMismatch() {
        run("key-00000003", Map.of("a", 1), () -> ResponseEntity.ok(Map.of()));
        assertThatThrownBy(() -> run("key-00000003", Map.of("a", 2), () -> ResponseEntity.ok(Map.of())))
                .isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("code", "idempotency.mismatch");
    }

    @Test
    void aRetryWhileTheFirstStillRunsIsInFlight() {
        assertThatThrownBy(() -> run("key-00000004", Map.of(), () -> run("key-00000004", Map.of(),
                () -> ResponseEntity.ok(Map.of()))))
                .isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("code", "idempotency.in-flight");
    }

    @Test
    void aRefusalIsKeptButAServerFaultIsReleased() {
        assertThatThrownBy(() -> run("key-00000005", Map.of(), () -> {
            throw new ApiException(HttpStatus.CONFLICT, "x.conflict", "No.");
        })).isInstanceOf(ApiException.class);
        ResponseEntity<?> kept = run("key-00000005", Map.of(), () -> ResponseEntity.ok(Map.of()));
        assertThat(kept.getStatusCode().value()).as("the refusal is replayed").isEqualTo(409);
        assertThatThrownBy(() -> run("key-00000008", Map.of(), () -> {
            throw new mx.quest.runway.ops.OperationException(mx.quest.runway.ops.OperationException.Kind.CONFLICT,
                    "x.conflict", "No.");
        })).isInstanceOf(ApiException.class);
        assertThat(run("key-00000008", Map.of(), () -> ResponseEntity.ok(Map.of())).getBody().toString())
                .as("an operation's refusal too").contains("x.conflict");

        assertThatThrownBy(() -> run("key-00000006", Map.of(), () -> {
            throw new IllegalStateException("disk");
        })).isInstanceOf(IllegalStateException.class);
        ResponseEntity<?> again = run("key-00000006", Map.of(), () -> ResponseEntity.ok(Map.of("ran", true)));
        assertThat(again.getStatusCode().value()).as("a fault does not stick to the key").isEqualTo(200);

        // A refusal about state that changes (an upload not complete yet) is answered but not kept.
        assertThatThrownBy(() -> run("key-00000007", Map.of(), () -> IdempotencyService.notStored(() -> {
            throw new ApiException(HttpStatus.CONFLICT, "upload.not-complete", "Not yet.");
        }))).isInstanceOf(ApiException.class).hasMessageContaining("Not yet");
        ResponseEntity<?> later = run("key-00000007", Map.of(), () -> ResponseEntity.ok(Map.of("ran", true)));
        assertThat(later.getStatusCode().value()).as("the retry runs once the upload is complete").isEqualTo(200);
    }

    @Test
    void keysAreScopedToTheTokenAndMalformedKeysRefused() {
        run("key-00000007", Map.of(), () -> ResponseEntity.ok(Map.of()));
        service.run("other-token", "POST", "/p", "key-00000007", Map.of(), () -> {
            runs.incrementAndGet();
            return ResponseEntity.ok(Map.of());
        });
        assertThat(runs.get()).as("another token's same key is its own").isEqualTo(2);
        assertThatThrownBy(() -> run("short", Map.of(), () -> ResponseEntity.ok(Map.of())))
                .hasFieldOrPropertyWithValue("code", "idempotency.invalid-key");
    }

    @Test
    void aRefusalAboutAnUploadIsTheSameRefusalWithoutAKeyAndOutsideAnyRun() {
        ApiException notComplete = new ApiException(HttpStatus.CONFLICT, "upload.not-complete", "Not yet.", "upload",
                Map.of("k", 1));
        assertThatThrownBy(() -> run(null, Map.of(), () -> IdempotencyService.notStored(() -> {
            throw notComplete;
        }))).isInstanceOfSatisfying(ApiException.class, refused -> {
            assertThat(refused.status()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(refused.code()).isEqualTo("upload.not-complete");
            assertThat(refused.getMessage()).isEqualTo("Not yet.");
            assertThat(refused.field()).isEqualTo("upload");
            assertThat(refused.extra()).containsEntry("k", 1);
        });
        // Whatever the call site, the advice finds its ApiException handler, never the one for a server fault.
        assertThat(IdempotencyService.notStored(notComplete)).isInstanceOf(ApiException.class);
    }

    @Test
    void aForbiddenCallLeavesNoRecordAndRunsAgain() throws Exception {
        for (String code : List.of("auth.forbidden", "auth.wrong-realm")) {
            String key = "key-" + code;
            assertThatThrownBy(() -> run(key, Map.of(), () -> {
                throw new mx.quest.runway.ops.OperationException(
                        mx.quest.runway.ops.OperationException.Kind.FORBIDDEN, code, "No.");
            })).isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("code", code);
            assertThat(records()).as("no file for " + code).isZero();
            assertThat(run(key, Map.of(), () -> ResponseEntity.ok(Map.of())).getStatusCode().value())
                    .as("the permission may have been granted since").isEqualTo(200);
            Files.walk(tmp).filter(f -> f.toString().endsWith(".yml")).forEach(f -> f.toFile().delete());
        }
    }

    @Test
    void aTokenHoldsAtMostItsShareOfRecordsUntilTheOldestExpire() {
        TestClock clock = new TestClock("2026-12-01T12:00:00Z");
        service = new IdempotencyService(layout, new YamlStore(), jobs, 3, clock, Runnable::run);
        run("key-cap-0001", Map.of(), () -> ResponseEntity.ok(Map.of("n", 1)));
        run("key-cap-0002", Map.of(), () -> ResponseEntity.ok(Map.of("n", 2)));
        clock.now = java.time.Instant.parse("2026-12-03T12:00:00Z");
        assertThatThrownBy(() -> run("key-cap-0003", Map.of(), () -> {
            throw new ApiException(HttpStatus.CONFLICT, "x.conflict", "No.");
        })).hasFieldOrPropertyWithValue("code", "x.conflict"); // a kept refusal counts

        runs.set(0);
        assertThatThrownBy(() -> run("key-cap-0004", Map.of(), () -> ResponseEntity.ok(Map.of())))
                .isInstanceOfSatisfying(ApiException.class, refused -> {
                    assertThat(refused.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                    assertThat(refused.code()).isEqualTo("idempotency.too-many-keys");
                    // the records of the 1st are all gone by the start of the 9th
                    assertThat(refused.retryAfterSeconds()).isEqualTo(Duration.ofHours(5 * 24 + 12).toSeconds());
                });
        assertThat(runs.get()).as("refused before the operation").isZero();
        assertThat(run("key-cap-0001", Map.of(), () -> ResponseEntity.ok("no")).getBody())
                .as("a key already used still replays").isEqualTo("{\"n\":1}");
        assertThat(run(null, Map.of(), () -> ResponseEntity.ok("ran")).getBody()).as("no key, no limit")
                .isEqualTo("ran");
        assertThat(service.run("other", "POST", "/p", "key-cap-0004", Map.of(), () -> ResponseEntity.ok("ran"))
                .getBody()).as("another token has its own share").isEqualTo("ran");

        // A restart, or another node on the same folder, counts the same records.
        service = new IdempotencyService(layout, new YamlStore(), jobs, 3, clock, Runnable::run);
        assertThatThrownBy(() -> run("key-cap-0004", Map.of(), () -> ResponseEntity.ok(Map.of())))
                .hasFieldOrPropertyWithValue("code", "idempotency.too-many-keys");
        clock.now = java.time.Instant.parse("2026-12-09T00:00:00Z");
        assertThat(run("key-cap-0004", Map.of(), () -> ResponseEntity.ok("ran")).getBody()).isEqualTo("ran");
        service.prune();
        assertThat(tmp.resolve("api-idempotency/tally").toFile().list()).as("a day that no longer counts is removed")
                .containsExactlyInAnyOrder("t1.2026-12-03", "t1.2026-12-09", "other.2026-12-03");
    }

    @Test
    void expiredRecordsAreSweptOffTheRequestThreadAndOnce() throws Exception {
        List<Runnable> background = new java.util.ArrayList<>();
        service = new IdempotencyService(layout, new YamlStore(), jobs, 100, java.time.Clock.systemUTC(),
                background::add);
        Path directory = Files.createDirectories(tmp.resolve("api-idempotency"));
        java.nio.file.attribute.FileTime old = java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(IdempotencyService.RETENTION).minusSeconds(60));
        // A record as every release has written it, one cut short by a crash, and one an interrupted write left.
        Path expired = Files.writeString(directory.resolve("a".repeat(64) + ".yml"), "requestHash: x\nstate: done\n");
        Path cut = Files.writeString(directory.resolve("b".repeat(64) + ".yml"), "");
        Path partial = Files.writeString(directory.resolve("." + "c".repeat(64) + ".yml.1.tmp"), "requ");
        for (Path file : List.of(expired, cut, partial)) {
            Files.setLastModifiedTime(file, old);
        }
        Path recent = Files.writeString(directory.resolve("d".repeat(64) + ".yml"), "state: done\n");

        run("key-sweep-01", Map.of(), () -> ResponseEntity.ok(Map.of()));
        run("key-sweep-02", Map.of(), () -> ResponseEntity.ok(Map.of()));
        assertThat(background).as("one sweep an hour, not one per call").hasSize(1);
        assertThat(expired).as("the request did not sweep").exists();
        background.getFirst().run();
        assertThat(expired).doesNotExist();
        assertThat(cut).doesNotExist();
        assertThat(partial).doesNotExist();
        assertThat(recent).exists();
        assertThat(records()).as("the two calls' and the recent one").isEqualTo(3);
    }

    @Test
    void aRecordWrittenByAnEarlierReleaseStillReplays() throws Exception {
        // 1.5.0 wrote exactly this: the file named after the call and its key, and no tally.
        Path directory = Files.createDirectories(tmp.resolve("api-idempotency"));
        Files.writeString(directory.resolve(digest("t1|POST|/__api/v1/app/x|key-old-0001") + ".yml"),
                "requestHash: \"" + digest("{}") + "\"\ncreatedAt: \"2026-12-23T10:00:00-06:00\"\nstate: \"done\"\n"
                        + "status: 201\nbody: \"{\\\"id\\\":\\\"x\\\"}\"\njobId: null\n");
        ResponseEntity<?> replay = run("key-old-0001", Map.of(), () -> ResponseEntity.ok("must not run"));
        assertThat(replay.getStatusCode().value()).isEqualTo(201);
        assertThat(replay.getBody()).isEqualTo("{\"id\":\"x\"}");
        assertThat(runs.get()).isZero();
    }

    private long records() throws java.io.IOException {
        try (java.util.stream.Stream<Path> files = Files.walk(tmp)) {
            return files.filter(f -> f.toString().endsWith(".yml")).count();
        }
    }

    /** A clock the test moves. */
    private static final class TestClock extends java.time.Clock {
        private java.time.Instant now;

        TestClock(String now) {
            this.now = java.time.Instant.parse(now);
        }

        @Override
        public java.time.Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }

    private ResponseEntity<?> run(String key, Object request, java.util.function.Supplier<ResponseEntity<?>> op) {
        return service.run("t1", "POST", "/__api/v1/app/x", key, request, () -> {
            runs.incrementAndGet();
            return op.get();
        });
    }

    @Test
    void noRecordOnDiskIsDerivedFromAPassword() throws Exception {
        Map<String, Object> request = Map.of("body", Map.of("username", "bob", "password", "Pw-Guessable-1"));
        run("key-00000099", request, () -> ResponseEntity.status(201).body(Map.of("id", "x")));
        String records = String.join("\n", java.nio.file.Files.walk(tmp).filter(java.nio.file.Files::isRegularFile)
                .map(f -> { try { return java.nio.file.Files.readString(f); } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e); } }).toList());
        tools.jackson.databind.json.JsonMapper json = tools.jackson.databind.json.JsonMapper.builder().build();
        String plainDigest = digest(json.writeValueAsString(json.valueToTree(request)));
        String redacted = digest(json.writeValueAsString(IdempotencyService.withoutSecrets(json.valueToTree(request))));
        assertThat(redacted).isNotEqualTo(plainDigest);
        assertThat(records).contains(redacted).doesNotContain(plainDigest).doesNotContain("Pw-Guessable-1");
        // the same key with only another password is the same request: replayed, not refused, not run again
        ResponseEntity<?> retry = run("key-00000099", Map.of("body", Map.of("username", "bob", "password", "Other-9")),
                () -> ResponseEntity.ok("must not run"));
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(runs.get()).isEqualTo(1);
    }

    /** The shape the controllers send: a body of its own type inside the echo of the call. */
    @Test
    void aControllersRequestLeavesNoDigestOfItsPasswordEither() throws Exception {
        Object request = new mx.quest.runway.api.sites.ApiSitesController.Echo(
                new mx.quest.runway.api.sites.ApiSiteSuperadminsController.PasswordBody("Pw-Guessable-2"),
                mx.quest.runway.ops.Mode.APPLY);
        run("key-00000098", request, () -> ResponseEntity.ok(Map.of("id", "x")));
        StringBuilder records = new StringBuilder();
        try (java.util.stream.Stream<Path> files = java.nio.file.Files.walk(tmp)) {
            for (Path file : files.filter(java.nio.file.Files::isRegularFile).toList()) {
                records.append(java.nio.file.Files.readString(file)).append('\n');
            }
        }
        assertThat(records.toString())
                .contains(digest("{\"body\":{\"password\":\"***\"},\"mode\":\"APPLY\"}"))
                .doesNotContain(digest("{\"body\":{\"password\":\"Pw-Guessable-2\"},\"mode\":\"APPLY\"}"))
                .doesNotContain("Pw-Guessable-2");
    }

    private static String digest(String text) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
