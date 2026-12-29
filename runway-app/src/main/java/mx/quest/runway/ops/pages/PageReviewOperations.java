package mx.quest.runway.ops.pages;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.editorial.EditorialService;
import mx.quest.runway.editorial.EditorialService.QueueItem;
import mx.quest.runway.editorial.PageStatus;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.pages.PageResults.FindingOut;
import mx.quest.runway.ops.pages.PageResults.PageSettings;
import mx.quest.runway.ops.pages.PageResults.PageSummary;
import mx.quest.runway.page.Page;
import mx.quest.runway.page.PageWriteService;
import mx.quest.runway.site.Site;
import org.springframework.stereotype.Service;

/**
 * Deciding on pages that wait for review: what the site console's Review screens and the admin API's
 * {@code /sites/{siteId}/review} do. Every call needs {@code APPROVE_PAGES}. An approval names the content it approves
 * by its fingerprint, so nobody approves something they have not seen.
 */
@Service
public class PageReviewOperations {

    private final OperationGuard guard;
    private final PageOperations pages;
    private final PageWriteService writer;
    private final EditorialService editorial;

    public PageReviewOperations(OperationGuard guard, PageOperations pages, PageWriteService writer,
                                EditorialService editorial) {
        this.guard = guard;
        this.pages = pages;
        this.writer = writer;
        this.editorial = editorial;
    }

    /** One page that waits for review. */
    @Schema(name = "ReviewQueueItem", description = "One page that waits for review.")
    public record QueueEntry(
            @Schema(description = "The page's id.") String slug,
            @Schema(description = "Its public path.") String path,
            @Schema(description = "`revision` (a change of a published page) or `first-publication` (a draft).")
            String kind,
            @Schema(description = "Who submitted it: a username, or `api:` and a token id.") String submittedBy,
            @Schema(description = "When.") Instant submittedAt,
            @Schema(description = "Identifies the content under review.") String fingerprint) {

        static QueueEntry of(QueueItem item) {
            return new QueueEntry(item.page().slug(), item.page().path(), kindOf(item),
                    item.review().submittedBy(), item.review().submittedAt(), item.fingerprint());
        }

        private static String kindOf(QueueItem item) {
            return item.revision() ? "revision" : "first-publication";
        }
    }

    /** A page's settings and sources, on one side of a review. */
    @Schema(name = "ReviewContent", description = "A page's settings and sources, on one side of a review.")
    public record Side(@Schema(description = "The page's settings.") PageSettings settings,
                       @Schema(description = "Its HTML source.") String html,
                       @Schema(description = "Its template logic; `null` when it has none.", nullable = true)
                       String thxml) {
    }

    /** One page under review, with what it is compared to. */
    @Schema(name = "ReviewItem", description = "One page under review, with what is published now.")
    public record Item(
            @Schema(description = "The page and its submission.") QueueEntry entry,
            @Schema(description = "What approving would publish.") Side proposed,
            @Schema(description = "What visitors see now; `null` for a first publication.", nullable = true)
            Side live,
            @Schema(description = "The settings that differ, by name, with the language code after a dot where there "
                    + "is one; `html` and `thxml` when those sources differ. Empty for a first publication.")
            List<String> changed,
            @Schema(description = "What the quality checks found in the proposal, in its main language, and advice "
                    + "about its paths.") List<FindingOut> findings,
            @Schema(description = "Whether this site refuses to publish a page with an `error` among the findings.")
            boolean enforced) {
    }

    /** One setting of the comparison: its name, its language or {@code ""}, both values, and whether they differ. */
    public record MetaRow(String label, String locale, String before, String after, boolean changed) {
    }

    /** What waits for review, oldest first. */
    public List<QueueEntry> queue(Caller caller, String siteId) {
        requireApprover(caller, siteId);
        return editorial.queue(pages.site(siteId)).stream().map(QueueEntry::of).toList();
    }

    /** One page under review. */
    public Item get(Caller caller, String siteId, String slug) {
        requireApprover(caller, siteId);
        Site site = pages.site(siteId);
        UnderReview read = writer.withPageLock(siteId, slug, () -> {
            pages.page(siteId, slug);
            QueueItem item = editorial.queued(site, slug)
                    .orElseThrow(() -> PageRefusals.refuse(Kind.CONFLICT, "page.not-in-review",
                            "Nothing is waiting for review on that page.", "op.review.error.not-in-review"));
            Page live = item.page();
            PageOperations.Reading reading = pages.read(site, live);
            PageOperations.Content proposed = reading.content();
            String liveHtml = writer.readBody(siteId, slug).orElse("");
            String liveLogic = writer.readLogic(siteId, slug).orElse(null);
            List<String> changed = new ArrayList<>();
            if (proposed.revision()) {
                metaRows(live, proposed.page(), site).stream().filter(MetaRow::changed)
                        .map(PageReviewOperations::settingName).forEach(changed::add);
                if (!liveHtml.equals(proposed.html())) {
                    changed.add("html");
                }
                if (!Objects.requireNonNullElse(liveLogic, "").equals(
                        Objects.requireNonNullElse(proposed.thxml(), ""))) {
                    changed.add("thxml");
                }
            }
            return new UnderReview(item, reading, proposed.revision()
                    ? new Side(PageSettings.of(live), liveHtml, liveLogic) : null, List.copyOf(changed));
        });
        PageOperations.Content proposed = read.reading().content();
        return PageRefusals.translate(() -> new Item(QueueEntry.of(read.item()),
                new Side(PageSettings.of(proposed.page()), proposed.html(), proposed.thxml()), read.live(),
                read.changed(), pages.findings(site, proposed.page(), pages.inspect(site, read.reading())),
                site.editorial().enforcesChecks()));
    }

