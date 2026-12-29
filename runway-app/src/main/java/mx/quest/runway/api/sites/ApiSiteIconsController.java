package mx.quest.runway.api.sites;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.api.StrictBody;
import mx.quest.runway.icon.SiteManifest;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.content.IconOperations;
import mx.quest.runway.ops.content.IconOperations.IconView;
import mx.quest.runway.ops.content.IconOperations.ManifestEdit;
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
 * A site's icons and web app manifest in the admin API: an adapter over {@link IconOperations}, which checks the
 * caller and writes the site's audit log. Site tokens only.
 */
@RestController
@Tag(name = "Site icons", description = "The icons browsers and phones show for a site, and its web app manifest. "
        + "Changes need `CONFIGURE_SITE`.")
public class ApiSiteIconsController {

    private static final String SITE_ID = ApiSitePagesController.SITE_ID;
    private static final String SLOT = "`svg-favicon`, `favicon-ico`, `apple-touch`, `icon-192` or `icon-512`.";
    private static final String BASE = ApiPaths.SITES + "/{siteId}/icons";
    private static final String MANIFEST = ApiPaths.SITES + "/{siteId}/manifest";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;

    private final IconOperations operations;
    private final SiteUploads uploads;

    public ApiSiteIconsController(IconOperations operations, SiteUploads uploads) {
        this.operations = operations;
        this.uploads = uploads;
    }

    /** The icons. */
    @Schema(name = "SiteIcons", description = "Every icon a site can have, whether it has it or not.")
    public record Icons(@Schema(description = "One entry per slot.") List<IconView> icons) {
    }

    @GetMapping(BASE)
    @Operation(summary = "List the site's icons", description = "Needs `CONFIGURE_SITE` or "
            + "`READ_SITE_SETTINGS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The icons.")
    public Icons list(@Parameter(description = SITE_ID) @PathVariable String siteId, Authentication authentication) {
        return new Icons(operations.list(ApiAccess.operationCaller(authentication), siteId));
    }

    /** An image as text. */
    @Schema(name = "SiteIconImage", description = "An icon's image.")
    public record IconImage(
            @Schema(description = "The slot and what it is served as.") IconView icon,
            @Schema(description = "The image's bytes, in Base64.") String base64) {
    }

    @GetMapping(BASE + "/{slot}")
    @Operation(summary = "Read an icon", description = "The image, in Base64. Needs `CONFIGURE_SITE` or "
            + "`READ_SITE_SETTINGS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The icon.")
    @ApiResponse(responseCode = "404", description = "`icon.not-found`, `icon.unknown-slot`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public IconImage read(@Parameter(description = SITE_ID) @PathVariable String siteId,
                          @Parameter(description = SLOT) @PathVariable String slot, Authentication authentication) {
        Caller caller = ApiAccess.operationCaller(authentication);
        return new IconImage(operations.get(caller, siteId, slot),
                Base64.getEncoder().encodeToString(operations.content(caller, siteId, slot)));
    }

    /** An image to put in a slot. */
    @StrictBody
    @Schema(name = "SiteIconBody", description = "An image for one slot.")
    public record IconBody(@Schema(description = "The image's bytes, in Base64; at most 256 KiB before encoding, "
            + "unless the server is set otherwise.", requiredMode = Schema.RequiredMode.REQUIRED) String base64) {
    }

    @PutMapping(BASE + "/{slot}")
    @Operation(summary = "Set an icon", description = "Replaces the slot's image. It is stored as it is: send one of "
            + "the slot's media type and size, or generate every icon from one SVG instead. Needs `CONFIGURE_SITE`. "
            + "Written to the site's audit log as `icon.uploaded`.")
    @ApiResponse(responseCode = "200", description = "The icon.")
    @ApiResponse(responseCode = "400", description = "`icon.invalid-base64`, `icon.empty`, "
            + "`request.unknown-field`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`icon.unknown-slot`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`icon.not-writable`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`icon.too-large`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public IconView store(@Parameter(description = SITE_ID) @PathVariable String siteId,
                          @Parameter(description = SLOT) @PathVariable String slot, @RequestBody IconBody body,
                          @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                          Authentication authentication) {
        Caller caller = ApiAccess.operationCaller(authentication);
        operations.check(caller, siteId);
        byte[] image;
        try {
            image = Base64.getDecoder().decode(body.base64() == null ? "" : body.base64());
        } catch (IllegalArgumentException e) {
            throw new OperationException(OperationException.Kind.INVALID, "icon.invalid-base64",
                    "`base64` is not Base64.", "base64", Map.of());
        }
        return operations.store(caller, siteId, slot, image, Mode.of(dryRun));
    }

    /** An SVG to draw every icon from. */
    @StrictBody
    @Schema(name = "SiteIconsGenerateBody", description = "The SVG image to draw every icon from: as `svg` or as an "
            + "`uploadId`, not both.")
    public record GenerateBody(
            @Schema(description = "The SVG document.") String svg,
            @Schema(description = "The completed upload of kind `icon-svg` that holds it.") String uploadId) {
    }

