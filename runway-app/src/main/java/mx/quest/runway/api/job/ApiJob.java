package mx.quest.runway.api.job;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A long operation run off the request thread: a restore, a create-from-backup, a
 * backup, a plugin install, a restart. Its record is stored in {@code external/api-jobs/<id>.yml} for 7 days and is
 * what {@code GET …/jobs/{id}} returns. Any token holding the job's {@code permission} in its realm and site may
 * read it, on the matching jobs path only.
 *
 * <p>This is the <b>stored</b> record, with fields no client sees (the token that started it, the node that owns it,
 * the permission that reads it); the API answers with {@link JobView}.
 *
 * <p>The {@link #report} is the operation's outcome as data, written by the operation itself, never scraped from a
 * log. {@link #serverLog} is a capped, best-effort list of the kernel's log lines from the job's thread, for a person
 * reading along; a program must decide by {@link #state}, {@link #report} and {@link #error}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(hidden = true)
public record ApiJob(
        @Schema(description = "The job's id: `j_` and 22 random characters (128 bits).",
                example = "j_3kQ9vYb2mL8xTq4Wn7pRzA")
        String id,
        @Schema(description = "The operation, such as `site.restore`.", example = "site.restore")
        String operation,
        @Schema(description = "`platform` or `site`: the realm of the token that started it.",
                allowableValues = {"platform", "site"})
        String realm,
        @Schema(description = "The site it works on, when it works on one.", example = "default")
        String site,
        @Schema(description = "`queued` (waiting for its lane), `running`, `succeeded` or `failed`.",
                allowableValues = {"queued", "running", "succeeded", "failed"})
        String state,
        @Schema(description = "When it was accepted (ISO 8601 with offset).") String queuedAt,
        @Schema(description = "When it started running.") String startedAt,
        @Schema(description = "When it ended.") String endedAt,
        @Schema(description = "The operation's outcome as data; its shape is described with each operation.")
        Map<String, Object> report,
        @Schema(description = "Kernel log lines from the job's thread, capped and best effort. For people reading "
                + "along; never decide by them.")
        List<String> serverLog,
        @Schema(description = "Why it failed: a stable `code` and a `detail` sentence, as in a problem document.")
        JobError error,
        @Schema(hidden = true) String tokenId,
        @Schema(hidden = true) String owner,
        @Schema(hidden = true) String permission) {

    /** The states of a job. */
    public static final String QUEUED = "queued";
    public static final String RUNNING = "running";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";

    public ApiJob {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(operation, "operation");
        serverLog = serverLog == null ? List.of() : List.copyOf(serverLog);
    }

    /** Why a job failed. */
    @Schema(name = "JobError", description = "Why a job failed.")
    public record JobError(
            @Schema(description = "The stable code, as in a problem document.", example = "backup.site-mismatch")
            String code,
            @Schema(description = "What went wrong and what to do about it.") String detail) {
    }

    /** Whether the job has ended. */
    public boolean ended() {
        return SUCCEEDED.equals(state) || FAILED.equals(state);
    }

    ApiJob running(String at) {
        return new ApiJob(id, operation, realm, site, RUNNING, queuedAt, at, null, null, serverLog, null, tokenId,
                owner, permission);
    }

    ApiJob succeeded(String at, Map<String, Object> outcome, List<String> log) {
        return new ApiJob(id, operation, realm, site, SUCCEEDED, queuedAt, startedAt, at, outcome, log, null,
                tokenId, owner, permission);
    }

    ApiJob failed(String at, JobError why, List<String> log) {
        return new ApiJob(id, operation, realm, site, FAILED, queuedAt, startedAt, at, null, log, why, tokenId,
                owner, permission);
    }
}
