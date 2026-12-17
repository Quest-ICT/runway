package mx.quest.runway.api.job;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.authz.TokenPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reading jobs. A token may read a job of its own realm (and site) when it holds the
 * permission of the job's operation; a platform job is read only on the platform path, a site job only on its site's.
 */
@RestController
@Tag(name = "Jobs", description = "Long operations started by other calls. Poll a job at most once a second until "
        + "it has ended.")
public class ApiJobController {

    private final ApiJobStore store;
    private final ApiAccess access;
    private final PermissionCatalog catalog;

    public ApiJobController(ApiJobStore store, ApiAccess access, PermissionCatalog catalog) {
        this.store = store;
        this.access = access;
        this.catalog = catalog;
    }

    @GetMapping(ApiPaths.APP + "/jobs")
    @Operation(summary = "List platform jobs", description = "Lists the platform realm's jobs this token may read, "
            + "newest first, kept for 7 days after they end. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of jobs.")
    @ApiResponse(responseCode = "400", description = "`request.invalid-parameter`: a bad limit, state or cursor.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<JobView> listPlatform(
            @Parameter(description = STATE) @RequestParam(required = false) String state,
            @Parameter(description = LIMIT) @RequestParam(required = false) Integer limit,
            @Parameter(description = CURSOR) @RequestParam(required = false) String cursor,
            Authentication authentication) {
        return list(ApiAccess.caller(authentication), "platform", null, state, limit, cursor);
    }

    @GetMapping(ApiPaths.APP + "/jobs/{jobId}")
    @Operation(summary = "Read a platform job", description = "Returns the job: its state, times, and when it has "
            + "ended its `report` or `error`. Poll at most once a second. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The job.")
    @ApiResponse(responseCode = "404", description = "`job.not-found`: unknown, expired, or not readable by this "
            + "token.", content = @Content(mediaType = ApiProblem.MEDIA_TYPE,
            schema = @Schema(implementation = ApiProblem.class)))
    public JobView readPlatform(@Parameter(description = JOB_ID) @PathVariable String jobId,
                               Authentication authentication) {
        return read(ApiAccess.caller(authentication), "platform", null, jobId);
    }

    @GetMapping(ApiPaths.SITES + "/{siteId}/jobs")
    @Operation(summary = "List the site's jobs", description = "Lists this site's jobs this token may read, newest "
            + "first, kept for 7 days after they end. Jobs a platform token started on the site are not listed "
            + "here. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of jobs.")
    @ApiResponse(responseCode = "400", description = "`request.invalid-parameter`: a bad limit, state or cursor.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<JobView> listSite(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = STATE) @RequestParam(required = false) String state,
            @Parameter(description = LIMIT) @RequestParam(required = false) Integer limit,
            @Parameter(description = CURSOR) @RequestParam(required = false) String cursor,
            Authentication authentication) {
        return list(ApiAccess.caller(authentication), "site", siteId, state, limit, cursor);
    }

    @GetMapping(ApiPaths.SITES + "/{siteId}/jobs/{jobId}")
    @Operation(summary = "Read a site job", description = "Returns the job: its state, times, and when it has ended "
            + "its `report` or `error`. Poll at most once a second. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The job.")
    @ApiResponse(responseCode = "404", description = "`job.not-found`: unknown, expired, or not readable by this "
            + "token.", content = @Content(mediaType = ApiProblem.MEDIA_TYPE,
            schema = @Schema(implementation = ApiProblem.class)))
    public JobView readSite(@Parameter(description = SITE_ID) @PathVariable String siteId,
                           @Parameter(description = JOB_ID) @PathVariable String jobId,
                           Authentication authentication) {
        return read(ApiAccess.caller(authentication), "site", siteId, jobId);
    }

    private ApiPage<JobView> list(TokenPrincipal caller, String realm, String site, String state, Integer limit,
                                 String cursor) {
        if (state != null && !List.of(ApiJob.QUEUED, ApiJob.RUNNING, ApiJob.SUCCEEDED, ApiJob.FAILED)
                .contains(state)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-parameter",
                    "state is queued, running, succeeded or failed.", "state", java.util.Map.of());
        }
        List<ApiJob> visible = store.all().stream()
                .filter(job -> readable(caller, realm, site, job))
                .filter(job -> state == null || state.equals(job.state()))
                .toList();
        return ApiPage.of(visible.stream().map(JobView::of).toList(), JobView::id, limit, cursor);
    }

    private JobView read(TokenPrincipal caller, String realm, String site, String jobId) {
        return store.find(jobId).filter(job -> readable(caller, realm, site, job)).map(JobView::of)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "job.not-found",
                        "No job with this id is readable here. Jobs are kept for 7 days after they end."));
    }

    private boolean readable(TokenPrincipal caller, String realm, String site, ApiJob job) {
        if (!realm.equals(job.realm()) || ("site".equals(realm) && !java.util.Objects.equals(site, job.site()))) {
            return false;
        }
        return job.permission() != null
                && catalog.find(job.permission()).map(p -> access.may(caller, p)).orElse(false);
    }

    private static final String SITE_ID = "The site's id, as listed by `GET /__api/v1/app/sites`.";
    private static final String JOB_ID = "The job's id, from the `202` answer that started it.";
    private static final String STATE = "Only jobs in this state: `queued`, `running`, `succeeded` or `failed`.";
    private static final String LIMIT = "How many jobs per page: 1 to 500, default 50.";
    private static final String CURSOR = "The `next` value of the previous page.";
}
