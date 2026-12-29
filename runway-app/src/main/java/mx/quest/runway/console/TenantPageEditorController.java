package mx.quest.runway.console;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import mx.quest.runway.authz.AuthzExpressions;
import mx.quest.runway.editorial.EditorialService;
import mx.quest.runway.editorial.PageStatus;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.pages.PageBlockedException;
import mx.quest.runway.ops.pages.PageOperations;
import mx.quest.runway.page.Page;
import mx.quest.runway.page.PageStore;
import mx.quest.runway.quality.PathAdvisories;
import mx.quest.runway.quality.QualityGate;
import mx.quest.runway.quality.QualityReport;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteParamsService;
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
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The tenant page <b>editor</b> ({@code /__admin/pages/{slug}/edit}) — the authoring surface over the
 * read-only Pages list. It edits a page's body ({@code <slug>.html}), decoupled logic ({@code
 * <slug>.th.xml}) and metadata through {@link PageOperations}, embeds the live preview, and shows the
 * advisory quality panel (recomputed on every load by rendering the draft server-side).
 *
 * <p>Gated by {@code @authz.may('EDIT_PAGES')} — a grantable tenant permission, so any granted user (not
 * only a superadmin) may author. <b>Visibility is a separate concern:</b> a save preserves the page's
 * current draft/published state, because flipping it is {@code DISABLE_PAGES} (the disable/enable actions),
 * not {@code EDIT_PAGES}. The tenancy is the bound one only ({@link SiteResolver#current()}), never a path
 * argument.
 *
 * <p><b>Editorial level.</b> What a save does is decided by {@link EditorialService} for the site's level: on an
 * enforced or reviewed site, saving a published page runs the quality gate and an {@code ERROR} refuses it — the
 * editor is then re-shown with the author's unsaved content and the blocking findings, so nothing typed is lost.
 * On a reviewed site, an editor without {@code APPROVE_PAGES} who saves a published page creates a pending
 * revision; while one exists, the editor opens the <em>revision</em> (not the live files) with a banner saying so,
 * and its preview and quality panel show the revision too.
 *
 * <p><b>Two authors.</b> The editor posts the fingerprint of the content it was opened on. A save is refused when the
 * page, or its pending revision, has changed since: the author sees their own text again with a message, and decides.
 */
@Controller
public class TenantPageEditorController {

    private final SiteResolver siteResolver;
    private final PageStore pages;
    private final PageOperations operations;
    private final PathAdvisories pathAdvisories;
    private final MessageSource messages;
    private final SiteParamsService siteParams;
    private final EditorialService editorial;
    private final AuthzExpressions authz;

    public TenantPageEditorController(SiteResolver siteResolver, PageStore pages, PageOperations operations,
                                      PathAdvisories pathAdvisories,
                                      @Qualifier("operatorAwareMessageSource") MessageSource messages,
                                      SiteParamsService siteParams, EditorialService editorial,
                                      AuthzExpressions authz) {
        this.siteParams = siteParams;
        this.editorial = editorial;
        this.authz = authz;
        this.siteResolver = siteResolver;
        this.pages = pages;
        this.operations = operations;
        this.pathAdvisories = pathAdvisories;
        this.messages = messages;
    }

    /**
     * A localized quality finding for the panel: the severity (lower-cased, for the CSS class), a stable
     * {@code code} (the check's identity — used client-side to remember an "ignore" per page and to key the
     * Preview status flag; NOT localized and never shown), and the localized {@code message}.
     */
    public record FindingView(String severity, String code, String message) {
    }

    /**
     * One editable page-parameter row: the page's own {@code key}/{@code value}, and the site-level value for the
     * same key that this row overrides at render time ({@code null} when the site does not define the key).
     */
    public record ParamRow(String key, String value, String siteValue) {
    }

    /** The page's params in their order, each paired with the site value it overrides (null when none). */
    static List<ParamRow> paramRows(Map<String, String> pageParams, Map<String, String> siteParamMap) {
        List<ParamRow> rows = new ArrayList<>();
        pageParams.forEach((key, value) -> rows.add(new ParamRow(key, value, siteParamMap.get(key))));
        return rows;
    }

    /** The site params the page does NOT override, in the site's order — inherited unchanged by every render. */
    static List<Map.Entry<String, String>> inheritedParams(Map<String, String> pageParams,
                                                           Map<String, String> siteParamMap) {
        return siteParamMap.entrySet().stream().filter(e -> !pageParams.containsKey(e.getKey()))
                .map(e -> Map.entry(e.getKey(), e.getValue())).toList();
    }

    @GetMapping("/__admin/pages/{slug}/edit")
    @PreAuthorize("@authz.may('EDIT_PAGES')")
    public String edit(@PathVariable String slug, Model model, Authentication authentication) {
        Site site = boundTenancy();
        // While a pending revision exists the editor works on IT, never on the live files: those stay untouched
        // until an approver acts, and an editor reopening the page must see their own unpublished changes.
        PageOperations.Reading reading;
        try {
            reading = operations.open(ConsoleCallers.person(authentication, site.id()), site.id(), slug);
        } catch (OperationException ex) {
            throw new ResponseStatusException(HttpStatus.valueOf(ex.kind().status()), "no such page");
        }
        Page page = reading.content().page();
        List<FindingView> findings = new ArrayList<>(localize(operations.inspect(site, reading).findings()));
        findings.addAll(pathAdvisories(site, page));
        populate(model, site, reading.live(), page, reading.content().html(),
                reading.content().thxml() == null ? "" : reading.content().thxml(), findings,
                reading.content().revision() ? reading.fingerprint() : "", reading.fingerprint());
        return "operator/op-layout";
    }

    /**
     * Fills the editor model for {@code page} (the live page, or its pending revision) with the given sources and
     * findings, plus the editorial state that decides which actions and banners the editor shows.
     *
     * @param live        the live page record (its status drives the badges and actions)
     * @param revisionKey the fingerprint of the pending revision being edited, or {@code ""} when editing the live
     *                    page — posted back on save so a direct save drops exactly the revision it absorbed
     * @param fingerprint the fingerprint of the content the author has seen — posted back on save, which is refused
     *                    when the page is no longer that content
     */
    private void populate(Model model, Site site, Page live, Page page, String body, String logic,
                          List<FindingView> findings, String revisionKey, String fingerprint) {
        String slug = live.slug();
        model.addAttribute("page", page);
        // The publication date renders into an <input type="date">, which only accepts yyyy-MM-dd — an Instant's
        // toString() would be rejected by the browser and the field would come back silently EMPTY on save,
        // wiping the date the author never touched. Formatted in UTC to match how PageForm parses it back, so
        // the value round-trips unchanged through an edit that does not touch this field.
        model.addAttribute("publishedOn", page.publishedAt() == null ? ""
                : java.time.format.DateTimeFormatter.ISO_LOCAL_DATE
                        .format(page.publishedAt().atZone(java.time.ZoneOffset.UTC)));
        model.addAttribute("body", body);
        model.addAttribute("logic", logic);
        model.addAttribute("titleMap", page.title());
        model.addAttribute("descMap", page.description());
        model.addAttribute("localizedPathMap", page.localizedPaths());
        model.addAttribute("siteLocales", site.locales());
        // Each box posts the language as the site has it (es-MX), which is what the page is compared with when served.
        model.addAttribute("pageLocaleCodes", page.locales().isEmpty() ? List.of() : site.locales().stream()
                .filter(l -> page.hasLocale(l, site.defaultLocale())).map(Locale::toLanguageTag).toList());
        // The page's own template parameters, as an ordered row list the editor iterates into key/value inputs
        // (a trailing blank row in the template lets the author add one), each carrying the site-level value it
        // overrides. Site parameters are edited on the Site config screen (/__admin/config); the ones this page
        // does not override are listed read-only, so the editor shows the EFFECTIVE set a render sees.
        Map<String, String> siteParamMap = siteParams.get(site.id());
        model.addAttribute("paramEntries", paramRows(page.params(), siteParamMap));
        model.addAttribute("inheritedParams", inheritedParams(page.params(), siteParamMap));
        boolean onRevision = !revisionKey.isEmpty();
        model.addAttribute("previewUrl", "/__admin/pages/" + slug + "/preview" + (onRevision ? "?revision=1" : ""));
        model.addAttribute("previewWindowUrl",
                "/__admin/pages/" + slug + "/preview-window" + (onRevision ? "?revision=1" : ""));
        // The live preview of UNSAVED edits (page-editor.js) POSTs the editors' contents here; while a pending
        // revision exists the endpoint renders them under the revision's settings, so no ?revision flag is needed.
        model.addAttribute("livePreviewUrl", "/__admin/pages/" + slug + "/preview");
        model.addAttribute("findings", findings);
        if (!model.containsAttribute("blocked")) {
            model.addAttribute("blocked", List.of());
        }

        // Editorial state: which banner and which actions (Publish / Submit for review / Withdraw) to offer.
        boolean mayApprove = authz.may("APPROVE_PAGES");
        PageStatus status = editorial.status(site.id(), live);
        model.addAttribute("status", status);
        model.addAttribute("review", status.review());
        model.addAttribute("reviewSubmittedAt", when(status.review() == null ? null : status.review().submittedAt()));
        model.addAttribute("reviewReturnedAt", when(status.review() == null ? null : status.review().returnedAt()));
        model.addAttribute("editorialLevel", site.editorial().key());
        model.addAttribute("revisionKey", revisionKey);
        model.addAttribute("fingerprint", fingerprint);
        model.addAttribute("editingRevision", onRevision);
        model.addAttribute("savesAsRevision", !editorial.publishesDirectly(site, live, mayApprove));
        model.addAttribute("canPublish", live.draft() && editorial.mayPublish(site, mayApprove)
                && authz.may("DISABLE_PAGES"));
        model.addAttribute("canSubmit", site.editorial().requiresReview() && !status.awaitingReview()
                && (live.draft() || status.hasRevision()));
        model.addAttribute("canWithdraw", status.review() != null || status.hasRevision());
        model.addAttribute("mayApprove", mayApprove);

        model.addAttribute("pageTitleKey", "op.pages.edit.title");
        model.addAttribute("contentTemplate", "operator/admin/page-editor");
        model.addAttribute("contentScripts", "operator/admin/page-editor");
    }

    @PostMapping("/__admin/pages/{slug}")
    @PreAuthorize("@authz.may('EDIT_PAGES')")
    public String save(@PathVariable String slug, @ModelAttribute PageForm form,
                       @RequestParam(name = "revisionKey", required = false) String revisionKey,
                       @RequestParam(name = "fingerprint", required = false) String fingerprint,
                       Model model, Authentication authentication, RedirectAttributes redirect) {
        Site site = boundTenancy();
        Page existing = pages.find(site.id(), slug)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such page"));
        // A save keeps the current draft/published state — changing visibility is DISABLE_PAGES, not this.
        Page candidate = form.toPage(slug, existing.draft());
        Caller.Person caller = ConsoleCallers.person(authentication, site.id());
        try {
            EditorialService.Outcome outcome = operations.save(caller, site.id(), candidate, form.getHtml(),
                    form.getThxml(), revisionKey, fingerprint);
            redirect.addFlashAttribute("flash", outcome == EditorialService.Outcome.SAVED_AS_REVISION
                    ? messages.getMessage("op.review.savedAsRevision", null,
                            "Saved as a pending revision. The live page is unchanged until it is approved.",
                            LocaleContextHolder.getLocale())
                    : messages.getMessage("op.pages.edit.saved", null, "Saved.", LocaleContextHolder.getLocale()));
        } catch (PageBlockedException ex) {
            model.addAttribute("blocked", localize(ex.findings()));
            return showAgain(model, site, existing, candidate, form, revisionKey, fingerprint,
                    messages.getMessage("op.review.blocked.save", null, "Not saved: the page has quality errors.",
                            LocaleContextHolder.getLocale()));
        } catch (OperationException ex) {
            String message = ConsoleCallers.message(messages, ex);
            if ("page.changed".equals(ex.code())) {
                // The author is told that somebody else saved, and from here on works against that content: saving
                // again replaces it knowingly, and is refused again if yet another change arrives.
                PageOperations.Reading now = operations.open(caller, site.id(), slug);
                String pending = now.content().revision() ? now.fingerprint() : "";
                return showAgain(model, site, now.live(), candidate, form, pending, now.fingerprint(), message);
            }
            if ("storage.unavailable".equals(ex.code())) {
                return showAgain(model, site, existing, candidate, form, revisionKey, fingerprint, message);
            }
            redirect.addFlashAttribute("error", message);
        }
        return "redirect:/__admin/pages/" + slug + "/edit";
    }

    /**
     * Shows the editor again with exactly what the author typed, after a refusal they can answer by saving again. A
     * redirect would load the stored page and lose the edit.
     */
    private String showAgain(Model model, Site site, Page live, Page candidate, PageForm form, String revisionKey,
                             String fingerprint, String error) {
        List<FindingView> findings = candidateFindings(site, candidate, form.getHtml(), form.getThxml());
        populate(model, site, live, candidate, form.getHtml(), form.getThxml() == null ? "" : form.getThxml(),
                findings, revisionKey == null ? "" : revisionKey, fingerprint == null ? "" : fingerprint);
        model.addAttribute("error", error);
        return "operator/op-layout";
    }

    /** An instant as {@code yyyy-MM-dd HH:mm} in the server's zone (blank when unknown) — for the review banner. */
    static String when(java.time.Instant instant) {
        return instant == null ? "" : java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                .format(instant.atZone(java.time.ZoneId.systemDefault()));
    }

    /** Localized views of findings (no path advisories) — for the panel and the "why it was blocked" list. */
    private List<FindingView> localize(List<Finding> findings) {
        Locale ui = LocaleContextHolder.getLocale();
        List<FindingView> views = new ArrayList<>(findings.size());
        for (Finding finding : findings) {
            views.add(new FindingView(finding.severity().name().toLowerCase(Locale.ROOT), finding.code(),
                    messages.getMessage("quality." + finding.code(), null, finding.message(), ui)));
        }
        return views;
    }

    /**
     * The quality panel for an edit that was refused: rendered through the {@link QualityGate}'s scratch page, then
     * the path advisories.
     */
    private List<FindingView> candidateFindings(Site site, Page page, String html, String thxml) {
        QualityReport report = operations.inspect(site, page, html, thxml);
        List<FindingView> views = new ArrayList<>(localize(report.findings()));
        views.addAll(pathAdvisories(site, page));
        return views;
    }

    /** The URL-path advisories ({@link PathAdvisories}) in the operator's language. */
    private List<FindingView> pathAdvisories(Site site, Page page) {
        Locale ui = LocaleContextHolder.getLocale();
        return pathAdvisories.of(site, page).stream()
                .map(a -> new FindingView(a.severity().name().toLowerCase(Locale.ROOT), a.code(),
                        messages.getMessage("op.pages.quality." + a.code(), a.args(), a.message(), ui)))
                .toList();
    }

    private Site boundTenancy() {
        return siteResolver.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy"));
    }
}
