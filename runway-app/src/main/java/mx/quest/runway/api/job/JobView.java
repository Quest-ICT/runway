package mx.quest.runway.api.job;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

/**
 * A job as the API shows it: the stored {@link ApiJob} without the fields that are the server's business (the token
 * that started it, the node that owns it, the permission that reads it).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(name = "Job", description = "A long operation. Poll it (at most once a second) until `state` is "
        + "`succeeded` or `failed`; then read `report` or `error`.")
public record JobView(
        @Schema(description = "The job's id: `j_` and 22 random characters (128 bits).",
                example = "j_3kQ9vYb2mL8xTq4Wn7pRzA") String id,
        @Schema(description = "The operation, such as `site.restore`.", example = "site.restore") String operation,
        @Schema(description = "`platform` or `site`: the realm the job belongs to.",
                allowableValues = {"platform", "site"}) String realm,
        @Schema(description = "The site it works on, when it works on one.", example = "default") String site,
        @Schema(description = "`queued` (waiting for its lane), `running`, `succeeded` or `failed`.",
                allowableValues = {"queued", "running", "succeeded", "failed"}) String state,
        @Schema(description = "When it was accepted (ISO 8601 with offset).") String queuedAt,
        @Schema(description = "When it started running.") String startedAt,
        @Schema(description = "When it ended.") String endedAt,
        @Schema(description = "The operation's outcome as data; its shape is described with each operation.")
        Map<String, Object> report,
        @Schema(description = "Kernel log lines from the job's thread, capped and best effort. For people reading "
                + "along; never decide by them.") List<String> serverLog,
        @Schema(description = "Why it failed: a stable `code` and a `detail` sentence, as in a problem document.")
        ApiJob.JobError error) {

    /** The view of a stored job. */
    public static JobView of(ApiJob job) {
        return new JobView(job.id(), job.operation(), job.realm(), job.site(), job.state(), job.queuedAt(),
                job.startedAt(), job.endedAt(), job.report(), job.serverLog(), job.error());
    }
}
