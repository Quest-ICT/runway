package mx.quest.runway.api.platform;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.signin.SignInOperations;
import mx.quest.runway.ops.signin.SignInOperations.PlatformView;
import mx.quest.runway.ops.signin.SignInOperations.SiteView;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The sign-in settings of the platform console and of each site's: an adapter over {@link SignInOperations}. */
@RestController
@Tag(name = "Sign-in", description = "Whether a console requires two-factor sign-in, and for how many days a browser that "
        + "gave a code is not asked again. An API token never needs a code itself.")
public class ApiSignInController {

    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;
    private static final String SITE_ID = "The site's id.";
    private static final String DRY_RUN = ApiPlatformSettingsController.DRY_RUN;

    private final SignInOperations operations;

    public ApiSignInController(SignInOperations operations) {
        this.operations = operations;
    }

    @GetMapping(ApiPaths.APP + "/sign-in")
    @Operation(summary = "Read what the platform console's sign-in asks", description = "Needs `READ_SETTINGS` or "
            + "`CONFIGURE_PLATFORM`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The settings.")
    public PlatformView platform(Authentication authentication) {
        return operations.platform(caller(authentication));
    }

    /** The documented shape of a change of the platform's. */
    @Schema(name = "PlatformSignInEditDoc", description = "A change of the platform's sign-in settings. An absent field "
            + "keeps its value.")
    public record PlatformDoc(
            @Schema(description = "Whether every platform account must have two-factor sign-in. Whoever has none sets it up "
                    + "at their next sign-in; nobody is locked out.") Boolean twoFactorRequired,
            @Schema(description = "Whether every account of every site must have it.") Boolean twoFactorRequiredOnSites,
            @Schema(description = "0 to 365 days a browser is not asked again on the platform console; 0 asks at every "
                    + "sign-in, `null` goes back to 30. It applies to browsers already remembered.", nullable = true)
            Integer rememberDays) {
    }

    @PatchMapping(ApiPaths.APP + "/sign-in")
    @Operation(summary = "Change what the platform console's sign-in asks", description = "It applies from the next "
            + "sign-in. Needs `CONFIGURE_PLATFORM`. Written to the platform activity log as `platform.sign-in-changed`, "
            + "also when nothing else changes but a file that could not be read is written anew.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = PlatformDoc.class))))
    @ApiResponse(responseCode = "200", description = "The settings.")
    @ApiResponse(responseCode = "400", description = "`request.unknown-field`, `request.invalid-field`, "
            + "`sign-in.invalid-days`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`sign-in.no-key`: the server has no `runway.security.secret-key`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public PlatformView editPlatform(@RequestBody PatchBody body,
                                     @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                     Authentication authentication) {
        Caller caller = caller(authentication);
        operations.requireConfigurer(caller);
        JsonPatch patch = JsonPatch.of(body, "twoFactorRequired", "twoFactorRequiredOnSites", "rememberDays")
                .notNull("twoFactorRequired", "twoFactorRequiredOnSites");
        return operations.editPlatform(caller, patch.bool("twoFactorRequired"),
                patch.bool("twoFactorRequiredOnSites"), patch.number("rememberDays"), Mode.of(dryRun));
    }

    @GetMapping(ApiPaths.SITES + "/{siteId}/sign-in")
    @Operation(summary = "Read what a site's sign-in asks", description = "Needs `CONFIGURE_SITE` or "
            + "`READ_SITE_SETTINGS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The settings.")
    public SiteView site(@Parameter(description = SITE_ID) @PathVariable String siteId, Authentication authentication) {
        return operations.site(caller(authentication), siteId);
    }

    /** The documented shape of a change of a site's. */
    @Schema(name = "SiteSignInEditDoc", description = "A change of a site's sign-in settings. An absent field keeps its "
            + "value.")
    public record SiteDoc(
            @Schema(description = "Whether the site's accounts must have two-factor sign-in. `false` changes nothing while "
                    + "the platform requires it of every site.") Boolean twoFactorRequired,
            @Schema(description = "0 to 365 days a browser is not asked again; 0 asks at every sign-in, `null` goes back "
                    + "to 30. It applies to browsers already remembered.", nullable = true) Integer rememberDays) {
    }

    @PatchMapping(ApiPaths.SITES + "/{siteId}/sign-in")
    @Operation(summary = "Change what a site's sign-in asks", description = "It applies from the next sign-in. Needs "
            + "`CONFIGURE_SITE`. Written to the site's audit log as `site.sign-in-changed`, also when "
            + "nothing else changes but a file that could not be read is written anew.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = SiteDoc.class))))
    @ApiResponse(responseCode = "200", description = "The settings.")
    @ApiResponse(responseCode = "400", description = "`request.unknown-field`, `request.invalid-field`, "
            + "`sign-in.invalid-days`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`sign-in.no-key`: the server has no `runway.security.secret-key`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SiteView editSite(@Parameter(description = SITE_ID) @PathVariable String siteId, @RequestBody PatchBody body,
                             @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                             Authentication authentication) {
        Caller caller = caller(authentication);
        operations.requireConfigurer(caller, siteId);
        JsonPatch patch = JsonPatch.of(body, "twoFactorRequired", "rememberDays").notNull("twoFactorRequired");
        return operations.editSite(caller, siteId, patch.bool("twoFactorRequired"), patch.number("rememberDays"),
                Mode.of(dryRun));
    }

    private static Caller caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
