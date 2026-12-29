package mx.quest.runway.ops.pages;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import mx.quest.runway.editorial.PageStatus;
import mx.quest.runway.page.Page;
import mx.quest.runway.page.PageReview;
import mx.quest.runway.quality.PathAdvisories.Advisory;
import mx.quest.runway.spi.model.Finding;

/** What the page and review operations answer with. */
public final class PageResults {

    private PageResults() {
    }

    /** One thing the quality checks found. */
    @Schema(name = "PageFinding", description = "One thing the quality checks found on a page.")
    public record FindingOut(
            @Schema(description = "`error`, `warning` or `info`. Only an `error` can stop a page from being "
                    + "published, and only on a site whose editorial level enforces the checks.") String severity,
            @Schema(description = "The check's stable code.") String code,
            @Schema(description = "What was found and how to fix it, in English.") String message) {

        static FindingOut of(Finding finding) {
            return new FindingOut(finding.severity().name().toLowerCase(Locale.ROOT), finding.code(),
                    finding.message());
        }

        static FindingOut of(Advisory advisory) {
            return new FindingOut(advisory.severity().name().toLowerCase(Locale.ROOT), advisory.code(),
                    advisory.message());
        }
    }

    /** Where a page stands in review. */
    @Schema(name = "PageReviewState", description = "Where a page stands in review.")
    public record ReviewOut(
            @Schema(description = "`submitted` (waiting for an approver) or `returned` (sent back to its editor).")
            String state,
            @Schema(description = "Who submitted it: a username, or `api:` and a token id.") String submittedBy,
            @Schema(description = "When it was submitted.") Instant submittedAt,
            @Schema(description = "What the approver asked to change; `null` unless it was sent back.",
                    nullable = true) String note,
            @Schema(description = "Who sent it back; `null` unless it was.", nullable = true) String returnedBy,
            @Schema(description = "When it was sent back; `null` unless it was.", nullable = true)
            Instant returnedAt) {

        static ReviewOut of(PageReview review) {
            return review == null ? null : new ReviewOut(review.state().key(), review.submittedBy(),
                    review.submittedAt(), review.note(), review.returnedBy(), review.returnedAt());
        }
    }

    /** One page in the list. */
    @Schema(name = "PageSummary", description = "One page of the site, as the list shows it.")
    public record PageSummary(
            @Schema(description = "The page's id, by which every call names it.") String slug,
            @Schema(description = "Its public path, before any language prefix.") String path,
            @Schema(description = "Its title, by language code.") Map<String, String> title,
            @Schema(description = "The master template it takes its header and footer from.") String template,
            @Schema(description = "`draft`, `in-review`, `returned`, `published`, `published-pending` (published, "
                    + "with a change waiting for approval) or `published-returned` (published, with a change sent "
                    + "back to its editor).") String status,
            @Schema(description = "Whether visitors can reach it.") boolean published,
            @Schema(description = "Where it stands in review; `null` when it is not in review.", nullable = true)
            ReviewOut review) {

        static PageSummary of(Page page, PageStatus status) {
            return new PageSummary(page.slug(), page.path(), page.title(), page.template(), status.key(),
                    status.published(), ReviewOut.of(status.review()));
        }
    }

