package mx.quest.runway.api.upload;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * An upload session's record, {@code external/api-uploads/<id>.yml}, and what the API shows of it.
 *
 * @param id       {@code u_} and 22 random characters
 * @param kind     what the file is: {@code backup}, {@code plugin}, {@code site-template}, {@code static-file},
 *                 {@code document} or {@code icon-svg}
 * @param realm    {@code platform} or {@code site}
 * @param site     the site of a site token's upload, else {@code null}
 * @param owner    the id of the token that opened it
 * @param size     the file's length in bytes
 * @param sha256   the file's SHA-256, lower-case hex, as announced
 * @param created  when it was opened
 * @param expires  when it is deleted if not used
 * @param received the byte ranges received so far, {@code first-last}, merged and sorted
 * @param complete whether it has been completed (all bytes arrived, checksum verified)
 */
@Schema(name = "Upload", description = "An upload session: a file sent in chunks, checked by size and SHA-256.")
public record Upload(
        @Schema(description = "The upload's id, used by the operation that consumes it.",
                example = "u_8sJ2kQ0pL4mN7xV1cR9tZa") String id,
        @Schema(description = "What the file is.", example = "backup") String kind,
        @Schema(hidden = true) String realm,
        @Schema(hidden = true) String site,
        @Schema(hidden = true) String owner,
        @Schema(description = "The file's length in bytes.", example = "734003200") long size,
        @Schema(description = "The file's SHA-256 (64 lower-case hex characters), as announced.") String sha256,
        @Schema(description = "When the session was opened.") String created,
        @Schema(description = "When the session is deleted if not completed and used.") String expires,
        @Schema(description = "The byte ranges received so far, as `first-last`, merged.",
                example = "[\"0-67108863\"]") List<String> received,
        @Schema(description = "Whether every byte arrived and the SHA-256 matched.") boolean complete) {

    public Upload {
        received = received == null ? List.of() : List.copyOf(received);
    }

    Upload withReceived(List<String> ranges) {
        return new Upload(id, kind, realm, site, owner, size, sha256, created, expires, ranges, complete);
    }

    Upload completed() {
        return new Upload(id, kind, realm, site, owner, size, sha256, created, expires, received, true);
    }
}
