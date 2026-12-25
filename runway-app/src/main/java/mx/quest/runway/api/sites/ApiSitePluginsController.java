package mx.quest.runway.api.sites;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.plugins.SitePluginOperations;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A site's plugin settings and widget instances in the admin API: an adapter over {@link SitePluginOperations}.
 * Both apply at once, without a restart. Site tokens only.
 */
@RestController
@Tag(name = "Site plugins and widgets", description = "A site's settings of each plugin and of each widget placed "
        + "in its templates. Changes apply at once.")
public class ApiSitePluginsController {

    private static final String SITE_ID = "The site's id; it must be the token's own site.";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;
    private static final String FORBIDDEN = "`auth.forbidden`: the token, or its issuer at the moment of the call, "
            + "lacks the permission named in the detail. `auth.wrong-realm`: it is not a token of this site.";
    private static final String DRY_RUN = ApiSitesController.DRY_RUN;
    private static final String BASE = ApiPaths.SITES + "/{siteId}";
    private static final String TYPE = "The widget type, as the template names it.";
    private static final String INSTANCE = "The instance name, as the template names it.";

    private final SitePluginOperations operations;

    public ApiSitePluginsController(SitePluginOperations operations) {
        this.operations = operations;
    }

    @GetMapping(BASE + "/plugins/{pluginId}/settings")
    @Operation(summary = "Read a plugin's settings for the site", description = "The settings the plugin declares for "
            + "each site, with their type, default, range and current value here. Secrets are never returned. Needs "
            + "the plugin's `<id>|settings` permission when it declares one, `READ_SITE_SETTINGS`, or the site's "
            + "administrator power (`MANAGE_ROLES` on a token). Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The settings.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`plugin.not-found`, `plugin.no-site-settings`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SitePluginOperations.SitePluginSettings settings(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "The plugin's id.") @PathVariable String pluginId,
            Authentication authentication) {
        return operations.settings(caller(authentication), siteId, pluginId);
    }

    @PatchMapping(BASE + "/plugins/{pluginId}/settings")
    @Operation(summary = "Change a plugin's settings for the site", description = "Sets the settings the body names, "
            + "as `{\"key\": value}`; the others keep their value, whatever it is, and are not checked. `null` "
            + "returns a setting to its default; for a secret a string sets it and `null` keeps it, while "
            + "every setting it is bound to keeps its value (else it is dropped and listed in `dropped`). Applies at "
            + "once. Needs the plugin's `<id>|settings` permission when it declares one, else the site's administrator "
            + "power (`MANAGE_ROLES` on a token). Written to the site's audit log as `plugin.settings-changed`, never "
            + "with a value. With `dryRun=true` every check runs, `dropped` lists what the change would drop, and "
            + "nothing is saved.", requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(type = "object", description = "Setting key to new value."))))
    @ApiResponse(responseCode = "200", description = "The settings after the change.")
    @ApiResponse(responseCode = "400", description = "`settings.invalid` naming the key, `request.invalid-field`, "
            + "`request.malformed-body`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`plugin.not-found`, `plugin.no-site-settings`, "
            + "`settings.unknown-key`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public SitePluginOperations.SitePluginSettings updateSettings(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "The plugin's id.") @PathVariable String pluginId, @RequestBody PatchBody body,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        return operations.updateSettings(caller(authentication), siteId, pluginId, JsonPatch.settingValues(body),
                Mode.of(dryRun));
    }

    @GetMapping(BASE + "/widgets")
    @Operation(summary = "List the site's widgets", description = "Every widget placed in the site's templates, with "
            + "the templates it sits in and, when its type has settings, their current values. Needs "
            + "`CONFIGURE_SITE` or `READ_SITE_SETTINGS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of widget instances.")
    @ApiResponse(responseCode = "400", description = "`request.invalid-parameter`: `limit` or `cursor`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<SitePluginOperations.WidgetInstanceView> widgets(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.widgets(caller(authentication), siteId), w -> w.type() + "/" + w.instance(),
                limit, cursor);
    }

    @GetMapping(BASE + "/widgets/{type}/{instance}")
    @Operation(summary = "Read a widget instance", description = "One instance's settings, which can be set before "
            + "the instance is placed in a template. Needs `CONFIGURE_SITE` or `READ_SITE_SETTINGS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The instance.")
    @ApiResponse(responseCode = "400", description = "`widget.invalid-instance`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`widget.not-configurable`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SitePluginOperations.WidgetInstanceView widget(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = TYPE) @PathVariable String type,
            @Parameter(description = INSTANCE) @PathVariable String instance, Authentication authentication) {
        return operations.widget(caller(authentication), siteId, type, instance);
    }

    @PatchMapping(BASE + "/widgets/{type}/{instance}")
    @Operation(summary = "Change a widget instance's settings", description = "Sets the settings the body names, as "
            + "`{\"key\": value}`; the others keep their value, whatever it is, and are not checked; `null` is the "
            + "default. For a secret a string sets it and `null` keeps it, while every setting it is bound to keeps "
            + "its value (else it is dropped and listed in `dropped`). Applies at once. Needs `CONFIGURE_SITE`. "
            + "Written to the site's audit log as `widget.settings-changed`, never with a value. With `dryRun=true` "
            + "every check runs, `dropped` lists what the change would drop, and nothing is saved.", requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(type = "object", description = "Setting key to new value."))))
    @ApiResponse(responseCode = "200", description = "The instance after the change.")
    @ApiResponse(responseCode = "400", description = "`settings.invalid` naming the key, `widget.invalid-instance`, "
            + "`request.invalid-field`, `request.malformed-body`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`widget.not-configurable`, `settings.unknown-key`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public SitePluginOperations.WidgetInstanceView updateWidget(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = TYPE) @PathVariable String type,
            @Parameter(description = INSTANCE) @PathVariable String instance, @RequestBody PatchBody body,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        return operations.updateWidget(caller(authentication), siteId, type, instance, JsonPatch.settingValues(body),
                Mode.of(dryRun));
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