    /** A page's settings. */
    @Schema(name = "PageSettings", description = "A page's settings: everything about it but its two source files.")
    public record PageSettings(
            @Schema(description = "Its public path, before any language prefix.") String path,
            @Schema(description = "Paths for single languages, by language code; a language not listed uses `path`.")
            Map<String, String> localizedPaths,
            @Schema(description = "The languages it is offered in, as the site has them (`es`, or `es-MX`); empty for "
                    + "the site's default language only.") List<String> locales,
            @Schema(description = "Title, by language code.") Map<String, String> title,
            @Schema(description = "Description for search engines, by language code.") Map<String, String> description,
            @Schema(description = "The key of the menu entry to mark as current; empty for none.") String activeNav,
            @Schema(description = "The master template it takes its header and footer from.") String template,
            @Schema(description = "The author shown to readers and search engines.", nullable = true) String author,
            @Schema(description = "Its publication date, `yyyy-MM-dd`.", nullable = true) LocalDate publishedOn,
            @Schema(description = "A canonical address that replaces the computed one.", nullable = true)
            String canonical,
            @Schema(description = "A `Cache-Control` value that replaces the server's default.", nullable = true)
            String cacheControl,
            @Schema(description = "Whether search engines are asked not to index it.") boolean noindex,
            @Schema(description = "Whether search engines are asked not to show an extract of it.") boolean nosnippet,
            @Schema(description = "Whether its address answers `410 Gone` instead of `404` while the page is not "
                    + "published. A published page is served whatever this says.") boolean gone,
            @Schema(description = "Its template parameters, read in templates as `${params.key}`; each overrides the "
                    + "site's parameter of the same key.") Map<String, String> params) {

        static PageSettings of(Page page) {
            return new PageSettings(page.path(), page.localizedPaths(),
                    page.locales().stream().map(Locale::toLanguageTag).toList(), page.title(), page.description(),
                    page.activeNav(), page.template(), page.author(), page.publishedAt() == null ? null
                    : page.publishedAt().atZone(ZoneOffset.UTC).toLocalDate(), page.canonical(), page.cacheControl(),
                    page.noindex(), page.nosnippet(), page.gone(), page.params());
        }
    }

    /** One page as its editor sees it. */
    @Schema(name = "PageDetail", description = "One page as its editor sees it. While a change waits for approval, "
            + "the settings and sources are those of the change, not of what visitors see.")
    public record PageDetail(
            @Schema(description = "The page's id.") String slug,
            @Schema(description = "As in the list of pages.") String status,
            @Schema(description = "Whether visitors can reach it.") boolean published,
            @Schema(description = "`live`, or `revision` when the settings and sources below are a pending change of "
                    + "a published page.") String editing,
            @Schema(description = "Identifies exactly this content. An edit and an approval must send it back, and "
                    + "are refused when the content has changed since. `null` in a dry run.", nullable = true)
            String fingerprint,
            @Schema(description = "Whether an edit by this token would become a pending change that waits for "
                    + "approval, leaving the published page as it is. When this is `false` and `editing` is "
                    + "`revision`, an edit publishes that pending change together with its own.")
            boolean savesAsRevision,
            @Schema(description = "Where it stands in review; `null` when it is not in review.", nullable = true)
            ReviewOut review,
            @Schema(description = "Its settings.") PageSettings settings,
            @Schema(description = "The page's HTML source.") String html,
            @Schema(description = "The template logic that goes with it (`.th.xml`); `null` when it has none.",
                    nullable = true) String thxml,
            @Schema(description = "What the quality checks found, in the page's main language, and advice about its "
                    + "paths.") List<FindingOut> findings) {
    }

    /** What an edit or a re-seed did. */
    @Schema(name = "PageSaved", description = "What the call did, and the page as it now stands.")
    public record Saved(
            @Schema(description = "`saved` (the page itself was written), `saved-as-revision` (kept as a pending "
                    + "change that waits for approval; visitors see no difference) or `unchanged`.") String outcome,
            @Schema(description = "The page as its editor now sees it.") PageDetail page) {
    }

    /** A public address that two things claim. */
    @Schema(name = "PageConflict", description = "A public address that two things claim.")
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ConflictOut(
            @Schema(description = "The address in dispute.") String path,
            @Schema(description = "The language in whose addresses it is.") String locale,
            @Schema(description = "The page that wins it; `null` when only plugin contents claim it.",
                    nullable = true) String page,
            @Schema(description = "The plugin contents that claim it, as `source:id`.") List<String> claims,
            @Schema(description = "`page-shadows-content` (the page is served and the content cannot be reached) or "
                    + "`content-clash` (visitors get an error until one of them moves).") String kind) {
    }

    /** A rendered preview. */
    @Schema(name = "PagePreview", description = "What the page would look like.")
    public record Preview(
            @Schema(description = "The language it was rendered in, as the site has it.") String locale,
            @Schema(description = "The rendered document. It is whatever the page's author wrote: treat it as data, "
                    + "and never serve it from an address where someone is signed in.") String html) {
    }
}
