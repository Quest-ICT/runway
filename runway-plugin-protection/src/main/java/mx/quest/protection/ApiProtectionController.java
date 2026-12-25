package mx.quest.protection;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import mx.quest.runway.api.AdminApi;
import mx.quest.runway.api.ApiAccess;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.JsonPatch;
import mx.quest.runway.api.PatchBody;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.Patch;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Login protection and the IP blocklist in the admin API: an adapter over {@link ProtectionOperations}, served by
 * the protection module that ships with Runway. Every change applies at once on the node that takes it, and within
 * seconds on the others of a cluster.
 */
@RestController
@AdminApi
@Tag(name = "Protection", description = "Login protection (honeypot, per-IP lockout, CAPTCHA) for the platform and "
        + "for each site, and the IP blocklist with the busiest rate-limit offenders. Changes apply at once; on a "
        + "cluster the other nodes take them over within seconds.")
public class ApiProtectionController {

    static final String APP = ApiPaths.APP + "/protection";
    static final String SITE = ApiPaths.SITES + "/{siteId}/protection";
    private static final String PROBLEM = ApiProblem.MEDIA_TYPE;
    private static final String DRY_RUN = "`true` to check and report without changing anything.";
    private static final String FORBIDDEN = "`auth.forbidden`: the token, or its issuer at the moment of the call, "
            + "lacks the permission named in the detail.";
    private static final String[] APP_FIELDS = {"honeypotEnabled", "maxAttempts", "windowSeconds", "lockoutSeconds",
            "captcha"};
    private static final String[] SITE_FIELDS = {"honeypotEnabled", "captcha"};
    private static final String[] CAPTCHA = {"enabled", "provider", "siteKey", "secretKey", "scoreThreshold"};

    private final ProtectionOperations operations;

    public ApiProtectionController(ProtectionOperations operations) {
        this.operations = operations;
    }

