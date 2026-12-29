package mx.quest.runway.api.sites;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.extensions.Extension;
import io.swagger.v3.oas.annotations.extensions.ExtensionProperty;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiDescriptionConfig;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.content.MessageOperations;
import mx.quest.runway.ops.content.MessageOperations.Changed;
import mx.quest.runway.ops.content.MessageOperations.Message;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A site's messages in the admin API: an adapter over {@link MessageOperations}, which checks the caller and writes
 * the site's audit log. Site tokens only.
 */
@RestController
@Tag(name = "Site messages", description = "The texts a site's templates show, in each of its languages. A change "
        + "shows at once and without review, whatever the site's editorial level. Every call needs `CONFIGURE_SITE`.")
public class ApiSiteMessagesController {

    private static final String SITE_ID = ApiSitePagesController.SITE_ID;
    private static final String BASE = ApiPaths.SITES + "/{siteId}/messages";

    private final MessageOperations operations;

    public ApiSiteMessagesController(MessageOperations operations) {
        this.operations = operations;
    }

    @GetMapping(BASE)
    @Operation(summary = "List the site's messages", description = "By key. Needs `CONFIGURE_SITE`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "A page of messages.")
    public ApiPage<Message> list(
            @Parameter(description = SITE_ID) @PathVariable String siteId,
            @Parameter(description = "Only keys that start with this, such as `nav.`.")
            @RequestParam(required = false) String prefix,
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        List<Message> all = operations.list(ApiAccess.operationCaller(authentication), siteId);
        return ApiPage.after(prefix == null ? all : all.stream().filter(m -> m.key().startsWith(prefix)).toList(),
                Message::key, limit, cursor);
    }

    /** The documented shape of a change. */
    @Schema(name = "SiteMessagesEditDoc", description = "Which texts change; everything not named stays.")
    public record EditDoc(
            @Schema(description = "Texts to set: for each key, an object of language tags to texts, as in "
                    + "`{\"nav.home\": {\"en\": \"Home\", \"es\": \"Inicio\"}}`. A key that does not exist is "
                    + "created. An empty text or `null` clears that language only.",
                    extensions = @Extension(properties =
                    @ExtensionProperty(name = ApiDescriptionConfig.NULL_VALUES, value = "true")))
            Map<String, Map<String, String>> set,
            @Schema(description = "Keys to remove from every language.") List<String> remove) {
    }

    @PatchMapping(BASE)
    @Operation(summary = "Change messages", description = "Sets, clears and removes single texts. Two callers who "
            + "change different texts do not disturb each other. Needs `CONFIGURE_SITE`. Written to the site's audit "
            + "log as `messages.changed`.", requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            content = @Content(schema = @Schema(implementation = EditDoc.class))))
    @ApiResponse(responseCode = "200", description = "How much was changed; texts that already were so are not counted.")
    @ApiResponse(responseCode = "400", description = "`messages.invalid-locale`, `messages.invalid`, "
            + "`messages.too-many`, `request.unknown-field`, `request.invalid-field`.", content = @Content(
            mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public Changed edit(@Parameter(description = SITE_ID) @PathVariable String siteId, @RequestBody PatchBody body,
                        @Parameter(description = ApiSitesController.DRY_RUN) @RequestParam(required = false)
                        Boolean dryRun, Authentication authentication) {
        Caller caller = ApiAccess.operationCaller(authentication);
        operations.check(caller, siteId);
        JsonPatch patch = JsonPatch.of(body, "set", "remove").notNull("set", "remove");
        return operations.edit(caller, siteId, patch.textMaps("set").or(Map.of()),
                new LinkedHashSet<>(patch.texts("remove").or(List.of())), Mode.of(dryRun));
    }
}
