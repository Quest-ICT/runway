package mx.quest.runway.api.platform;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.platform.KernelSettingsOperations;
import mx.quest.runway.platform.KernelSettings;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The kernel settings of the admin API ({@code /__api/v1/app/kernel-settings}): an adapter over
 * {@link KernelSettingsOperations}.
 */
@RestController
@Tag(name = "Kernel settings", description = "The server's own settings that the console manages (Settings → Server "
        + "settings and the policy cards of Backups, Bandwidth, Activity → Logs and Plugins). They are read at "
        + "startup: a change is saved at once and applies after the next restart.")
public class ApiKernelSettingsController {

    private static final String PROBLEM = ApiPlatformSettingsController.PROBLEM;
    private static final String FORBIDDEN = ApiPlatformSettingsController.FORBIDDEN
            + " `auth.wrong-realm`: a site token.";

    private final KernelSettingsOperations operations;

    public ApiKernelSettingsController(KernelSettingsOperations operations) {
        this.operations = operations;
    }

    @GetMapping(ApiPaths.APP + "/kernel-settings")
    @Operation(summary = "List the kernel settings", description = "Lists every kernel setting with its screen, "
            + "type, label and help (English), default, allowed range, current value, where the server itself sets "
            + "it, and whether a saved value waits for a restart. Secrets (the health, metrics and reload tokens) "
            + "are never returned: `secretSet` says whether one is set. Needs `READ_SETTINGS` or "
            + "`CONFIGURE_PLATFORM`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of settings, in console order.")
    @ApiResponse(responseCode = "400", description = "`request.invalid-parameter`: `screen`, `limit` or `cursor`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<KernelSettingsOperations.SettingView> list(
            @Parameter(description = "Only the settings of this screen: `server`, `backups`, `bandwidth`, "
                    + "`activity` or `plugins`.") @RequestParam(required = false) String screen,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false)
            Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        List<KernelSettingsOperations.SettingView> all = operations.list(ApiAccess.operationCaller(authentication));
        if (screen != null) {
            if (!KernelSettings.screens().contains(screen)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-parameter", "screen is one of "
                        + String.join(", ", KernelSettings.screens()) + ".", "screen", Map.of());
            }
            all = all.stream().filter(s -> s.screen().equals(screen)).toList();
        }
        return ApiPage.of(all, KernelSettingsOperations.SettingView::key, limit, cursor);
    }

    @PatchMapping(ApiPaths.APP + "/kernel-settings")
    @Operation(summary = "Change kernel settings", description = "Sets the settings the body names, by full property "
            + "name, as `{\"runway.csp.mode\": \"enforce\", \"runway.logs.max-retention-days\": 60}`; every other "
            + "setting keeps its value, whatever it is, and is not checked. A value may be a string, "
            + "number, boolean or array (for a list); `null` returns the setting to its default. For a secret, a "
            + "string sets it and `null` keeps it. One atomic change, checked in full first. Saved at once; applies "
            + "after the next restart (`pendingRestart`). A key the server itself sets is refused. Needs "
            + "`CONFIGURE_PLATFORM`. Written to the platform activity log as `platform.kernel-settings-changed` per "
            + "screen with the changed keys, never a value. With `dryRun=true` it checks and reports without saving.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(type = "object", description = "Property name to new value."))))
    @ApiResponse(responseCode = "200", description = "What changed, and what waits for a restart.")
    @ApiResponse(responseCode = "400", description = "`settings.invalid` or `settings.placeholder` (a value with "
            + "`${`), naming the key; `request.invalid-field`, `request.malformed-body`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`settings.unknown-key`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`settings.locked-by-host`: the server itself sets that key.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public KernelSettingsOperations.Saved update(@RequestBody PatchBody body,
                                                 @Parameter(description = ApiPlatformSettingsController.DRY_RUN)
                                                 @RequestParam(required = false) Boolean dryRun,
                                                 Authentication authentication) {
        Map<String, String> values = JsonPatch.settingValues(body);
        return operations.update(ApiAccess.operationCaller(authentication), values, Mode.of(dryRun));
    }

    @PostMapping(ApiPaths.APP + "/kernel-settings/{key}/adopt")
    @Operation(summary = "Copy the server's value into the console", description = "For a setting the server itself "
            + "sets, stores the value the server runs with as the console's own, so the server's line can then be "
            + "removed and the server restarted with nothing changing. The setting stays locked until that line is "
            + "gone. Needs `CONFIGURE_PLATFORM`. Written to the platform activity log as "
            + "`platform.kernel-setting-adopted` with the key, never the value. With `dryRun=true` it "
            + "makes every check a copy makes and stores nothing.")
    @ApiResponse(responseCode = "200", description = "Copied, or for a dry run, could be copied.")
    @ApiResponse(responseCode = "400", description = "`settings.invalid` or `settings.placeholder`: the server's "
            + "value cannot be stored by the console.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`settings.unknown-key`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`settings.not-on-host`: the server does not set it.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public KernelSettingsOperations.Adopted adopt(
            @Parameter(description = "The full property name, such as `runway.csp.mode`.") @PathVariable String key,
            @Parameter(description = ApiPlatformSettingsController.DRY_RUN) @RequestParam(required = false)
            Boolean dryRun, Authentication authentication) {
        return operations.adopt(ApiAccess.operationCaller(authentication), key, Mode.of(dryRun));
    }
}