    @PostMapping(BASE + "/generate")
    @Operation(summary = "Generate every icon from an SVG", description = "Draws the five icons from one image and "
            + "replaces those the site has. Needs `CONFIGURE_SITE`. Written to the site's audit log as "
            + "`icon.generated`.")
    @ApiResponse(responseCode = "200", description = "The icons.", content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = Icons.class)))
    @ApiResponse(responseCode = "400", description = "`icon.empty`, `request.one-source`, "
            + "`request.unknown-field`, `upload.wrong-kind`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`upload.not-found`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`upload.not-complete`, `icon.not-writable`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`icon.invalid-svg`; `icon.too-large`: the image, or an "
            + "icon drawn from it, is over the limit, and no icon was changed.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> generate(
            @Parameter(description = SITE_ID) @PathVariable String siteId, @RequestBody GenerateBody body,
            @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            @Parameter(description = ApiSitesController.KEY) @RequestHeader(name = "Idempotency-Key", required = false)
            String key, Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = ApiAccess.operationCaller(authentication);
        operations.check(caller, siteId);
        Mode mode = Mode.of(dryRun);
        byte[] svg = body.svg() == null ? null : body.svg().getBytes(StandardCharsets.UTF_8);
        return uploads.store(caller, siteId, request, key, body, mode, body.uploadId(), "icon-svg", svg, "svg",
                file -> ResponseEntity.ok(new Icons(operations.generate(caller, siteId, file, mode))));
    }

    @DeleteMapping(BASE + "/{slot}")
    @Operation(summary = "Delete an icon", description = "Needs `CONFIGURE_SITE`. Written to the site's audit log as "
            + "`icon.deleted`.")
    @ApiResponse(responseCode = "200", description = "Deleted; the empty slot.")
    @ApiResponse(responseCode = "404", description = "`icon.not-found`, `icon.unknown-slot`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public IconView delete(@Parameter(description = SITE_ID) @PathVariable String siteId,
                           @Parameter(description = SLOT) @PathVariable String slot,
                           @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                           Authentication authentication) {
        return operations.delete(ApiAccess.operationCaller(authentication), siteId, slot, Mode.of(dryRun));
    }

    /** The manifest's fields. */
    @Schema(name = "SiteManifestDoc", description = "The web app manifest: how a phone shows the site when someone "
            + "adds it to the home screen. `null` where the site sets nothing.")
    public record ManifestDoc(
            @Schema(description = "The full name.", nullable = true) String name,
            @Schema(description = "The name under the icon.", nullable = true) String shortName,
            @Schema(description = "What the site is.", nullable = true) String description,
            @Schema(description = "The colour of the browser's bars, as `#rrggbb`.", nullable = true)
            String themeColor,
            @Schema(description = "The colour shown while the site opens, as `#rrggbb`.", nullable = true)
            String backgroundColor,
            @Schema(description = "`fullscreen`, `standalone`, `minimal-ui` or `browser`.", nullable = true)
            String display,
            @Schema(description = "The language of the texts above, as a tag such as `es`.", nullable = true)
            String lang) {

        static ManifestDoc of(SiteManifest m) {
            return new ManifestDoc(m.name(), m.shortName(), m.description(), m.themeColor(), m.backgroundColor(),
                    m.display(), m.lang());
        }
    }

    @GetMapping(MANIFEST)
    @Operation(summary = "Read the web app manifest", description = "Needs `CONFIGURE_SITE` or "
            + "`READ_SITE_SETTINGS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The manifest.")
    public ManifestDoc manifest(@Parameter(description = SITE_ID) @PathVariable String siteId, Authentication authentication) {
        return ManifestDoc.of(operations.manifest(ApiAccess.operationCaller(authentication), siteId));
    }

    @PatchMapping(MANIFEST)
    @Operation(summary = "Change the web app manifest", description = "An absent field keeps its value; `null` or an "
            + "empty text clears it. Needs `CONFIGURE_SITE`. Written to the site's audit log as `manifest.changed`.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    content = @Content(schema = @Schema(implementation = ManifestDoc.class))))
    @ApiResponse(responseCode = "200", description = "The manifest.")
    @ApiResponse(responseCode = "400", description = "`manifest.invalid`, with the `field`; "
            + "`request.unknown-field`, `request.invalid-field`.",
            content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ManifestDoc editManifest(@Parameter(description = SITE_ID) @PathVariable String siteId,
                                    @RequestBody PatchBody body,
                                    @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                    Authentication authentication) {
        Caller caller = ApiAccess.operationCaller(authentication);
        operations.check(caller, siteId);
        JsonPatch patch = JsonPatch.of(body, "name", "shortName", "description", "themeColor", "backgroundColor",
                "display", "lang");
        return ManifestDoc.of(operations.editManifest(caller, siteId, new ManifestEdit(patch.text("name"),
                patch.text("shortName"), patch.text("description"), patch.text("themeColor"),
                patch.text("backgroundColor"), patch.text("display"), patch.text("lang")), Mode.of(dryRun)));
    }
}
