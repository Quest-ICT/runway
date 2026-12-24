package mx.quest.runway.api.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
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
    private ApiJobStore jobs;
    private final AtomicInteger runs = new AtomicInteger();

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(tmp);
        StorageLayout layout = StorageLayout.from(props);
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

    private static String digest(String text) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
}
