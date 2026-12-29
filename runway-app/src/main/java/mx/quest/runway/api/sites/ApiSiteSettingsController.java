package mx.quest.runway.api.sites;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.extensions.Extension;
import io.swagger.v3.oas.annotations.extensions.ExtensionProperty;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiDescriptionConfig;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.sites.SiteSettingsOperations;
import mx.quest.runway.ops.sites.SiteSettingsOperations.ConfigChanged;
import mx.quest.runway.ops.sites.SiteSettingsOperations.ConfigEdit;
import mx.quest.runway.ops.sites.SiteSettingsOperations.ConfigView;
import mx.quest.runway.ops.sites.SiteSettingsOperations.ContactView;
import mx.quest.runway.ops.sites.SiteSettingsOperations.MaintenanceView;
import mx.quest.runway.ops.sites.SiteSettingsOperations.PolicyView;
import mx.quest.runway.ops.sites.SiteSettingsOperations.SeoEdit;
import mx.quest.runway.seo.SiteSeoConfig;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * What a site's managers set about it, in the admin API: an adapter over {@link SiteSettingsOperations}, which checks
 * the caller and writes the site's audit log. Site tokens only.
 */
@RestController
@Tag(name = "Site settings", description = "What one site's managers set about it: its name and languages, its tags for "
        + "search engines and social networks, what its pages may load from elsewhere, and maintenance mode. In every "
        + "change an absent field keeps its value. A site's hosts, limits and script hosts are set by the platform.")
public class ApiSiteSettingsController {

    private static final String SITE_ID = ApiSitePagesController.SITE_ID;
    private static final String SITE = ApiPaths.SITES + "/{siteId}";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;
    private static final String READS = "Needs `CONFIGURE_SITE` or `READ_SITE_SETTINGS`. Changes nothing.";

    private final SiteSettingsOperations operations;

    public ApiSiteSettingsController(SiteSettingsOperations operations) {
        this.operations = operations;
    }

    // --- configuration ---

    @GetMapping(SITE + "/config")
    @Operation(summary = "Read the site's configuration", description = "Its name, languages, contact details, "
            + "template parameters and editorial level. " + READS)
    @ApiResponse(responseCode = "200", description = "The configuration.")
    public ConfigView config(@Parameter(description = SITE_ID) @PathVariable String siteId,
                             Authentication authentication) {
        return operations.config(caller(authentication), siteId);
    }

    /** The documented shape of a configuration change. */
    @Schema(name = "SiteConfigEditDoc", description = "A change of the configuration. An absent field keeps its value.")
    public record ConfigDoc(
            @Schema(description = "The site's name; not empty.") String name,
            @Schema(description = "The default language; one of `locales`. Pages keep their addresses when it changes.")
            String defaultLocale,
            @Schema(description = "Every language the site is offered in, as tags; it replaces the whole list. "
                    + "Pages and texts in a language taken away are kept but no longer served.") List<String> locales,
            @Schema(description = "Contact details; an absent one stays, `null` clears it, `null` for the whole "
                    + "object clears all.", nullable = true) ContactView contact,
            @Schema(description = "Template parameters: a name not listed stays, `null` removes a name, `null` for the "
                    + "whole object removes all.", nullable = true, extensions = @Extension(properties =
                    @ExtensionProperty(name = ApiDescriptionConfig.NULL_VALUES, value = "true")))
            Map<String, String> params,
            @Schema(description = "`advisory`, `enforced` or `reviewed`; needs `APPROVE_PAGES` too.",
                    allowableValues = {"advisory", "enforced", "reviewed"}) String editorial) {
    }

