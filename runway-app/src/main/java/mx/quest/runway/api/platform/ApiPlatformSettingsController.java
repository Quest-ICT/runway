package mx.quest.runway.api.platform;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.api.idempotency.IdempotencyService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.platform.PlatformSettingsOperations;
import mx.quest.runway.web.RequestPaths;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The platform settings of the admin API ({@code /__api/v1/app/settings}): an adapter over
 * {@link PlatformSettingsOperations}, which checks the caller and holds every rule.
 */
@RestController
@Tag(name = "Platform settings", description = "The default site, password strength, node name, response "
        + "compression and the platform mail account (Settings → Platform settings on the console).")
public class ApiPlatformSettingsController {

    static final String PROBLEM = ApiProblem.MEDIA_TYPE;
    static final String DRY_RUN = "`true` to check and report without changing anything.";
    static final String KEY = "Optional. A client-chosen key of 8 to 128 letters, digits, `.`, `_`, `:` or `-`; a "
            + "retry with the same key replays the first answer instead of acting twice.";
    static final String FORBIDDEN = "`auth.forbidden`: the token, or its issuer at the moment of the call, lacks the "
            + "permission named in the detail.";

    private static final String[] FIELDS = {"defaultSiteId", "passwordStrength", "nodeName", "compression", "smtp"};
    private static final String[] COMPRESSION = {"enabled", "brotli", "gzip"};
    private static final String[] SMTP = {"host", "port", "auth", "username", "password", "from", "starttls", "ssl",
            "authMethod", "oauthTokenUrl", "oauthClientId", "oauthClientSecret", "oauthScope"};

    private final PlatformSettingsOperations settings;
    private final IdempotencyService idempotency;

    public ApiPlatformSettingsController(PlatformSettingsOperations settings, IdempotencyService idempotency) {
        this.settings = settings;
        this.idempotency = idempotency;
    }

    @GetMapping(ApiPaths.APP + "/settings")
    @Operation(summary = "Read the platform settings", description = "Returns the default site, the password "
            + "strength, the node name, response compression as this node runs it (with any switch the server itself "
            + "sets, and where), and the platform mail account. Secrets are never returned: `passwordSet` and "
            + "`oauthClientSecretSet` say whether one is stored. Needs `READ_SETTINGS` or `CONFIGURE_PLATFORM`. "
            + "Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The settings.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public PlatformSettingsOperations.SettingsView read(Authentication authentication) {
        return settings.read(caller(authentication));
    }

    /** The documented shape of a settings change. */
    @Schema(description = "A change of the platform settings. An absent field keeps its value.")
    public record SettingsPatchDoc(
            @Schema(description = "The catch-all site's id; `null` for none. Applies at once.", nullable = true)
            String defaultSiteId,
            @Schema(description = "`STANDARD` or `HIGH`; `null` for the server's default. Applies to new password "
                    + "hashes after the next restart.", nullable = true) String passwordStrength,
            @Schema(description = "This node's name; `null` for `runway.node.name`, else the host name.",
                    nullable = true) String nodeName,
            @Schema(description = "Response compression switches; each absent one keeps its value, `null` returns "
                    + "it to the server's default, and `\"compression\": null` returns all three. A value for a switch "
                    + "the server itself sets is refused (`settings.locked-by-host`). Applies at once.",
                    nullable = true) CompressionDoc compression,
            @Schema(description = "The platform mail account; each absent field keeps its value. `null` removes the "
                    + "account, its secrets included. Applies at once.", nullable = true) SmtpDoc smtp) {
    }

    /** The documented compression switches. */
    public record CompressionDoc(
            @Schema(description = "The master switch.", nullable = true) Boolean enabled,
            @Schema(description = "Brotli.", nullable = true) Boolean brotli,
            @Schema(description = "gzip.", nullable = true) Boolean gzip) {
    }

    /** The documented mail account fields. */
    public record SmtpDoc(
            @Schema(description = "The mail server's host name.", nullable = true) String host,
            @Schema(description = "Its port, 1 to 65535; `null` for the default of the chosen TLS mode.",
                    nullable = true) Integer port,
            @Schema(description = "Whether Runway signs in.", nullable = true) Boolean auth,
            @Schema(description = "The sign-in user name.", nullable = true) String username,
            @Schema(description = "Write-only. A new password; absent, `null` or empty keeps the stored one, as long as "
                    + "host, port and username stay the same (otherwise it is dropped and listed in `cleared`).",
                    nullable = true) String password,
            @Schema(description = "The From address of every platform message.", nullable = true) String from,
            @Schema(description = "Upgrade the connection with STARTTLS.", nullable = true) Boolean starttls,
            @Schema(description = "TLS from the start (port 465).", nullable = true) Boolean ssl,
            @Schema(description = "`password` or `oauth2`.", nullable = true) String authMethod,
            @Schema(description = "The OAuth2 token endpoint: `https`, or `http` to loopback.", nullable = true)
            String oauthTokenUrl,
            @Schema(description = "The OAuth2 client ID.", nullable = true) String oauthClientId,
            @Schema(description = "Write-only. A new OAuth2 client secret; absent, `null` or empty keeps the stored "
                    + "one, as long as the token endpoint and client ID (and for an OAuth2 account the host, port and "
                    + "scope) stay the same.", nullable = true) String oauthClientSecret,
            @Schema(description = "The OAuth2 scope, such as `https://outlook.office365.com/.default`.",
                    nullable = true) String oauthScope) {
    }

