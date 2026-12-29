package mx.quest.runway.api.platform;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.ops.platform.PlatformActivityOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The platform's records in the admin API: the activity log, as pages or as CSV, and bandwidth by site. An adapter
 * over {@link PlatformActivityOperations}.
 */
@RestController
@Tag(name = "Platform activity", description = "The platform activity log (what operators and tokens did on the "
        + "platform) and bandwidth by site.")
public class ApiPlatformActivityController {

    private static final String PROBLEM = ApiPlatformSettingsController.PROBLEM;
    private static final String FORBIDDEN = ApiPlatformSettingsController.FORBIDDEN;
    private static final String FROM = "The first day, `YYYY-MM-DD` in the server's time zone.";
    private static final String TO = "The last day, `YYYY-MM-DD`.";
    private static final String ACTOR = "Only entries whose actor contains this, in any case (`api:` finds every "
            + "token's).";
    private static final String ACTION = "Only entries whose action contains this, such as `settings`.";

    private final PlatformActivityOperations operations;

    public ApiPlatformActivityController(PlatformActivityOperations operations) {
        this.operations = operations;
    }

    @GetMapping(ApiPaths.APP + "/activity")
    @Operation(summary = "Read the activity log", description = "Returns the platform activity entries that match "
            + "the filter, newest first, a page at a time. Entries written while you page do not shift the pages: each "
            + "follows on from the last entry of the one before. `truncated` says the scan stopped at its limit: narrow "
            + "the dates to see older entries. Needs `VIEW_AUDIT`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of entries.")
    @ApiResponse(responseCode = "400", description = "`activity.invalid-filter`, `request.invalid-parameter`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PlatformActivityOperations.ActivityPage activity(
            @Parameter(description = FROM) @RequestParam(required = false) String from,
            @Parameter(description = TO) @RequestParam(required = false) String to,
            @Parameter(description = ACTOR) @RequestParam(required = false) String actor,
            @Parameter(description = ACTION) @RequestParam(required = false) String action,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false)
            Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        int size = limit == null ? ApiPage.DEFAULT_LIMIT : limit;
        if (size < 1 || size > ApiPage.MAX_LIMIT) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-parameter",
                    "limit is 1 to " + ApiPage.MAX_LIMIT + ".", "limit", Map.of());
        }
        return operations.activity(ApiAccess.operationCaller(authentication), from, to, actor, action, cursor, size);
    }

    @GetMapping(value = ApiPaths.APP + "/activity.csv", produces = "text/csv")
    @Operation(summary = "Export the activity log as CSV", description = "The entries that match the filter, newest "
            + "first, at most 10,000, as CSV with the columns `time`, `actor`, `action`, `detail`. A cell that "
            + "starts with `=`, `+`, `-` or `@` is prefixed with `'` so a spreadsheet does not run it. When the file "
            + "holds fewer rows than match (the 10,000-row cap, or the scan stopped at its limit), the answer carries "
            + "`X-Runway-Audit-Incomplete: true`: narrow the filter. Needs `VIEW_AUDIT`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The CSV; `X-Runway-Audit-Incomplete: true` when it holds "
            + "fewer rows than match.", content = @Content(mediaType = "text/csv"))
    @ApiResponse(responseCode = "400", description = "`activity.invalid-filter`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<byte[]> csv(
            @Parameter(description = FROM) @RequestParam(required = false) String from,
            @Parameter(description = TO) @RequestParam(required = false) String to,
            @Parameter(description = ACTOR) @RequestParam(required = false) String actor,
            @Parameter(description = ACTION) @RequestParam(required = false) String action,
            Authentication authentication) {
        PlatformActivityOperations.ActivityPage page = operations.activity(ApiAccess.operationCaller(authentication),
                from, to, actor, action, null, PlatformActivityOperations.MAX_EXPORT_ROWS);
        return export(page, "runway-activity-" + LocalDate.now() + ".csv");
    }

    /** A page of a journal as a CSV download, marked when it holds fewer rows than match. */
    public static ResponseEntity<byte[]> export(PlatformActivityOperations.ActivityPage page, String fileName) {
        StringBuilder out = new StringBuilder("time,actor,action,detail\r\n");
        for (PlatformActivityOperations.Entry entry : page.items()) {
            out.append(cell(entry.time() == null ? "" : entry.time().toString())).append(',')
                    .append(cell(entry.actor())).append(',').append(cell(entry.action())).append(',')
                    .append(cell(entry.detail())).append("\r\n");
        }
        ResponseEntity.BodyBuilder answer = ResponseEntity.ok();
        if (page.next() != null || page.truncated()) {
            // Fewer rows than match (row cap or scan budget), as the console's export says too.
            answer.header("X-Runway-Audit-Incomplete", "true");
        }
        return answer
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
                .body(out.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** One CSV cell: quoted when needed, and a leading formula character neutralised. */
    static String cell(String value) {
        String text = value == null ? "" : value;
        if (!text.isEmpty() && "=+-@\t\r".indexOf(text.charAt(0)) >= 0) {
            text = "'" + text;
        }
        if (text.contains(",") || text.contains("\"") || text.contains("\n") || text.contains("\r")) {
            text = "\"" + text.replace("\"", "\"\"") + "\"";
        }
        return text;
    }

    @GetMapping(ApiPaths.APP + "/bandwidth")
    @Operation(summary = "Read bandwidth by site", description = "Bytes received and sent by each site over the "
            + "kept bandwidth window, ordered by site id. The totals are live: each page carries them as they are "
            + "when it is read. Needs `VIEW_BANDWIDTH`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of sites.")
    @ApiResponse(responseCode = "400", description = "`request.invalid-parameter`: a bad limit.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<PlatformActivityOperations.SiteTraffic> bandwidth(
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false)
            Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        List<PlatformActivityOperations.SiteTraffic> all =
                operations.bandwidth(ApiAccess.operationCaller(authentication));
        return ApiPage.after(all, PlatformActivityOperations.SiteTraffic::siteId, limit, cursor);
    }
}
