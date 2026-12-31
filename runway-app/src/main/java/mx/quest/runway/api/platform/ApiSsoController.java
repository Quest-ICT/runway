package mx.quest.runway.api.platform;


import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPage;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.signin.SsoOperations;
import mx.quest.runway.ops.signin.SsoOperations.CreationView;
import mx.quest.runway.ops.signin.SsoOperations.ProviderView;

/** The sign-in providers: an adapter over {@link SsoOperations}. */
@RestController
@Tag(name = "Single sign-on", description = "The OpenID Connect providers people may sign in to the consoles through, and "
        + "what each console does with them (Settings → Single sign-on). Only the platform decides both. It does not "
        + "concern API tokens.")
public class ApiSsoController {

    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;
    private static final String BASE = ApiPaths.APP + "/sso";
    private static final String ID = "The provider's id: lowercase letters, digits and dashes, up to 40.";
    private static final String DRY_RUN = ApiPlatformSettingsController.DRY_RUN;
    private static final String FORBIDDEN = ApiPlatformSettingsController.FORBIDDEN;
    private static final String WRITE = "Needs `CONFIGURE_PLATFORM` and `SET_CREDENTIALS`. While a console has a rule that "
            + "makes accounts it also needs what making such an account by hand needs: `MANAGE_APP_USERS` and the tier's "
            + "own permissions for the platform console, `MANAGE_TENANT_MASTERS` for a site. ";

    private static final String NAMES = "Which sites use a provider is shown only with `VIEW_TENANCIES` or "
            + "`MANAGE_SITE_HOSTS`; `siteCount` tells everyone how many. ";
    private static final String UNREADABLE = "`sso.not-stored`: the stored settings cannot be read, so nobody signs in "
            + "through a provider now and passwords are accepted everywhere. The server's log says why.";
    private static final String INVALID = "`sso.invalid` (the field is named, such as `create.role`), "
            + "`request.unknown-field`, `request.invalid-field`, `request.malformed-body`.";

    private final SsoOperations operations;

    public ApiSsoController(SsoOperations operations) {
        this.operations = operations;
    }

    @GetMapping(BASE)
    @Operation(summary = "List the sign-in providers", description = "Lists the providers in the order they were added. "
            + "Needs `READ_SETTINGS` or `CONFIGURE_PLATFORM`. " + NAMES + "A client secret is never shown. Changes "
            + "nothing.")
    @ApiResponse(responseCode = "200", description = "A page of providers.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = UNREADABLE, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ApiPage<ProviderView> listSignInProviders(
            @Parameter(description = "Page size, 1 to 500; default 50.") @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return ApiPage.of(operations.list(ApiAccess.operationCaller(authentication)), ProviderView::id, limit, cursor);
    }

    @GetMapping(BASE + "/{id}")
    @Operation(summary = "Read a sign-in provider", description = "Needs `READ_SETTINGS` or `CONFIGURE_PLATFORM`. "
            + NAMES + "A client secret is never shown. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The provider.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`sso.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = UNREADABLE, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ProviderView signInProvider(@Parameter(description = ID) @PathVariable String id, Authentication authentication) {
        return operations.get(ApiAccess.operationCaller(authentication), id);
    }

    /** The documented shape of a provider to save. */
    @Schema(name = "SsoProviderDoc", description = "A sign-in provider. A field left out keeps its value. A new "
            + "provider needs `issuer`, `clientId` and `clientSecret`.")
    public record ProviderDoc(
            @Schema(description = "What the button says after \"Continue with\", up to 80 characters; the id for a new "
                    + "provider that sends none.") String name,
            @Schema(description = "The issuer, exactly as the provider's tokens spell it, such as "
                    + "`https://login.microsoftonline.com/<tenant id>/v2.0` or `https://accounts.google.com`.")
            String issuer,
            @Schema(description = "The client id the provider gave Runway.") String clientId,
            @Schema(description = "The client secret. Needed for a new provider, and again with a new issuer or client "
                    + "id. An empty text keeps the stored one, as leaving it out does; to stop using a secret, switch the "
                    + "provider off or remove it. Write-only.") String clientSecret,
            @Schema(description = "Whether anybody can sign in through it; `true` for a new one.") Boolean enabled,
            @Schema(description = "Whether the provider asks for a second factor itself. That is then enough on a console "
                    + "that requires one; an account that has Runway's own is still asked for it.")
            Boolean checksSecondFactor) {
    }

