package mx.quest.runway.api.token;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.authz.TokenPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Lets a token read its own identity and permissions: the first call an agent makes to learn what it may do. Any
 * valid token may call it, in its own realm.
 */
@RestController
@Tag(name = "Token", description = "The calling token itself.")
public class ApiTokenSelfController {

    private final ApiTokenStore store;

    public ApiTokenSelfController(ApiTokenStore store) {
        this.store = store;
    }

    /** The calling token, as the API describes it. */
    @Schema(name = "TokenSelf", description = "The calling token: who it is, what it may do, and until when.")
    public record TokenSelf(
            @Schema(description = "The token's public id, as in its string and in audit lines.",
                    example = "7Hq2mXv9Rk4p") String id,
            @Schema(description = "The label it was issued with.", example = "site-refresh-node1") String name,
            @Schema(description = "`platform` for a platform token, `site` for a site token.",
                    allowableValues = {"platform", "site"}) String realm,
            @Schema(description = "The site a site token belongs to; absent for a platform token.",
                    example = "default") String site,
            @Schema(description = "The permission keys and capabilities it holds, sorted. A call also needs its "
                    + "issuer to hold the key at the moment of the call.") List<String> permissions,
            @Schema(description = "When it stops working (ISO 8601 with offset).",
                    example = "2027-03-16T17:00:00-06:00") String expires,
            @Schema(description = "The client address ranges it may be used from over HTTPS on the public "
                    + "listener; empty means the loopback listener only.") List<String> cidrs) {
    }

    @GetMapping(ApiPaths.APP + "/token")
    @Operation(summary = "Read the calling platform token",
            description = "Returns the calling platform token's id, name, permission keys, expiry and source "
                    + "ranges. Use it to learn what this token may do. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The calling token.")
    @ApiResponse(responseCode = "401", description = "`auth.required` or `auth.invalid-token`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`auth.wrong-realm`: a site token called a platform path.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public TokenSelf platformToken(@AuthenticationPrincipal TokenPrincipal principal) {
        return describe(principal);
    }

    @GetMapping(ApiPaths.SITES + "/{siteId}/token")
    @Operation(summary = "Read the calling site token",
            description = "Returns the calling site token's id, name, site, permission keys, expiry and source "
                    + "ranges. Use it to learn what this token may do. Changes nothing.")
    @ApiResponse(responseCode = "200", description = "The calling token.")
    @ApiResponse(responseCode = "401", description = "`auth.required` or `auth.invalid-token`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "403", description = "`auth.wrong-realm`: a platform token, or another site's "
            + "token, called this site's path.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    @ApiResponse(responseCode = "503", description = "`site.suspended` or `site.quarantined`.",
            content = @Content(mediaType = ApiProblem.MEDIA_TYPE, schema = @Schema(implementation = ApiProblem.class)))
    public TokenSelf siteToken(
            @Parameter(description = "The site's id, as listed by `GET /__api/v1/app/sites`.", example = "default")
            @PathVariable String siteId,
            @AuthenticationPrincipal TokenPrincipal principal) {
        return describe(principal);
    }

    private TokenSelf describe(TokenPrincipal principal) {
        if (principal == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "auth.required", "This call needs an API token.");
        }
        ApiToken token = store.find(principal.tokenId()).orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED,
                "auth.invalid-token", "The API token is no longer valid."));
        return new TokenSelf(token.id(), token.name(),
                token.realm() == mx.quest.runway.spi.model.Realm.APPLICATION ? "platform" : "site", token.site(),
                token.permissions(), token.expires(), token.cidrs());
    }
}
