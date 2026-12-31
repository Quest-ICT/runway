package mx.quest.runway.api.sites;

import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.function.Supplier;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.sites.SiteOperations;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Sites group of the admin API: an adapter over {@link SiteOperations}, which checks
 * the caller, validates and writes the activity log itself. Every change accepts {@code ?dryRun=true} and an
 * {@code Idempotency-Key}.
 */
@RestController
@Tag(name = "Sites", description = "The platform's sites: create, read, change, re-host, suspend, resume, delete, "
        + "the default site and the bundled demos.")
public class ApiSitesController {

    static final String SITE_ID = "The site's id.";
    static final String DRY_RUN = "`true` to check everything and change nothing; the answer is what the call would "
            + "return.";
    static final String KEY = "Optional. A client-chosen key of 8 to 128 letters, digits, `.`, `_`, `:` or `-`; a "
            + "retry with the same key and request replays the first answer instead of acting twice.";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final SiteOperations operations;
    private final IdempotencyService idempotency;

    public ApiSitesController(SiteOperations operations, IdempotencyService idempotency) {
        this.operations = operations;
        this.idempotency = idempotency;
    }

    // ---- reads ---------------------------------------------------------------------------------------------

    @GetMapping(ApiPaths.APP + "/sites")
    @Operation(summary = "List sites", description = "Lists every site by id, with its hosts, languages, status, "
            + "superadmins and limits. Needs `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of sites.")
    @ApiResponse(responseCode = "403", description = "`auth.forbidden`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<SiteOperations.SiteView> list(
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(caller(authentication)), SiteOperations.SiteView::id, limit, cursor);
    }

    @GetMapping(ApiPaths.APP + "/sites/{siteId}")
    @Operation(summary = "Read a site", description = "Returns one site. Needs `VIEW_TENANCIES` or "
            + "`MANAGE_SITE_HOSTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The site.")
    @ApiResponse(responseCode = "404", description = "`site.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public SiteOperations.SiteView read(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                        Authentication authentication) {
        return operations.get(caller(authentication), siteId);
    }

    @GetMapping(ApiPaths.APP + "/demos")
    @Operation(summary = "List the bundled demo sites", description = "Lists the demo sites shipped with Runway and "
            + "whether each is installed. Needs `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The demos.")
    public List<SiteOperations.DemoView> demos(Authentication authentication) {
        return operations.demos(caller(authentication));
    }

    // ---- create --------------------------------------------------------------------------------------------

    /** The body of a create. */
    @Schema(name = "SiteCreateBody", description = "A new site and its first superadmin.")
    public record CreateBody(
            @Schema(description = "The site id: lowercase letters, digits and '-', unique; it names the site's folder "
                    + "and cannot be changed.", example = "acme") String id,
            @Schema(description = "The display name.") String name,
            @ArraySchema(schema = @Schema(description = "A host name, such as `www.example.com`; a host belongs to "
                    + "one site only.")) List<String> hosts,
            @Schema(description = "The default language tag, such as `en` or `es-MX`.") String defaultLocale,
            @ArraySchema(schema = @Schema(description = "An available language tag; the default is added when "
                    + "missing.")) List<String> locales,
            @Schema(description = "The site template it is born from; absent for the built-in default.")
            String templateId,
            @Schema(description = "Its first superadmin.") SuperadminBody superadmin) {
    }

    /** A superadmin in a request body. */
    @Schema(description = "A site superadmin to create.")
    public record SuperadminBody(
            @Schema(description = "The login name, unique among site superadmins. It cannot start with "
                    + "`api:`, nor be `system` or `cli`: the audit log writes tokens and the server itself that way.")
            String username,
            @Schema(description = "The password; stored only as a hash and never returned.",
                    accessMode = Schema.AccessMode.WRITE_ONLY) String password,
            @Schema(description = "A recovery address for \"Forgot your password?\"; optional.") String email) {

        SiteOperations.NewSuperadmin toOperation() {
            return new SiteOperations.NewSuperadmin(username, password, email);
        }

        @Override
        public String toString() {
            return "SuperadminBody[username=" + username + ", password=***, email=" + email + "]";
        }
    }

    @PostMapping(ApiPaths.APP + "/sites")
    @Operation(summary = "Create a site", description = "Creates a site born from a site template, with its first "
            + "superadmin. If the superadmin cannot be created the site is deleted again, so no site is left without "
            + "one. Needs `CREATE_SITES` and `SET_CREDENTIALS` (the superadmin gets a password, and outlives the "
            + "token). Written to the activity log as `site.created`.")
    @ApiResponse(responseCode = "201", description = "Created; the site, or for a dry run the site it would create.",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = SiteOperations.SiteView.class)))
    @ApiResponse(responseCode = "400", description = "`site.invalid-id`, `site.invalid-name`, `site.invalid-locales`, "
            + "`site.invalid-host`, `user.invalid-username`, `user.invalid-password`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`site.exists`, `site.host-taken`, `user.username-taken`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`site-template.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> create(@RequestBody CreateBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        SiteOperations.CreateSite in = new SiteOperations.CreateSite(body.id(), body.name(), body.hosts(),
                body.defaultLocale(), body.locales(), body.templateId(),
                body.superadmin() == null ? null : body.superadmin().toOperation());
        return once(caller, request, key, new Echo(body, mode),
                () -> ResponseEntity.status(HttpStatus.CREATED).body(operations.create(caller, in, mode)));
    }

    @PostMapping(ApiPaths.APP + "/sites/install-demo")
    @Operation(summary = "Install a bundled demo site", description = "Installs one of the demos listed by `GET "
            + "/__api/v1/app/demos` as an ordinary site with its superadmin. Needs `CREATE_SITES` and "
            + "`SET_CREDENTIALS`. Written to the activity log as `demo.installed`.")
    @ApiResponse(responseCode = "201", description = "Installed; the new site.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SiteOperations.SiteView.class)))
    @ApiResponse(responseCode = "404", description = "`demo.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`site.exists`, `site.host-taken`, `user.username-taken`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> installDemo(@RequestBody DemoBody body,
                                         @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                         Boolean dryRun,
                                         @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                                 required = false) String key,
                                         Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new Echo(body, mode), () -> ResponseEntity.status(HttpStatus.CREATED)
                .body(operations.installDemo(caller, body.demoId(), body.hosts(),
                        body.superadmin() == null ? null : body.superadmin().toOperation(),
                        Boolean.TRUE.equals(body.makeDefault()), mode)));
    }

    /** The body of a demo install. */
    @Schema(description = "A demo to install.")
    public record DemoBody(
            @Schema(description = "The demo's id, from `GET /__api/v1/app/demos`.") String demoId,
            @ArraySchema(schema = @Schema(description = "A host to install it with; absent or empty for the demo's "
                    + "own hosts.")) List<String> hosts,
            @Schema(description = "Its superadmin; the username defaults to the demo's, the password is required.")
            SuperadminBody superadmin,
            @Schema(description = "Also make it the default site; needs `MANAGE_TENANCIES` too.") Boolean makeDefault) {
    }

    // ---- change --------------------------------------------------------------------------------------------

    /** The documented shape of a site change; the request is read field by field so an absent field keeps. */
    @Schema(description = "A change to a site. An absent field keeps its value.")
    public record UpdateDoc(
            @Schema(description = "The display name.") String name,
            @Schema(description = "The default language tag.") String defaultLocale,
            @ArraySchema(schema = @Schema(description = "An available language tag; must include the default."))
            List<String> locales,
            @Schema(description = "The monthly bandwidth cap in bytes; 0 for none; null for the platform default.",
                    nullable = true) Long bandwidthQuotaBytes,
            @Schema(description = "The storage ceiling for the site's files in bytes; 0 for none; null for the "
                    + "platform default. It refuses further uploads, and never deletes a file.", nullable = true)
            Long storageCeilingBytes,
            @Schema(description = "`visible` (search engines may index the site) or `hidden` (every response asks "
                    + "them not to, robots.txt disallows everything, and the sitemap, llms.txt and IndexNow key "
                    + "answer 404). It applies on the next request.", allowableValues = {"visible", "hidden"})
            String searchEngines) {
    }

    @PatchMapping(ApiPaths.APP + "/sites/{siteId}")
    @Operation(summary = "Change a site", description = "Changes a site's name, languages, bandwidth cap, storage "
            + "ceiling and whether search engines may index it; an absent field keeps its value. A change applies on "
            + "the next request. Needs `MANAGE_TENANCIES`. Written to the activity log as `site.updated` (and "
            + "`site.quota-changed`, `site.storage-ceiling-changed`, `site.search-engines-changed`).",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            content = @Content(schema = @Schema(implementation = UpdateDoc.class))))
    @ApiResponse(responseCode = "200", description = "The site as changed.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SiteOperations.SiteView.class)))
    @ApiResponse(responseCode = "400", description = "`site.invalid-name`, `site.invalid-locales`, "
            + "`site.invalid-limit`, `site.invalid-search-engines`, `request.unknown-field`, "
            + "`request.invalid-field`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`site.quota-host-set`: the server's configuration sets this "
            + "site's cap.", content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> update(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                    @RequestBody PatchBody body,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    Authentication authentication) {
        JsonPatch patch = JsonPatch.of(body, "name", "defaultLocale", "locales", "bandwidthQuotaBytes",
                "storageCeilingBytes", "searchEngines");
        SiteOperations.UpdateSite in = new SiteOperations.UpdateSite(patch.text("name"),
                patch.text("defaultLocale"), patch.texts("locales"), patch.number("bandwidthQuotaBytes"),
                patch.number("storageCeilingBytes"), patch.text("searchEngines"));
        return ResponseEntity.ok(operations.update(caller(authentication), siteId, in, Mode.of(dryRun)));
    }

    /** The documented shape of a hosts change. */
    @Schema(description = "A site's hosts, and optionally its base URL and its console's own address.")
    public record HostsDoc(
            @Schema(description = "Every host the site answers on, in order; a host belongs to one site only. Always send "
                    + "the whole list, since it replaces the current one. An empty list takes them all away, and so does "
                    + "leaving it out or `null` in a call without `consoleUrl`; a call with `consoleUrl` must name it.",
                    nullable = true)
            List<String> hosts,
            @Schema(description = "The origin of the site's absolute links, such as `https://www.example.com`; absent "
                    + "keeps it, null or empty derives it from the first host.", nullable = true) String baseUrl,
            @Schema(description = "The address the site's own console answers on, such as `https://admin.example.com`: "
                    + "its host may not be one of the site's public hosts or another site's. Absent keeps it; null or "
                    + "empty puts the console back on the public hosts.", nullable = true) String consoleUrl) {
    }

    @PutMapping(ApiPaths.APP + "/sites/{siteId}/hosts")
    @Operation(summary = "Set a site's hosts", description = "Replaces the hosts a site answers on and, when "
            + "`baseUrl` or `consoleUrl` is present, its base URL or its console's own address. With a console address, "
            + "the console and its sign-in answer only there and the public hosts answer 404 for them, so make sure the "
            + "name reaches this server first. `hosts` always replaces the whole list, so send it with either address. Applies on the next request. Needs `MANAGE_SITE_HOSTS`; the "
            + "default site's hosts also need `MANAGE_TENANCIES`, and so does, for any site, a change of where its "
            + "links point: its base URL or, without one, its first host, and its console address (password-reset mails "
            + "link there). Written to the activity log as `site.hosts-updated`, with the hosts and both addresses.", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            content = @Content(schema = @Schema(implementation = HostsDoc.class))))
    @ApiResponse(responseCode = "200", description = "The site as changed.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SiteOperations.SiteView.class)))
    @ApiResponse(responseCode = "400", description = "`site.invalid-host`, `site.invalid-base-url`, "
            + "`site.invalid-console-url`; `request.invalid-field` for a `consoleUrl` without `hosts`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`site.link-origin`: the change moves the site's links and the "
            + "caller lacks `MANAGE_TENANCIES`; `auth.forbidden`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`site.host-taken`, with the hosts in `hosts`; "
            + "`site.console-url-required`, `site.public-host-required` and `site.platform-console-unreachable`, for a "
            + "site with script hosts.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> hosts(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                   @RequestBody PatchBody body,
                                   @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                   Authentication authentication) {
        JsonPatch patch = JsonPatch.of(body, "hosts", "baseUrl", "consoleUrl");
        Patch<List<String>> hosts = patch.texts("hosts");
        Patch<String> consoleUrl = patch.text("consoleUrl");
        if (hosts.or(null) == null && consoleUrl.set()) {
            // Releases before the console address read a missing list as an empty one, and v1 keeps accepting what it
            // accepted. A call that sets the address is new, and whoever sends it alone does not mean "no hosts".
            throw new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-field", "Send 'hosts' with 'consoleUrl': "
                    + "this call replaces the site's whole list of hosts. An empty list takes them all away.", "hosts",
                    java.util.Map.of());
        }
        return ResponseEntity.ok(operations.setHosts(caller(authentication), siteId, hosts.or(null) == null ? List.of()
                : hosts.value(), patch.text("baseUrl"), consoleUrl, Mode.of(dryRun)));
    }

    @PostMapping(ApiPaths.APP + "/sites/{siteId}/suspend")
    @Operation(summary = "Suspend a site", description = "Suspends a site: its public pages and its console answer "
            + "503 until it is resumed; its tokens stop working meanwhile. Needs `MANAGE_TENANCIES`. Written to the "
            + "activity log as `site.suspended`.")
    @ApiResponse(responseCode = "200", description = "The site as changed.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SiteOperations.SiteView.class)))
    public ResponseEntity<?> suspend(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                     @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                     @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                             required = false) String key,
                                     Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new Echo(null, mode),
                () -> ResponseEntity.ok(operations.suspend(caller, siteId, mode)));
    }

    @PostMapping(ApiPaths.APP + "/sites/{siteId}/resume")
    @Operation(summary = "Resume a site", description = "Resumes a suspended site. Needs `MANAGE_TENANCIES`. Written "
            + "to the activity log as `site.resumed`.")
    @ApiResponse(responseCode = "200", description = "The site as changed.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SiteOperations.SiteView.class)))
    public ResponseEntity<?> resume(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                    @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                            required = false) String key,
                                    Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new Echo(null, mode),
                () -> ResponseEntity.ok(operations.resume(caller, siteId, mode)));
    }

    @PostMapping(ApiPaths.APP + "/sites/{siteId}/disable-captcha")
    @Operation(summary = "Switch a site's login CAPTCHA off", description = "Switches the site's login CAPTCHA off "
            + "and keeps its keys, so a site locked out by a broken CAPTCHA can sign in and fix it. Does nothing when "
            + "no protection plugin is installed. Needs `MANAGE_TENANCIES`. Written to the activity log as "
            + "`site.captcha-disabled`.")
    @ApiResponse(responseCode = "200", description = "The site as changed.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SiteOperations.SiteView.class)))
    public ResponseEntity<?> disableCaptcha(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                            @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                            Boolean dryRun,
                                            @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                                    required = false) String key,
                                            Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        Mode mode = Mode.of(dryRun);
        return once(caller, request, key, new Echo(null, mode),
                () -> ResponseEntity.ok(operations.disableCaptcha(caller, siteId, mode)));
    }

    @DeleteMapping(ApiPaths.APP + "/sites/{siteId}")
    @Operation(summary = "Delete a site", description = "Deletes a site with all its pages, files, users, settings "
            + "and logs, and revokes its tokens. **Irreversible**: only a backup taken before brings it back. Needs "
            + "`MANAGE_TENANCIES`. Written to the activity log as `site.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; the site as it was.")
    @ApiResponse(responseCode = "404", description = "`site.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public SiteOperations.SiteView delete(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                          @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                          Boolean dryRun, Authentication authentication) {
        return operations.delete(caller(authentication), siteId, Mode.of(dryRun));
    }

    /** The default site in a request or answer. */
    @Schema(description = "The default site: it answers every host no site claims.")
    public record DefaultSite(@Schema(description = "The site id; null for none (such hosts then get 404).",
            nullable = true) String siteId) {
    }

    @GetMapping(ApiPaths.APP + "/default-site")
    @Operation(summary = "Read the default site", description = "Returns the site that answers every host no site "
            + "claims. Needs `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The default site.")
    public DefaultSite defaultSite(Authentication authentication) {
        return new DefaultSite(operations.list(caller(authentication)).stream()
                .filter(SiteOperations.SiteView::defaultSite).map(SiteOperations.SiteView::id).findFirst()
                .orElse(null));
    }

    @PutMapping(ApiPaths.APP + "/default-site")
    @Operation(summary = "Set the default site", description = "Makes a site the default, which answers every host "
            + "no site claims; `siteId: null` clears it. Needs `CONFIGURE_PLATFORM`, and `MANAGE_TENANCIES` to change it: "
            + "unless the server lists its console hosts, the console's password-reset links go to this site. Written to the activity log as "
            + "`platform.default-site-changed`.")
    @ApiResponse(responseCode = "200", description = "The default site after the change.")
    @ApiResponse(responseCode = "403", description = "`site.link-origin`: it would change and the caller lacks "
            + "`MANAGE_TENANCIES`; `auth.forbidden`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`site.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public DefaultSite setDefaultSite(@RequestBody DefaultSite body,
                                      @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                      Authentication authentication) {
        return new DefaultSite(operations.setDefaultSite(caller(authentication), body.siteId(), Mode.of(dryRun)));
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    /** What identifies "the same request" for an idempotency key: the body and the dry-run flag. */
    public record Echo(Object body, Mode mode) {
    }

    private ResponseEntity<?> once(Caller.Token caller, HttpServletRequest request, String key, Echo echo,
                                   Supplier<ResponseEntity<?>> call) {
        return idempotency.run(caller.principal().tokenId(), request.getMethod(), RequestPaths.normalized(request),
                key, echo, call);
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