    @PatchMapping(ApiPaths.APP + "/settings")
    @Operation(summary = "Change the platform settings", description = "Changes the fields the body names; the "
            + "others keep their value. One atomic change, so a save made at the same moment elsewhere is not lost. "
            + "A stored mail secret follows its server: it is kept only while the settings that say where it is sent "
            + "stay the same, and otherwise dropped and listed in `cleared`. Needs `CONFIGURE_PLATFORM`. Changing the "
            + "mail account other than its password or client secret also needs `SET_CREDENTIALS`, since "
            + "password-reset links travel through it: it cancels the links already sent, and the application "
            + "superadmin's own account is mailed none until they confirm the new account in the console "
            + "(`mailChangedBy` says who changed it). Changing `defaultSiteId` also needs `MANAGE_TENANCIES` "
            + "(`site.link-origin`). Written to "
            + "the platform activity log as `platform.settings-changed`, with the names of the changed settings and "
            + "never a value. With `dryRun=true` it checks everything and reports `changed` without saving.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = SettingsPatchDoc.class))))
    @ApiResponse(responseCode = "200", description = "What changed, and the settings now.")
    @ApiResponse(responseCode = "400", description = "`settings.invalid` (the field is named), "
            + "`request.unknown-field`, `request.invalid-field`, `request.malformed-body`.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`settings.locked-by-host`: the server itself sets that "
            + "switch; `settings.no-secret-key`: a secret cannot be stored without `runway.security.secret-key`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public PlatformSettingsOperations.Saved update(@RequestBody PatchBody body,
                                                   @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                                   Boolean dryRun, Authentication authentication) {
        JsonPatch patch = JsonPatch.of(body, FIELDS);
        Patch<JsonPatch> compression = patch.object("compression", COMPRESSION);
        JsonPatch switches = compression.set() ? compression.value() : null;
        boolean allDefault = compression.set() && compression.value() == null; // "compression": null
        Patch<JsonPatch> smtp = patch.object("smtp", SMTP);
        Patch<PlatformSettingsOperations.SmtpChange> mail = !smtp.set() ? Patch.keep()
                : smtp.value() == null ? Patch.of(null) : Patch.of(smtp(smtp.value()));
        PlatformSettingsOperations.Change change = new PlatformSettingsOperations.Change(patch.text("defaultSiteId"),
                patch.text("passwordStrength"), patch.text("nodeName"), sw(switches, allDefault, "enabled"),
                sw(switches, allDefault, "brotli"), sw(switches, allDefault, "gzip"), mail);
        return settings.update(caller(authentication), change, Mode.of(dryRun));
    }

    /**
     * A compression switch: absent when the body names no {@code compression} or that switch; {@code null} (the
     * server's default) for every switch when the body sends {@code "compression": null}.
     */
    private static Patch<Boolean> sw(JsonPatch switches, boolean allDefault, String name) {
        if (allDefault) {
            return Patch.of(null);
        }
        return switches == null ? Patch.keep() : switches.bool(name);
    }

    private static PlatformSettingsOperations.SmtpChange smtp(JsonPatch smtp) {
        Patch<Long> port = smtp.number("port");
        Patch<Integer> narrowed = !port.set() ? Patch.keep() : port.value() == null ? Patch.of(null)
                : Patch.of(port.value() < 0 || port.value() > 65535 ? -1 : port.value().intValue());
        return new PlatformSettingsOperations.SmtpChange(smtp.text("host"), narrowed, smtp.bool("auth"),
                smtp.text("username"), smtp.text("password"), smtp.text("from"), smtp.bool("starttls"),
                smtp.bool("ssl"), smtp.text("authMethod"), smtp.text("oauthTokenUrl"), smtp.text("oauthClientId"),
                smtp.text("oauthClientSecret"), smtp.text("oauthScope"));
    }

    /** The documented shape of a mail test. */
    @Schema(description = "Where to send the test message.")
    public record TestEmailDoc(
            @Schema(description = "The recipient; absent or empty sends it to the account's From address.",
                    nullable = true) String to) {
    }

    @PostMapping(ApiPaths.APP + "/settings/test-email")
    @Operation(summary = "Send a test message", description = "Sends a diagnostic message through the platform mail "
            + "account, to `to` or to the account's From address, and says whether the mail server accepted it. "
            + "Needs `CONFIGURE_PLATFORM`. Written to the platform activity log as `platform.test-email` with the "
            + "recipient. With `dryRun=true` it checks that an account is configured and that the "
            + "recipient is one address, and sends nothing: only sending tells whether the mail server accepts it.",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = false, content = @Content(
                    schema = @Schema(implementation = TestEmailDoc.class))))
    @ApiResponse(responseCode = "200", description = "Sent, or for a dry run, would be sent.", content = @Content(
            mediaType = "application/json", schema = @Schema(
                    implementation = PlatformSettingsOperations.TestEmailSent.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`mail.not-configured`: set the account's host and From "
            + "address first.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "422", description = "`mail.token-failed`: no OAuth2 token could be had; "
            + "`mail.send-failed`: the recipient is not one address, or the mail server refused the message or could "
            + "not be reached. The detail says why.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ResponseEntity<?> testEmail(@RequestBody(required = false) PatchBody body,
                                       @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                       Boolean dryRun,
                                       @Parameter(description = KEY) @RequestHeader(name = "Idempotency-Key",
                                               required = false) String idempotencyKey,
                                       Authentication authentication, HttpServletRequest request) {
        Caller.Token caller = caller(authentication);
        boolean sent = body != null && body.node() != null && !body.node().isNull();
        String to = sent ? JsonPatch.of(body, "to").text("to").or(null) : null;
        Mode mode = Mode.of(dryRun);
        Map<String, Object> echo = new LinkedHashMap<>();
        echo.put("to", to);
        echo.put("dryRun", mode == Mode.DRY_RUN);
        return idempotency.run(caller.principal().tokenId(), "POST", RequestPaths.normalized(request),
                idempotencyKey, echo, () -> ResponseEntity.ok(settings.testEmail(caller, to, mode)));
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