    @PatchMapping(SITE + "/config")
    @Operation(summary = "Change the site's configuration", description = "It applies on the next page, at once and "
            + "without review, whatever the site's editorial level: the `params` too, which every page may show. "
            + "Everything is checked before anything is written. Needs `CONFIGURE_SITE`, and `APPROVE_PAGES` too to change the "
            + "editorial level. Written to the site's audit log as `site-config.changed` with the names of what "
            + "changed.", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            content = @Content(schema = @Schema(implementation = ConfigDoc.class))))
    @ApiResponse(responseCode = "200", description = "The configuration, and what needs a look because of the change.")
    @ApiResponse(responseCode = "400", description = "`config.invalid`, with the `field`; `request.unknown-field`, "
            + "`request.invalid-field`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`config.editorial-needs-approval`, or a missing permission.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ConfigChanged editConfig(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                    @RequestBody PatchBody body,
                                    @Parameter(description = ApiSitesController.DRY_RUN)
                                    @RequestParam(required = false) Boolean dryRun, Authentication authentication) {
        Caller caller = caller(authentication);
        operations.requireConfigurer(caller, siteId);
        JsonPatch patch = JsonPatch.of(body, "name", "defaultLocale", "locales", "contact", "params", "editorial")
                .notNull("name", "defaultLocale", "locales", "editorial");
        Patch<JsonPatch> contact = patch.object("contact", "email", "phone", "address");
        Patch<Map<String, String>> params = patch.textMap("params");
        UnaryOperator<Map<String, String>> merge = params.set()
                ? SiteSettingsOperations.mergeParams(params.value()) : null;
        return operations.editConfig(caller, siteId, new ConfigEdit(patch.text("name"),
                patch.text("defaultLocale"), patch.texts("locales"), part(contact, "email"), part(contact, "phone"), part(contact, "address"),
                merge, patch.text("editorial")), Mode.of(dryRun));
    }

    /** One contact detail: {@code "contact": null} clears all three. */
    private static Patch<String> part(Patch<JsonPatch> contact, String name) {
        if (!contact.set()) {
            return Patch.keep();
        }
        return contact.value() == null ? Patch.of(null) : contact.value().text(name);
    }

    // --- search and sharing tags ---

    /** The tags in every page's head. */
    @Schema(name = "SiteSeoDoc", description = "Tags every page of the site carries for search engines and social "
            + "networks. `null` where the site sets none and the automatic value applies.")
    public record SeoDoc(
            @Schema(description = "The address of the image shown when a page is shared.", nullable = true)
            String ogImage,
            @Schema(description = "The Open Graph type, such as `website`.", nullable = true) String ogType,
            @Schema(description = "`summary` or `summary_large_image`.", nullable = true) String twitterCard,
            @Schema(description = "The site's account on X, such as `@example`.", nullable = true) String twitterSite,
            @Schema(description = "Google Search Console's verification code.", nullable = true)
            String googleVerification,
            @Schema(description = "Bing Webmaster Tools' verification code.", nullable = true) String bingVerification,
            @Schema(description = "HTML added to every page's head as it is. Scripts in it still obey the site's "
                    + "security policy.", nullable = true) String extraHead,
            @Schema(description = "Whether search engines are asked not to index the site's documents.")
            Boolean documentsNoindex) {

        static SeoDoc of(SiteSeoConfig c) {
            return new SeoDoc(c.ogImage(), c.ogType(), c.twitterCard(), c.twitterSite(), c.googleVerification(),
                    c.bingVerification(), c.extraHead(), c.documentsNoindex());
        }
    }

    @GetMapping(SITE + "/seo")
    @Operation(summary = "Read the site's search and sharing tags", description = READS)
    @ApiResponse(responseCode = "200", description = "The tags.")
    public SeoDoc seo(@Parameter(description = SITE_ID) @PathVariable String siteId, Authentication authentication) {
        return SeoDoc.of(operations.seo(caller(authentication), siteId));
    }

    @PatchMapping(SITE + "/seo")
    @Operation(summary = "Change the site's search and sharing tags", description = "It applies on the next page, at once and "
            + "without review, whatever the site's editorial level: the `extraHead` too, HTML that goes into the head of "
            + "every page. `null` or an empty text goes back to the automatic value. Needs `CONFIGURE_SITE`. Written to the site's "
            + "audit log as `seo.changed` with the names of what changed.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(schema = @Schema(implementation = SeoDoc.class))))
    @ApiResponse(responseCode = "200", description = "The tags.")
    @ApiResponse(responseCode = "400", description = "`seo.invalid`, with the `field`; `request.unknown-field`, "
            + "`request.invalid-field`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public SeoDoc editSeo(@Parameter(description = SITE_ID) @PathVariable String siteId, @RequestBody PatchBody body,
                          @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false)
                          Boolean dryRun, Authentication authentication) {
        Caller caller = caller(authentication);
        operations.requireConfigurer(caller, siteId);
        JsonPatch patch = JsonPatch.of(body, "ogImage", "ogType", "twitterCard", "twitterSite", "googleVerification",
                "bingVerification", "extraHead", "documentsNoindex")
                .notNull("documentsNoindex");
        return SeoDoc.of(operations.editSeo(caller, siteId, new SeoEdit(patch.text("ogImage"), patch.text("ogType"),
                patch.text("twitterCard"), patch.text("twitterSite"), patch.text("googleVerification"),
                patch.text("bingVerification"), patch.text("extraHead"), patch.bool("documentsNoindex")),
                Mode.of(dryRun)));
    }

    // --- what pages may load ---

    @GetMapping(SITE + "/security-policy")
    @Operation(summary = "Read what the site's pages may load", description = "Whether the strict policy applies, and "
            + "the third-party hosts allowed. " + READS)
    @ApiResponse(responseCode = "200", description = "The policy.")
    public PolicyView policy(@Parameter(description = SITE_ID) @PathVariable String siteId,
                             Authentication authentication) {
        return operations.policy(caller(authentication), siteId);
    }

    /** The documented shape of a policy change. */
    @Schema(name = "SiteSecurityPolicyEditDoc", description = "A change of what the site's pages may load.")
    public record PolicyDoc(
            @Schema(description = "Whether the strict policy applies. Try the pages after switching it on: it blocks "
                    + "scripts and styles written inside them.") Boolean strict,
            @Schema(description = "The ids of the approved embed hosts to have on; all others go off, and an empty list "
                    + "or `null` switches off every one.", nullable = true)
            List<String> embedHosts) {
    }

    @PatchMapping(SITE + "/security-policy")
    @Operation(summary = "Change what the site's pages may load", description = "It applies on the next page. Only "
            + "hosts the platform approved can be switched on, and script hosts are the platform's to assign. Needs "
            + "`CONFIGURE_SITE`. Written to the site's audit log as `site.strict-policy-changed` and "
            + "`site.embeds-changed`.", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            content = @Content(schema = @Schema(implementation = PolicyDoc.class))))
    @ApiResponse(responseCode = "200", description = "The policy.")
    @ApiResponse(responseCode = "400", description = "`request.unknown-field`, `request.invalid-field`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`policy.unknown-host`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public PolicyView editPolicy(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                 @RequestBody PatchBody body,
                                 @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false)
                                 Boolean dryRun, Authentication authentication) {
        Caller caller = caller(authentication);
        operations.requireConfigurer(caller, siteId);
        JsonPatch patch = JsonPatch.of(body, "strict", "embedHosts")
                .notNull("strict");
        return operations.editPolicy(caller, siteId, patch.bool("strict"),
                patch.texts("embedHosts"),
                Mode.of(dryRun));
    }

    // --- maintenance ---

    @GetMapping(SITE + "/maintenance")
    @Operation(summary = "Read maintenance mode", description = "Needs `MAINTENANCE_MODE` or `READ_SITE_SETTINGS`. "
            + "Changes nothing.")
    @ApiResponse(responseCode = "200", description = "Maintenance mode.")
    public MaintenanceView maintenance(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                       Authentication authentication) {
        return operations.maintenance(caller(authentication), siteId);
    }

    /** The documented shape of a maintenance change. */
    @Schema(name = "SiteMaintenanceEditDoc", description = "A change of maintenance mode.")
    public record MaintenanceDoc(
            @Schema(description = "`true` to show visitors the maintenance page, `false` to show the site.") Boolean on,
            @Schema(description = "What the page says; `null` for the standard text.",
                    nullable = true) String message) {
    }

    @PatchMapping(SITE + "/maintenance")
    @Operation(summary = "Switch maintenance mode", description = "**While it is on, visitors get a 503 page instead of "
            + "the site.** It applies on the next request; the site's console and this API keep working. Needs "
            + "`MAINTENANCE_MODE`. Written to the site's audit log as `site.maintenance-changed`.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(schema = @Schema(implementation = MaintenanceDoc.class))))
    @ApiResponse(responseCode = "200", description = "Maintenance mode.")
    @ApiResponse(responseCode = "400", description = "`request.unknown-field`, `request.invalid-field`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public MaintenanceView editMaintenance(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                           @RequestBody PatchBody body,
                                           @Parameter(description = ApiSitesController.DRY_RUN)
                                           @RequestParam(required = false) Boolean dryRun,
                                           Authentication authentication) {
        Caller caller = caller(authentication);
        operations.checkMaintenance(caller, siteId);
        JsonPatch patch = JsonPatch.of(body, "on", "message")
                .notNull("on");
        return operations.editMaintenance(caller, siteId, patch.bool("on"), patch.text("message"), Mode.of(dryRun));
    }

    private static Caller caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