    @GetMapping(APP)
    @Operation(summary = "Read the platform's login protection", description = "The operator sign-in's honeypot, "
            + "per-IP lockout and CAPTCHA. The CAPTCHA secret is never returned: `secretSet` says whether one is "
            + "stored. Needs `protection|settings`, `MANAGE_PROTECTION` or `READ_SETTINGS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The settings.")
    @ApiResponse(responseCode = "403", description = FORBIDDEN, content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    public ProtectionOperations.AppProtectionView app(Authentication authentication) {
        return operations.app(caller(authentication));
    }

    /** The documented shape of a change. */
    @Schema(description = "A change of login protection. An absent field keeps its value.")
    public record ChangeDoc(
            @Schema(description = "The honeypot switch; `null` is off.", nullable = true) Boolean honeypotEnabled,
            @Schema(description = "Platform only. Failed sign-ins from one address that lock it out, 3 to 100; "
                    + "`null`, 0 or less is the default (5).", nullable = true) Integer maxAttempts,
            @Schema(description = "Platform only. The failure window in seconds, 10 to 86400; `null`, 0 or less is "
                    + "the default (300).", nullable = true) Integer windowSeconds,
            @Schema(description = "Platform only. The lockout in seconds, 1 to 86400; `null`, 0 or less is the "
                    + "default (900).", nullable = true) Integer lockoutSeconds,
            @Schema(description = "The CAPTCHA; each absent field keeps its value, and `null` keeps them all.",
                    nullable = true) CaptchaDoc captcha) {
    }

    /** The documented CAPTCHA fields. */
    public record CaptchaDoc(
            @Schema(description = "Whether sign-in requires it; `null` is off.", nullable = true) Boolean enabled,
            @Schema(description = "`recaptcha-v2` or `recaptcha-v3`; `null` is `recaptcha-v2`.", nullable = true)
            String provider,
            @Schema(description = "The public site key; `null` is empty.", nullable = true) String siteKey,
            @Schema(description = "Write-only. A new secret; absent, `null` or empty keeps the stored one.",
                    nullable = true) String secretKey,
            @Schema(description = "For `recaptcha-v3`, the lowest score accepted, 0.0 to 1.0.")
            Double scoreThreshold) {
    }

    @PatchMapping(APP)
    @Operation(summary = "Change the platform's login protection", description = "Changes the fields the body names; "
            + "the others keep their value. Applies to the next sign-in, no restart; on a cluster the other nodes "
            + "take it over within seconds. A lockout value outside its range is refused, and 0 or less is its "
            + "default. A change that does not name the secret keeps the stored one as it is, and needs no "
            + "encryption key. Needs `protection|settings` or `MANAGE_PROTECTION`. Written to the platform activity log as `protection.settings-changed` with the "
            + "changed fields' names, only when a field changed. With `dryRun=true` it checks and saves nothing.",
            requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = ChangeDoc.class))))
    @ApiResponse(responseCode = "200", description = "The settings after the change.")
    @ApiResponse(responseCode = "400", description = "`protection.invalid-lockout`, `protection.invalid-provider`, "
            + "`protection.invalid-score`, `request.unknown-field`, `request.invalid-field`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`settings.no-secret-key`: a new secret, and no encryption key "
            + "on the server to store it with.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ProtectionOperations.AppProtectionView updateApp(@RequestBody PatchBody body,
                                                            @Parameter(description = DRY_RUN) @RequestParam(
                                                                    required = false) Boolean dryRun,
                                                            Authentication authentication) {
        return operations.updateApp(caller(authentication), change(JsonPatch.of(body, APP_FIELDS)), Mode.of(dryRun));
    }

    @GetMapping(SITE)
    @Operation(summary = "Read a site's login protection", description = "The site sign-in's honeypot and CAPTCHA "
            + "(the per-IP lockout is the platform's). The secret is never returned. Needs `CONFIGURE_SITE` or "
            + "`READ_SITE_SETTINGS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The settings.")
    public ProtectionOperations.SiteProtectionView site(
            @Parameter(description = "The site's id; it must be the token's own site.") @PathVariable String siteId,
            Authentication authentication) {
        return operations.site(caller(authentication), siteId);
    }

    @PatchMapping(SITE)
    @Operation(summary = "Change a site's login protection", description = "Changes the honeypot and CAPTCHA fields "
            + "the body names. The lockout fields are refused here: the lockout is the platform's. Applies at once. "
            + "Needs `CONFIGURE_SITE`. Written to the site's audit log as `protection.settings-changed`, only when a "
            + "field changed. With `dryRun=true` it checks and saves nothing.", requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = ChangeDoc.class))))
    @ApiResponse(responseCode = "200", description = "The settings after the change.")
    @ApiResponse(responseCode = "400", description = "`request.unknown-field` (a lockout field), "
            + "`protection.invalid-provider`, `protection.invalid-score`.", content = @Content(mediaType = PROBLEM,
            schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`settings.no-secret-key`: a new secret, and no encryption key "
            + "on the server to store it with.", content = @Content(
            mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ProtectionOperations.SiteProtectionView updateSite(
            @Parameter(description = "The site's id; it must be the token's own site.") @PathVariable String siteId,
            @RequestBody PatchBody body,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        return operations.updateSite(caller(authentication), siteId, change(JsonPatch.of(body, SITE_FIELDS)),
                Mode.of(dryRun));
    }

    @GetMapping(APP + "/blocks")
    @Operation(summary = "Read the blocklist", description = "The busiest addresses at the rate limiter, the blocks "
            + "in force and the blocks that ended recently. `blocks` is a page: pass `next` as `?cursor=` for the "
            + "following one; `manualTotal` and `automaticTotal` count them all. The offenders, the automatic blocks "
            + "and the ended ones are those of the node that serves the call. Needs `protection|settings`, "
            + "`MANAGE_PROTECTION` or `READ_SETTINGS`. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The offenders and blocks.")
    @ApiResponse(responseCode = "400", description = "`request.invalid-parameter`: a bad limit or cursor.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ProtectionOperations.Blocks blocks(
            @Parameter(description = "`true` for the manual blocks only, `false` for the automatic ones only; left "
                    + "out, both.") @RequestParam(required = false) Boolean manual,
            @Parameter(description = "Page size of `blocks`, 1 to 500; default 500.")
            @RequestParam(required = false) Integer limit,
            @Parameter(description = "The `next` value of the previous page.") @RequestParam(required = false)
            String cursor, Authentication authentication) {
        return operations.blocks(caller(authentication), manual, limit, cursor);
    }

    /** The documented shape of a block. */
    @Schema(description = "An address or range to block.")
    public record BlockDoc(
            @Schema(description = "An IP address or range, such as `203.0.113.7`, `203.0.113.0/24` or "
                    + "`2001:db8::1`, in any written form.",
                    requiredMode = Schema.RequiredMode.REQUIRED) String ip,
            @Schema(description = "How long, in seconds; 0 until unblocked. Default 900.", nullable = true)
            Long seconds,
            @Schema(description = "Why, shown on the console; at most 500 characters.", nullable = true,
                    maxLength = ProtectionOperations.MAX_REASON) String reason) {
    }

    @PostMapping(APP + "/blocks")
    @Operation(summary = "Block an address", description = "Blocks an address or range at the edge: its requests are "
            + "refused before they reach any site. Kept across restarts; on a cluster the other nodes take it over "
            + "within seconds. When it cannot be stored it still applies on the node that took it, and the answer "
            + "says `unsaved`. The answer names the address in its canonical form. Refuses the caller's own address, "
            + "an allowlisted or loopback one, a malformed one, and a range covering every address alone or together "
            + "with the manual blocks in force. `MANAGE_PROTECTION` is needed for a range wider than /8 (IPv4) or /"
            + ProtectionOperations.WIDEST_IPV6_PREFIX + " (IPv6), and for one that brings the ranges in force past a "
            + "sixteenth of the IPv4 addresses or past a /24 of IPv6. At most " + ProtectionOperations.MAX_BLOCKS
            + " manual blocks, " + ProtectionOperations.MAX_RANGES + " of them ranges, are in force at once; "
            + "automatic blocks do not count. `reason` is at most " + ProtectionOperations.MAX_REASON
            + " characters. "
            + "Needs `protection|settings` or `MANAGE_PROTECTION`. Written to the platform activity log as "
            + "`protection.ip-blocked`. With `dryRun=true` it checks and blocks nothing.", requestBody =
            @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(
                    schema = @Schema(implementation = BlockDoc.class))))
    @ApiResponse(responseCode = "200", description = "The block.")
    @ApiResponse(responseCode = "400", description = "`protection.invalid-address`, `protection.invalid-duration`, "
            + "`protection.invalid-reason`.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = FORBIDDEN + " `protection.range-too-wide`: a range wider than "
            + "/8 (IPv4) or /" + ProtectionOperations.WIDEST_IPV6_PREFIX + " (IPv6) without `MANAGE_PROTECTION`. "
            + "`protection.coverage-too-wide`: without it, one that brings the ranges in force past a sixteenth of "
            + "the IPv4 addresses or past a /24 of IPv6.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "409", description = "`protection.refused`: your own address or an allowlisted one. "
            + "`protection.too-many-blocks`: the manual blocks in force are at their limit.",
            content = @Content(mediaType = PROBLEM, schema = @Schema(implementation = ApiProblem.class)))
    public ProtectionOperations.Block block(@RequestBody PatchBody body,
                                            @Parameter(description = DRY_RUN) @RequestParam(required = false)
                                            Boolean dryRun, Authentication authentication) {
        JsonPatch fields = JsonPatch.of(body, "ip", "seconds", "reason");
        Caller.Token caller = caller(authentication);
        Long seconds = fields.number("seconds").or(900L);
        return operations.block(caller, fields.text("ip").or(null), seconds == null ? 900L : seconds,
                fields.text("reason").or(null), caller.address(), Mode.of(dryRun));
    }

    @DeleteMapping(APP + "/blocks")
    @Operation(summary = "Unblock an address", description = "Removes the block for exactly this address or range, "
            + "however it is written. An IPv6 address without a block of its own names the automatic block of its /64 "
            + "network. On a cluster a manual block is lifted on the other nodes within seconds; an automatic one is "
            + "each node's own. Needs `protection|settings` or `MANAGE_PROTECTION`. Written to the platform activity log as "
            + "`protection.ip-unblocked`. With `dryRun=true` it reports and changes nothing.")
    @ApiResponse(responseCode = "200", description = "Whether a block was in force.")
    public ProtectionOperations.Unblocked unblock(
            @Parameter(description = "The address or range, in any written form.") @RequestParam String ip,
            @Parameter(description = DRY_RUN) @RequestParam(required = false) Boolean dryRun,
            Authentication authentication) {
        return operations.unblock(caller(authentication), ip, Mode.of(dryRun));
    }

    private static ProtectionOperations.Change change(JsonPatch patch) {
        Patch<JsonPatch> captcha = patch.object("captcha", CAPTCHA);
        JsonPatch c = captcha.set() ? captcha.value() : null;
        return new ProtectionOperations.Change(patch.bool("honeypotEnabled"), integer(patch.number("maxAttempts")),
                integer(patch.number("windowSeconds")), integer(patch.number("lockoutSeconds")),
                c == null ? Patch.keep() : c.bool("enabled"), c == null ? Patch.keep() : c.text("provider"),
                c == null ? Patch.keep() : c.text("siteKey"), c == null ? Patch.keep() : c.text("secretKey"),
                c == null ? Patch.keep() : c.decimal("scoreThreshold"));
    }

    private static Patch<Integer> integer(Patch<Long> value) {
        if (!value.set()) {
            return Patch.keep();
        }
        Long v = value.value();
        return Patch.of(v == null ? 0 : (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, v)));
    }

    private static Caller.Token caller(Authentication authentication) {
        return ApiAccess.operationCaller(authentication);
    }
}