    /** What {@link #get} reads in one hold of the page's lock; it is rendered and checked after that. */
    private record UnderReview(QueueItem item, PageOperations.Reading reading, Side live, List<String> changed) {
    }

    /** The name of a changed setting as {@link PageSettings} has it; the console's rows have labels of their own. */
    private static String settingName(MetaRow row) {
        String name = switch (row.label()) {
            case "localizedPath" -> "localizedPaths";
            case "publishedAt" -> "publishedOn";
            default -> row.label();
        };
        return row.locale().isEmpty() ? name : name + "." + row.locale();
    }

    /**
     * Publishes what is under review: a draft, or a change of a page. A change leaves the page as visible as it is: one
     * of a page that was unpublished meanwhile becomes the draft.
     *
     * @param fingerprint the fingerprint of the content the caller read
     * @throws PageBlockedException when the quality checks refuse it
     */
    public PageSummary approve(Caller caller, String siteId, String slug, String fingerprint, Mode mode) {
        requireApprover(caller, siteId);
        Site site = pages.site(siteId);
        pages.page(siteId, slug);
        return PageRefusals.translate(() -> {
            if (mode.applies()) {
                PageOperations.unblocked(editorial.approve(site, slug, fingerprint, PageOperations.actor(caller)));
                return pages.summary(siteId, pages.page(siteId, slug));
            }
            EditorialService.Check check = editorial.checkApprove(site, slug, fingerprint);
            PageOperations.unblocked(check.blocking());
            return PageSummary.of(check.page(), new PageStatus(check.page().published(), null, false));
        });
    }

    /** Sends what is under review back to its editor with a note; nothing about the page changes. */
    public PageSummary sendBack(Caller caller, String siteId, String slug, String note) {
        requireApprover(caller, siteId);
        pages.page(siteId, slug);
        return PageRefusals.translate(() -> {
            editorial.sendBack(pages.site(siteId), slug, note, PageOperations.actor(caller));
            return pages.summary(siteId, pages.page(siteId, slug));
        });
    }

    /** Refuses a caller that may not decide on reviews, before anything is read from a request body. */
    public void requireApprover(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.APPROVE_PAGES);
    }

    /**
     * The metadata comparison rows between the live page and its revision — every field the editor can change,
     * per locale where it is per-locale. Only changed rows are flagged; unchanged ones are still listed so the
     * approver sees the whole picture.
     */
    public static List<MetaRow> metaRows(Page live, Page proposed, Site site) {
        List<MetaRow> rows = new ArrayList<>();
        rows.add(row("path", "", live.path(), proposed.path()));
        Set<String> langs = new LinkedHashSet<>();
        site.locales().forEach(l -> langs.add(l.getLanguage()));
        langs.addAll(live.title().keySet());
        langs.addAll(proposed.title().keySet());
        langs.addAll(live.description().keySet());
        langs.addAll(proposed.description().keySet());
        langs.addAll(live.localizedPaths().keySet());
        langs.addAll(proposed.localizedPaths().keySet());
        for (String lang : langs) {
            rows.add(row("title", lang, live.title().get(lang), proposed.title().get(lang)));
            rows.add(row("description", lang, live.description().get(lang), proposed.description().get(lang)));
            rows.add(row("localizedPath", lang, live.localizedPaths().get(lang), proposed.localizedPaths().get(lang)));
        }
        rows.add(row("locales", "", join(live.locales()), join(proposed.locales())));
        rows.add(row("template", "", live.template(), proposed.template()));
        rows.add(row("activeNav", "", live.activeNav(), proposed.activeNav()));
        rows.add(row("author", "", live.author(), proposed.author()));
        rows.add(row("publishedAt", "", str(live.publishedAt()), str(proposed.publishedAt())));
        rows.add(row("canonical", "", live.canonical(), proposed.canonical()));
        rows.add(row("cacheControl", "", live.cacheControl(), proposed.cacheControl()));
        rows.add(row("noindex", "", Boolean.toString(live.noindex()), Boolean.toString(proposed.noindex())));
        rows.add(row("nosnippet", "", Boolean.toString(live.nosnippet()), Boolean.toString(proposed.nosnippet())));
        rows.add(row("gone", "", Boolean.toString(live.gone()), Boolean.toString(proposed.gone())));
        rows.add(row("params", "", live.params().toString(), proposed.params().toString()));
        return rows;
    }

    private static MetaRow row(String label, String locale, String before, String after) {
        String b = before == null ? "" : before;
        String a = after == null ? "" : after;
        return new MetaRow(label, locale, b, a, !Objects.equals(b, a));
    }

    private static String join(List<Locale> locales) {
        return locales.stream().map(Locale::toLanguageTag).collect(Collectors.joining(", "));
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString();
    }
}