    @PutMapping(BASE + "/{id}")
    @Operation(summary = "Save a sign-in provider", description = "Adds a provider under `id`, or changes it. A new one "
            + "reaches no console until one is told to use it. Links people made belong to the issuer: with another issuer "
            + "none of them counts. Changes that store no new secret, such as switching it off, work also while the "
            + "server has no secret key. " + WRITE + "Written to the platform activity log as `platform.sso-provider-saved`. "
            + "With `dryRun=true` it checks and saves nothing.", requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = ProviderDoc.class))))
    @ApiResponse(responseCode = "200", description = "The provider as saved.")
    @ApiResponse(responseCode = "400", description = INVALID,
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN + " `user.tier-not-allowed`: the platform console's rule gives "
            + "a tier you may not.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`sso.no-key`: there is a secret to store and the server has no "
            + "`runway.security.secret-key`; `sso.too-many`; `sso.not-stored`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ProviderView saveSignInProvider(@Parameter(description = ID) @PathVariable String id, @RequestBody PatchBody body,
                             @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                             Authentication authentication) {
        Caller caller = ApiAccess.operationCaller(authentication);
        operations.requireWriter(caller);
        JsonPatch fields = JsonPatch.of(body, "name", "issuer", "clientId", "clientSecret", "enabled", "checksSecondFactor")
                .notNull("name", "issuer", "clientId", "clientSecret", "enabled", "checksSecondFactor");
        return operations.save(caller, id, fields.text("name"), fields.text("issuer"),
                fields.text("clientId"), fields.text("clientSecret"), fields.bool("enabled"),
                fields.bool("checksSecondFactor"), Mode.of(dryRun));
    }

    @DeleteMapping(BASE + "/{id}")
    @Operation(summary = "Remove a sign-in provider", description = "Nobody can sign in through it any more, sessions made "
            + "through it end on their next request, and consoles that required it accept passwords again. Needs "
            + "`CONFIGURE_PLATFORM` and `SET_CREDENTIALS`. Written to the platform activity log as "
            + "`platform.sso-provider-removed`. With `dryRun=true` it checks that it exists and removes nothing.")
    @ApiResponse(responseCode = "200", description = "Removed; the provider as it was.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`sso.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`sso.not-stored`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ProviderView removeSignInProvider(@Parameter(description = ID) @PathVariable String id,
                               @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                               Authentication authentication) {
        return operations.remove(ApiAccess.operationCaller(authentication), id, Mode.of(dryRun));
    }

    /** The documented shape of a console's use. */
    @Schema(name = "SsoUseDoc", description = "What a console does with a provider. It replaces what was set before: a field "
            + "left out is `false`, and without any the console no longer uses the provider.")
    public record UseDoc(
            @Schema(description = "Whether people sign in to the console through the provider.") Boolean signIn,
            @Schema(description = "Whether the console refuses passwords, all but the pinned superadmin's on the platform "
                    + "console. On a site nobody's password works then, a site superadmin's neither.") Boolean required,
            @Schema(description = "For a site: whether its plugins may use the provider for accounts of their own.")
            Boolean plugins,
            @Schema(description = "Who gets an account at the first sign-in; `null` or left out for nobody.",
                    nullable = true) CreationDoc create) {
    }

    /** The documented shape of a rule. */
    @Schema(name = "SsoCreationDoc", description = "Whoever has this value in this claim of the provider's token gets an "
            + "account, and must still have it at every later sign-in.")
    public record CreationDoc(
            @Schema(description = "The claim, such as `groups`, `roles`, or `hd` for Google's organization.") String claim,
            @Schema(description = "The value, compared exactly.") String value,
            @Schema(description = "The access tier: `SYSTEMADMIN` or `SYSTEMOPERATOR` on the platform console, `ADMIN` or "
                    + "`OPERATOR` on a site.") String role) {
    }

    @PutMapping(BASE + "/{id}/platform")
    @Operation(summary = "Set what the platform console does with a provider", description = WRITE + "Written to the "
            + "platform activity log as `platform.sso-use-changed`. With `dryRun=true` it checks and changes nothing.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = UseDoc.class))))
    @ApiResponse(responseCode = "200", description = "The provider as it is now.")
    @ApiResponse(responseCode = "400", description = INVALID,
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN + " `user.tier-not-allowed` (field `create.role`): the rule gives a "
            + "tier you may not.", content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`sso.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`sso.not-stored`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ProviderView platformSignInProviderUse(@Parameter(description = ID) @PathVariable String id, @RequestBody PatchBody body,
                                 @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                                 Authentication authentication) {
        return use(id, null, body, dryRun, authentication);
    }

    @PutMapping(BASE + "/{id}/sites/{siteId}")
    @Operation(summary = "Set what a site does with a provider", description = WRITE + "Written to the platform activity log "
            + "as `platform.sso-use-changed`. With `dryRun=true` it checks and changes nothing.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = UseDoc.class))))
    @ApiResponse(responseCode = "200", description = "The provider as it is now.")
    @ApiResponse(responseCode = "400", description = INVALID,
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN + " The provider's rules on other consoles count too: "
            + "`user.tier-not-allowed` when the platform console's gives a tier you may not.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`sso.not-found`, `site.not-found`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`sso.not-stored`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ProviderView siteSignInProviderUse(@Parameter(description = ID) @PathVariable String id,
                             @Parameter(description = "The site's id.") @PathVariable String siteId,
                             @RequestBody PatchBody body,
                             @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
                             Authentication authentication) {
        return use(id, siteId, body, dryRun, authentication);
    }

    private ProviderView use(String id, String siteId, PatchBody body, Boolean dryRun, Authentication authentication) {
        Caller caller = ApiAccess.operationCaller(authentication);
        operations.requireWriter(caller);
        JsonPatch fields = JsonPatch.of(body, "signIn", "required", "plugins", "create")
                .notNullReplacing("signIn", "required", "plugins");
        JsonPatch rule = fields.object("create", "claim", "value", "role").or(null);
        CreationView create = rule == null ? null : creation(rule.notNullReplacing("claim", "value", "role"));
        return operations.use(caller, id, siteId, fields.bool("signIn").or(false),
                fields.bool("required").or(false), create, fields.bool("plugins").or(false), Mode.of(dryRun));
    }

    private static CreationView creation(JsonPatch rule) {
        return new CreationView(rule.text("claim").or(null), rule.text("value").or(null), rule.text("role").or(null));
    }

    /** What a check found. */
    @Schema(name = "SsoCheck", description = "Whether the provider can be used, as far as it can be told without somebody "
            + "signing in.")
    public record Check(
            @Schema(description = "Whether the provider's configuration and keys can be read and used.") boolean usable,
            @Schema(description = "What is wrong; `null` when nothing is.", nullable = true) String problem) {
    }

    @PostMapping(BASE + "/{id}/check")
    @Operation(summary = "Check a sign-in provider", description = "Asks the provider for its configuration and keys now. It "
            + "does not tell whether the client id and secret are right: only a sign-in does. Needs `CONFIGURE_PLATFORM` "
            + "and `SET_CREDENTIALS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The result, also when the provider cannot be used.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "404", description = "`sso.not-found`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = UNREADABLE, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public Check checkSignInProvider(@Parameter(description = ID) @PathVariable String id, Authentication authentication) {
        return operations.check(ApiAccess.operationCaller(authentication), id)
                .map(found -> new Check(false, found.detail())).orElseGet(() -> new Check(true, null));
    }
}
