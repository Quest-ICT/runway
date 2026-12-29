package mx.quest.runway.console;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import mx.quest.runway.editorial.EditorialService;
import mx.quest.runway.editorial.LineDiff;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.pages.PageBlockedException;
import mx.quest.runway.ops.pages.PageOperations;
import mx.quest.runway.ops.pages.PageReviewOperations;
import mx.quest.runway.ops.pages.PageReviewOperations.MetaRow;
import mx.quest.runway.page.Page;
import mx.quest.runway.page.PageWriteService;
import mx.quest.runway.page.PendingRevisionStore;
import mx.quest.runway.quality.QualityReport;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.spi.model.Finding;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The tenant console's <b>editorial review</b> surface, for sites at the {@code reviewed} level (it also works on
 * whatever is still waiting after a site leaves that level):
 *
 * <ul>
 *   <li>{@code GET /__admin/review} — the <b>queue</b>: drafts submitted for their first publication and pending
 *       revisions of published pages, oldest first ({@code APPROVE_PAGES});</li>
 *   <li>{@code GET /__admin/review/{slug}} — one item: what changes (metadata table and a line diff of the body and
 *       logic against the live page), the live and proposed renders side by side, the quality findings of the
 *       proposed content, and the Approve / Send back actions ({@code APPROVE_PAGES});</li>
 *   <li>{@code POST /__admin/review/{slug}/approve} and {@code …/return} — the approver's two answers
 *       ({@code APPROVE_PAGES});</li>
 *   <li>{@code POST /__admin/pages/{slug}/submit} and {@code …/withdraw} — the editor's side: submit a draft (or
 *       a returned revision) for review, or take it back out ({@code EDIT_PAGES}).</li>
 * </ul>
 *
 * <p>Every route is method-gated and acts on the bound tenancy only ({@link SiteResolver#current()}), never a
 * path or parameter id, so one site's approver can never see or act on another site's queue. The rules
 * themselves live in {@link EditorialService}; this controller only maps them to screens and messages.
 */
@Controller
public class TenantReviewController {

    /** Refusals after which the item is no longer in the queue, so the screen goes back to the queue. */
    private static final Set<String> GONE_FROM_QUEUE = Set.of("page.not-in-review", "page.not-found");

    private final SiteResolver siteResolver;
    private final PageOperations operations;
    private final PageReviewOperations reviews;
    private final PageWriteService writer;
    private final EditorialService editorial;
    private final MessageSource messages;

    public TenantReviewController(SiteResolver siteResolver, PageOperations operations,
                                  PageReviewOperations reviews, PageWriteService writer,
                                  EditorialService editorial,
                                  @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.siteResolver = siteResolver;
        this.operations = operations;
        this.reviews = reviews;
        this.writer = writer;
        this.editorial = editorial;
        this.messages = messages;
    }

    /** One queue row for the screen: the page, whether it is a revision, who submitted it and when (formatted). */
    public record QueueRow(String slug, String path, boolean revision, String submittedBy, String submittedAt) {
    }

    /** A localized finding (severity lower-cased for the badge class). */
    public record FindingRow(String severity, String code, String message) {
    }

    @GetMapping("/__admin/review")
    @PreAuthorize("@authz.may('APPROVE_PAGES')")
    public String queue(Model model) {
        Site site = boundTenancy();
        model.addAttribute("items", editorial.queue(site).stream()
                .map(i -> new QueueRow(i.page().slug(), i.page().path(), i.revision(), i.review().submittedBy(),
                        TenantPageEditorController.when(i.review().submittedAt())))
                .toList());
        model.addAttribute("editorialLevel", site.editorial().key());
        model.addAttribute("pageTitleKey", "op.review.title");
        model.addAttribute("contentTemplate", "operator/admin/review");
        return "operator/op-layout";
    }

    @GetMapping("/__admin/review/{slug}")
    @PreAuthorize("@authz.may('APPROVE_PAGES')")
    public String item(@PathVariable String slug, Model model, RedirectAttributes redirect) {
        Site site = boundTenancy();
        Optional<EditorialService.QueueItem> found = editorial.queue(site).stream()
                .filter(i -> i.page().slug().equals(slug)).findFirst();
        if (found.isEmpty()) {
            redirect.addFlashAttribute("error", message("op.review.error.not-in-review", "Nothing is waiting."));
            return "redirect:/__admin/review";
        }
        EditorialService.QueueItem item = found.get();
        Page live = item.page();
        String liveHtml = writer.readBody(site.id(), slug).orElse("");
        String liveLogic = writer.readLogic(site.id(), slug).orElse("");
        Page proposed = live;
        String html = liveHtml;
        String logic = liveLogic;
        if (item.revision()) {
            Optional<PendingRevisionStore.Revision> rev = writer.pending().revision(site.id(), slug);
            if (rev.isPresent()) {
                proposed = rev.get().page().withDraft(live.draft());
                html = rev.get().html();
                logic = rev.get().thxml() == null ? "" : rev.get().thxml();
            }
        }
        model.addAttribute("item", item);
        model.addAttribute("submittedAt", TenantPageEditorController.when(item.review().submittedAt()));
        model.addAttribute("live", live);
        model.addAttribute("proposed", proposed);
        List<MetaRow> meta = item.revision() ? PageReviewOperations.metaRows(live, proposed, site) : List.of();
        model.addAttribute("metaRows", meta);
        model.addAttribute("metaChanged", meta.stream().anyMatch(MetaRow::changed));
        LineDiff.Result body = LineDiff.diff(liveHtml, html);
        LineDiff.Result logicDiff = LineDiff.diff(liveLogic, logic);
        model.addAttribute("bodyDiff", body);
        model.addAttribute("logicDiff", logicDiff);
        model.addAttribute("liveUrl", "/__admin/pages/" + slug + "/preview");
        model.addAttribute("proposedUrl", "/__admin/pages/" + slug + "/preview" + (item.revision() ? "?revision=1" : ""));
        QualityReport report = operations.inspect(site, proposed, html, logic);
        model.addAttribute("findings", localize(report.findings()));
        model.addAttribute("enforced", site.editorial().enforcesChecks());
        model.addAttribute("hasErrors", report.errors() > 0);
        model.addAttribute("editorialLevel", site.editorial().key());
        model.addAttribute("pageTitleKey", "op.review.item.title");
        model.addAttribute("contentTemplate", "operator/admin/review-item");
        return "operator/op-layout";
    }

    @PostMapping("/__admin/review/{slug}/approve")
    @PreAuthorize("@authz.may('APPROVE_PAGES')")
    public String approve(@PathVariable String slug, @RequestParam(required = false) String fingerprint,
                          Authentication authentication, RedirectAttributes redirect) {
        String siteId = boundTenancy().id();
        try {
            boolean published = reviews.approve(ConsoleCallers.person(authentication, siteId), siteId, slug,
                    fingerprint, Mode.APPLY).published();
            // A change of a page that was unpublished meanwhile takes its place, and the page stays off the site.
            redirect.addFlashAttribute("flash", published ? message("op.review.approved", "Approved and published.")
                    : message("op.review.approved.draft", "Approved. The page is unpublished."));
        } catch (PageBlockedException ex) {
            redirect.addFlashAttribute("error", message("op.review.blocked.approve",
                    "Not approved: the page has quality errors.") + " " + reasons(ex.findings()));
            return "redirect:/__admin/review/" + slug;
        } catch (OperationException ex) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, ex));
            return GONE_FROM_QUEUE.contains(ex.code()) ? "redirect:/__admin/review"
                    : "redirect:/__admin/review/" + slug;
        }
        return "redirect:/__admin/review";
    }

    @PostMapping("/__admin/review/{slug}/return")
    @PreAuthorize("@authz.may('APPROVE_PAGES')")
    public String sendBack(@PathVariable String slug, @RequestParam(required = false) String note,
                           Authentication authentication, RedirectAttributes redirect) {
        String siteId = boundTenancy().id();
        try {
            reviews.sendBack(ConsoleCallers.person(authentication, siteId), siteId, slug, note);
            redirect.addFlashAttribute("flash", message("op.review.returned", "Sent back to the editor."));
        } catch (OperationException ex) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, ex));
            return GONE_FROM_QUEUE.contains(ex.code()) ? "redirect:/__admin/review"
                    : "redirect:/__admin/review/" + slug;
        }
        return "redirect:/__admin/review";
    }

    @PostMapping("/__admin/pages/{slug}/submit")
    @PreAuthorize("@authz.may('EDIT_PAGES')")
    public String submit(@PathVariable String slug, Authentication authentication, RedirectAttributes redirect) {
        String siteId = boundTenancy().id();
        try {
            operations.submit(ConsoleCallers.person(authentication, siteId), siteId, slug);
            redirect.addFlashAttribute("flash", message("op.review.submitted", "Submitted for review."));
        } catch (OperationException ex) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, ex));
        }
        return "redirect:/__admin/pages/" + slug + "/edit";
    }

    @PostMapping("/__admin/pages/{slug}/withdraw")
    @PreAuthorize("@authz.may('EDIT_PAGES')")
    public String withdraw(@PathVariable String slug, Authentication authentication, RedirectAttributes redirect) {
        String siteId = boundTenancy().id();
        try {
            operations.withdraw(ConsoleCallers.person(authentication, siteId), siteId, slug);
        } catch (OperationException ex) {
            throw new ResponseStatusException(HttpStatus.valueOf(ex.kind().status()), "no such page");
        }
        redirect.addFlashAttribute("flash", message("op.review.withdrawn", "Taken out of review."));
        return "redirect:/__admin/pages/" + slug + "/edit";
    }

    private List<FindingRow> localize(List<Finding> findings) {
        Locale ui = LocaleContextHolder.getLocale();
        List<FindingRow> rows = new ArrayList<>(findings.size());
        for (Finding f : findings) {
            rows.add(new FindingRow(f.severity().name().toLowerCase(Locale.ROOT), f.code(),
                    messages.getMessage("quality." + f.code(), null, f.message(), ui)));
        }
        return rows;
    }

    private String reasons(List<Finding> blocking) {
        return localize(blocking).stream().map(FindingRow::message).collect(Collectors.joining(" · "));
    }

    private String message(String code, String fallback) {
        return messages.getMessage(code, null, fallback, LocaleContextHolder.getLocale());
    }

    private Site boundTenancy() {
        return siteResolver.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy"));
    }
}
