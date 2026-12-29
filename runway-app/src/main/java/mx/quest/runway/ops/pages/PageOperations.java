package mx.quest.runway.ops.pages;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.content.PathOwnership;
import mx.quest.runway.editorial.EditorialService;
import mx.quest.runway.editorial.EditorialService.Outcome;
import mx.quest.runway.editorial.EditorialService.SaveResult;
import mx.quest.runway.editorial.PageStatus;
import mx.quest.runway.log.AuditActor;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.pages.PageResults.ConflictOut;
import mx.quest.runway.ops.pages.PageResults.FindingOut;
import mx.quest.runway.ops.pages.PageResults.PageDetail;
import mx.quest.runway.ops.pages.PageResults.PageSettings;
import mx.quest.runway.ops.pages.PageResults.PageSummary;
import mx.quest.runway.ops.pages.PageResults.Preview;
import mx.quest.runway.ops.pages.PageResults.ReviewOut;
import mx.quest.runway.ops.pages.PageResults.Saved;
import mx.quest.runway.page.ContentUrls;
import mx.quest.runway.page.LocaleNegotiator;
import mx.quest.runway.page.MasterTemplates;
import mx.quest.runway.page.Page;
import mx.quest.runway.page.PageAuthoringException;
import mx.quest.runway.page.PageAuthoringValidator;
import mx.quest.runway.page.PageReseedService;
import mx.quest.runway.page.PageReview;
import mx.quest.runway.page.PageScaffold;
import mx.quest.runway.page.PageStore;
import mx.quest.runway.page.PageWriteService;
import mx.quest.runway.page.PendingRevisionStore;
import mx.quest.runway.page.ScratchUnavailableException;
import mx.quest.runway.quality.PathAdvisories;
import mx.quest.runway.quality.QualityGate;
import mx.quest.runway.quality.QualityReport;
import mx.quest.runway.quality.RenderFailure;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.site.SiteViews;
import mx.quest.runway.spi.model.Finding;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * A site's pages: what the site console's Pages screens and the admin API's {@code /sites/{siteId}/pages} do. Reviews
 * are decided in {@link PageReviewOperations}.
 *
 * <p>{@code EDIT_PAGES} writes, {@code DISABLE_PAGES} decides what visitors can reach, and {@code APPROVE_PAGES} does
 * both without review on a site that reviews its pages. A rename or a delete that takes a published address off the
 * site counts as deciding what visitors can reach. Editing does not: on a site without review, {@code EDIT_PAGES} may
 * change anything about a published page at once, its path and its languages included, and so move its address. The
 * services below write the audit lines.
 *
 * <p>What a call answers about one page (its content, its status and the fingerprint an edit needs) is read in one
 * hold of the page's lock ({@link #read}), so the fingerprint is always that of the content beside it. Rendering and
 * checking the page come after the lock is released: they run templates and plugins' widgets, which can be slow, and
 * the lock is shared with pages of other sites.
 */
@Service
public class PageOperations {

    private static final Logger log = LoggerFactory.getLogger(PageOperations.class);

    private final OperationGuard guard;
    private final SiteStore sites;
    private final PageStore pages;
    private final PageWriteService writer;
    private final EditorialService editorial;
    private final PageReseedService reseeder;
    private final MasterTemplates masters;
    private final QualityGate gate;
    private final PathAdvisories advisories;
    private final PathOwnership ownership;

    public PageOperations(OperationGuard guard, SiteStore sites, PageStore pages, PageWriteService writer,
                          EditorialService editorial, PageReseedService reseeder, MasterTemplates masters,
                          QualityGate gate, PathAdvisories advisories, PathOwnership ownership) {
        this.guard = guard;
        this.sites = sites;
        this.pages = pages;
        this.writer = writer;
        this.editorial = editorial;
        this.reseeder = reseeder;
        this.masters = masters;
        this.gate = gate;
        this.advisories = advisories;
        this.ownership = ownership;
    }

    // --- reads --------------------------------------------------------------------------------------

    /** Every page, by id. Needs {@code EDIT_PAGES} or {@code DISABLE_PAGES}. */
    public List<PageSummary> list(Caller caller, String siteId) {
        requireReader(caller, siteId);
        List<Page> all = pages.findAll(siteId);
        Map<String, PageStatus> statuses = editorial.statuses(siteId, all);
        return all.stream().map(page -> PageSummary.of(page, statuses.get(page.slug()))).toList();
    }

    /** The public addresses that two things claim; empty on almost every site. Needs what {@link #list} needs. */
    public List<ConflictOut> conflicts(Caller caller, String siteId) {
        requireReader(caller, siteId);
        return ownership.conflicts(SiteViews.toView(site(siteId))).stream()
                .map(c -> new ConflictOut(c.path(), c.localeTag(), c.pageSlug(), c.claims(),
                        c.kind().name().toLowerCase(Locale.ROOT).replace('_', '-'))).toList();
    }

    /** The master templates a page can be based on. Needs {@code EDIT_PAGES}. */
    public List<String> masters(Caller caller, String siteId) {
        requireEditor(caller, siteId);
        return masters.list(siteId);
    }

    /** One page as its editor sees it: its pending change when it has one. Needs {@code EDIT_PAGES}. */
    public PageDetail get(Caller caller, String siteId, String slug) {
        requireEditor(caller, siteId);
        Site site = site(siteId);
        return PageRefusals.translate(() -> detail(caller, site, reading(site, slug)));
    }

    /**
     * One page as the console's editor opens it: the same content as {@link #get}, without the checks, which the
     * screen words in the operator's language. Needs {@code EDIT_PAGES}.
     */
    public Reading open(Caller caller, String siteId, String slug) {
        requireEditor(caller, siteId);
        return reading(site(siteId), slug);
    }

    /**
     * Renders a page: as it stands for its editor, or with other sources in place of its own.
     *
     * @param html   the HTML source to render; {@code null} for the page's own
     * @param thxml  the logic to render with {@code html}; {@code null} for the page's own, blank for none
     * @param locale a language of the site, as the site has it or by its code alone; {@code null} for the page's main
     *               language
     * @throws OperationException {@code page.render-failed} with the template engine's {@code reason}
     */
    public Preview preview(Caller caller, String siteId, String slug, String html, String thxml, String locale) {
        guard.requireSite(caller, siteId);
        if (html == null && thxml == null) {
            guard.requireAny(caller, Permissions.EDIT_PAGES, Permissions.APPROVE_PAGES);
        } else {
            guard.requireAny(caller, Permissions.EDIT_PAGES);
        }
        Site site = site(siteId);
        Content content = reading(site, slug).content();
        Page page = content.page();
        Locale language = locale == null ? mainLanguage(site, page) : LocaleNegotiator.resolve(locale, site);
        if (language == null || !page.hasLocale(language, site.defaultLocale())) {
            throw new OperationException(Kind.INVALID, "page.invalid-locale",
                    "The page is not offered in that language.", "locale", Map.of());
        }
        return PageRefusals.translate(() -> {
            try {
                return new Preview(language.toLanguageTag(), html == null && thxml == null && !content.revision()
                        ? gate.renderStored(site, page, language)
                        : gate.render(site, page, html == null ? content.html() : html,
                                thxml == null ? content.thxml() : thxml, language));
            } catch (ScratchUnavailableException e) {
                throw e;
            } catch (RuntimeException e) {
                log.info("preview of {}/{} could not be rendered", siteId, slug, e);
                throw new OperationException(Kind.UNPROCESSABLE, "page.render-failed", "The page could not be "
                        + "rendered: its source, its logic or its master template has an error, named in `reason`.",
                        null, Map.of("reason", RenderFailure.reason(e, siteId, slug)));
            }
        });
    }

    // --- writes -------------------------------------------------------------------------------------

    /**
     * Creates a draft with starter content. Needs {@code EDIT_PAGES}.
     *
     * @param slug   the new page's id
     * @param path   its public path; blank for {@code /<slug>}
     * @param title  its title in the site's default language; blank for none
     * @param master the master template to base it on; blank for a page that uses none
     */
    public PageDetail create(Caller caller, String siteId, String slug, String path, String title, String master,
                             Mode mode) {
        requireEditor(caller, siteId);
        Site site = site(siteId);
        return PageRefusals.translate(() -> {
            boolean standalone = blank(master);
            PageScaffold.Scaffold source = standalone ? new PageScaffold.Scaffold(PageScaffold.standalone(), null)
                    : PageScaffold.fromMaster(masters.readHtml(siteId, master.trim()).orElseThrow(
                            () -> new PageAuthoringException("missing-master", "no such master: " + master)));
            // Indexable, with no canonical or Cache-Control override; the editor sets these.
            Page page = new Page(blank(slug) ? "" : slug.trim(), blank(path) ? null : path.trim(), Map.of(),
                    List.of(), blank(title) ? Map.of() : Map.of(site.defaultLocale().getLanguage(), title.trim()),
                    Map.of(), "", standalone ? "_master" : master.trim(), true, false, null, null);
            if (!mode.applies()) {
                writer.checkCreate(siteId, page, source.thxml());
                Page asRead = page.withSlug(page.slug());
                Reading draft = new Reading(asRead, new PageStatus(false, null, false),
                        new Content(asRead, source.html(), source.thxml(), false), null);
                return view(caller, site, draft, check(site, draft.content()));
            }
            return written(caller, site, writer.withPageLock(siteId, page.slug(), () -> {
                writer.create(siteId, page, source.html(), source.thxml(), actor(caller));
                return read(site, page(siteId, page.slug()));
            }));
        });
    }

    /**
     * Applies a partial change to what {@link #get} returned. Needs {@code EDIT_PAGES}. Where the site's editorial
     * level says so, the change of a published page is kept as a pending revision instead of being written.
     *
     * @param fingerprint the {@code fingerprint} of the content the change was made from
     * @throws OperationException   {@code page.changed} when the content is no longer that one
     * @throws PageBlockedException when the quality checks refuse it
     */
    public Saved edit(Caller caller, String siteId, String slug, PageEdit change, String fingerprint, Mode mode) {
        requireEditor(caller, siteId);
        if (blank(fingerprint)) {
            throw new OperationException(Kind.INVALID, "page.fingerprint-required",
                    "Send the `fingerprint` you read with the page, so a change made since is not overwritten.",
                    "fingerprint", Map.of());
        }
        Site site = site(siteId);
        if (change.html().set() && change.html().value() == null) {
            throw new OperationException(Kind.INVALID, "page.html-required", "`html` cannot be null. Leave it out to "
                    + "keep the page's HTML, or send an empty string to empty it.", "html", Map.of());
        }
        AuditActor actor = actor(caller);
        boolean mayApprove = mayApprove(caller);
        return PageRefusals.translate(() -> {
            if (mode.applies()) {
                Edited done = writer.withPageLock(siteId, slug, () -> {
                    Reading now = unchanged(site, slug, fingerprint);
                    Content after = edited(now.content(), change, site);
                    SaveResult result = editorial.save(site, after.page(), after.html(), after.thxml(), mayApprove,
                            now.content().revision() ? now.fingerprint() : null, actor);
                    unblocked(result.blocking());
                    return new Edited(result.outcome(), read(site, page(siteId, slug)));
                });
                return new Saved(outcome(done.outcome()), written(caller, site, done.after()));
            }
            Reading now = writer.withPageLock(siteId, slug, () -> unchanged(site, slug, fingerprint));
            Content after = edited(now.content(), change, site);
            EditorialService.Check check = editorial.checkSave(site, now.live(), after.page(), after.html(),
                    after.thxml(), mayApprove);
            unblocked(check.blocking());
            boolean revision = check.outcome() == Outcome.SAVED_AS_REVISION;
            // An edit kept aside is submitted at once; one that is written ends the review of the change it includes.
            PageStatus status = revision
                    ? new PageStatus(now.live().published(), PageReview.submitted(actor.name(), Instant.now()), true)
                    : now.content().revision() ? new PageStatus(now.live().published(), null, false) : now.status();
            Reading result = new Reading(now.live(), status, new Content(check.page(), after.html(),
                    blank(after.thxml()) ? null : after.thxml(), revision), null);
            return new Saved(outcome(check.outcome()), view(caller, site, result,
                    check.report() == null ? check(site, result.content()) : check.report()));
        });
    }

    /** What a write did ({@code null}: nothing), and the page read in the same hold, before anyone else could write. */
    private record Edited(Outcome outcome, Reading after) {
    }

    /** The content {@code change} makes of {@code base}. */
    private static Content edited(Content base, PageEdit change, Site site) {
        String html = change.html().or(base.html());
        return new Content(change.applyTo(base.page(), site), html == null ? "" : html,
                change.thxml().or(base.thxml()), base.revision());
    }

    /** The page as it is, which must be as {@code fingerprint} says it was read. Call it under the page's lock. */
    private Reading unchanged(Site site, String slug, String fingerprint) {
        Reading now = read(site, page(site.id(), slug));
        if (!now.fingerprint().equals(fingerprint)) {
            throw PageRefusals.changed();
        }
        return now;
    }

    /**
     * Saves the whole page as the console's editor posts it. Needs {@code EDIT_PAGES}.
     *
     * @param revisionKey the pending revision's fingerprint when the editor was showing one, else blank
     * @param fingerprint the {@link Reading#fingerprint} of what the editor was opened on
     * @return whether it was saved or kept as a pending revision
     * @throws OperationException   {@code page.changed} when the content is no longer that one: somebody else saved the
     *                              page, or a change of it, meanwhile, and this save would silently undo theirs
     * @throws PageBlockedException when the quality checks refuse it
     */
    public Outcome save(Caller caller, String siteId, Page candidate, String html, String thxml, String revisionKey,
                        String fingerprint) {
        requireEditor(caller, siteId);
        Site site = site(siteId);
        PageEdit.requireLanguages(candidate.locales(), site);
        SaveResult result = PageRefusals.translate(() -> writer.withPageLock(siteId, candidate.slug(), () -> {
            page(siteId, candidate.slug());
            if (!writer.pending().fingerprint(siteId, candidate.slug()).equals(fingerprint)) {
                throw PageRefusals.changed();
            }
            return editorial.save(site, candidate, html, thxml, mayApprove(caller), revisionKey, actor(caller));
        }));
        unblocked(result.blocking());
        return result.outcome();
    }

    /**
     * Refreshes the parts of the page that come from its master template. Needs {@code EDIT_PAGES}; it is saved as an
     * edit is.
     *
     * @return what was done, or empty when nothing needed refreshing
     * @throws PageBlockedException when the quality checks refuse it
     */
    public Optional<Outcome> reseed(Caller caller, String siteId, String slug) {
        return Optional.ofNullable(PageRefusals.translate(() -> reseeded(caller, siteId, slug)).outcome());
    }

    /** {@link #reseed}, answered with the page as it then stands. */
    public Saved reseedAndRead(Caller caller, String siteId, String slug) {
        return PageRefusals.translate(() -> {
            Edited done = reseeded(caller, siteId, slug);
            return new Saved(done.outcome() == null ? "unchanged" : outcome(done.outcome()),
                    written(caller, site(siteId), done.after()));
        });
    }

    private Edited reseeded(Caller caller, String siteId, String slug) {
        requireEditor(caller, siteId);
        Site site = site(siteId);
        return writer.withPageLock(siteId, slug, () -> {
            page(siteId, slug);
            Optional<SaveResult> result = editorial.reseed(site, slug, mayApprove(caller), reseeder, actor(caller));
            result.ifPresent(r -> unblocked(r.blocking()));
            return new Edited(result.map(SaveResult::outcome).orElse(null), read(site, page(siteId, slug)));
        });
    }

    /**
     * Changes a page's id. Its path follows when it was {@code /<id>}. Needs {@code EDIT_PAGES}, and what publishing
     * needs when that moves a published address.
     *
     * @return the page under its new id
     */
    public PageSummary rename(Caller caller, String siteId, String slug, String to, Mode mode) {
        requireEditor(caller, siteId);
        Site site = site(siteId);
        String target = to == null ? "" : to.trim();
        // Both ids are held from the first look at the page to the last write: an edit that is under way finishes
        // first and travels with the page, and nothing is created under the new id between the check and the move.
        return PageRefusals.translate(() -> writer.withPageLocks(siteId, slug, target, () -> {
            Page page = page(siteId, slug);
            if (page.published() && ("/" + slug).equals(page.path()) && !mayChangeWhatIsLive(caller, site)) {
                throw PageRefusals.refuse(Kind.FORBIDDEN, "page.published", "The page is published at /" + slug
                        + ", and renaming it moves that address: that needs " + publishKeys(site) + ".",
                        "op.pages.rename.needsPublish");
            }
            if (target.equals(slug)) {
                return summary(siteId, page);
            }
            if (!mode.applies()) {
                return PageSummary.of(writer.checkRename(siteId, slug, target), editorial.status(siteId, page));
            }
            writer.rename(siteId, slug, target, actor(caller));
            return summary(siteId, page(siteId, target));
        }));
    }

    /**
     * Deletes a page and its sources. Needs {@code EDIT_PAGES}, and what publishing needs when the page is published.
     * A page with review work pending is refused. A draft needs {@code EDIT_PAGES} alone, one that was taken off the
     * site included: whoever may unpublish can therefore remove a published page in two steps on any site.
     *
     * @return the page as it was
     */
    public PageSummary delete(Caller caller, String siteId, String slug, Mode mode) {
        requireEditor(caller, siteId);
        Site site = site(siteId);
        return PageRefusals.translate(() -> writer.withPageLock(siteId, slug, () -> {
            Page page = page(siteId, slug);
            if (page.published() && !mayChangeWhatIsLive(caller, site)) {
                throw PageRefusals.refuse(Kind.FORBIDDEN, "page.published", "The page is published, and deleting it "
                        + "takes it off the site: that needs " + publishKeys(site) + ".",
                        "op.pages.delete.needsPublish");
            }
            if (writer.hasPendingWork(siteId, slug)) {
                throw PageRefusals.refuse(Kind.CONFLICT, "page.review-pending", "The page has pending review work. "
                        + "Approve it, or withdraw it, before deleting the page.", "op.pages.delete.pending");
            }
            PageSummary was = summary(siteId, page);
            if (mode.applies()) {
                writer.delete(siteId, slug, actor(caller));
            }
            return was;
        }));
    }

    /**
     * Publishes a draft. Needs {@code DISABLE_PAGES}, and {@code APPROVE_PAGES} on a site that reviews its pages. A
     * published page stays as it is.
     *
     * @throws PageBlockedException when the quality checks refuse it
     */
    public PageSummary publish(Caller caller, String siteId, String slug, Mode mode) {
        requirePublisher(caller, siteId);
        Site site = site(siteId);
        return visibility(siteId, slug, false, mode, () -> {
            unblocked(mode.applies() ? editorial.publish(site, slug, mayApprove(caller), actor(caller))
                    : editorial.checkPublish(site, slug, mayApprove(caller)));
        });
    }

    /** Takes a page off the site, keeping it as a draft. Needs {@code DISABLE_PAGES}. */
    public PageSummary unpublish(Caller caller, String siteId, String slug, Mode mode) {
        requirePublisher(caller, siteId);
        return visibility(siteId, slug, true, mode, () -> {
            if (mode.applies()) {
                writer.setDraft(siteId, slug, true, actor(caller));
            }
        });
    }

    /** Sends a draft, or a change that was sent back, to review. Needs {@code EDIT_PAGES}. */
    public PageSummary submit(Caller caller, String siteId, String slug) {
        requireEditor(caller, siteId);
        page(siteId, slug);
        return PageRefusals.translate(() -> {
            editorial.submit(site(siteId), slug, actor(caller));
            return summary(siteId, page(siteId, slug));
        });
    }

    /**
     * Takes a page out of review. A pending change of a published page is discarded; a draft stays as it is. Needs
     * {@code EDIT_PAGES}.
     */
    public PageSummary withdraw(Caller caller, String siteId, String slug) {
        requireEditor(caller, siteId);
        page(siteId, slug);
        return PageRefusals.translate(() -> {
            editorial.withdraw(site(siteId), slug, actor(caller));
            return summary(siteId, page(siteId, slug));
        });
    }

    // --- checks before a body is read ----------------------------------------------------------------

    /** Refuses a caller that may not write pages, before anything is read from a request body. */
    public void requireEditor(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.EDIT_PAGES);
    }

    // --- internals ----------------------------------------------------------------------------------

    /** What an editor works on: the pending change of a page when there is one, else the page itself. */
    public record Content(Page page, String html, String thxml, boolean revision) {
    }

    /**
     * A page and its content as they stood at one moment.
     *
     * @param live        the page itself, whatever change of it is pending
     * @param status      where it stands
     * @param content     what its editor works on
     * @param fingerprint identifies {@code content}; {@code null} when it is only what a dry run would leave
     */
    public record Reading(Page live, PageStatus status, Content content, String fingerprint) {
    }

    /** {@link #read} in a hold of its own. */
    private Reading reading(Site site, String slug) {
        return writer.withPageLock(site.id(), slug, () -> read(site, page(site.id(), slug)));
    }

    /** Reads everything there is to know of {@code live} but what rendering it shows. Call it under its lock. */
    Reading read(Site site, Page live) {
        String siteId = site.id();
        Optional<PendingRevisionStore.Revision> revision = writer.pending().revision(siteId, live.slug());
        Content content = revision
                .map(rev -> new Content(rev.page().withDraft(live.draft()), rev.html(), rev.thxml(), true))
                .orElseGet(() -> new Content(live, writer.readBody(siteId, live.slug()).orElse(""),
                        writer.readLogic(siteId, live.slug()).orElse(null), false));
        return new Reading(live, editorial.status(siteId, live), content,
                writer.pending().fingerprint(siteId, live.slug()));
    }

    private PageDetail detail(Caller caller, Site site, Reading reading) {
        return view(caller, site, reading, inspect(site, reading));
    }

    /**
     * {@link #detail} after a write. The write stands whatever happens now, so a server that cannot render the page
     * says so among the findings instead of answering that the call failed.
     */
    private PageDetail written(Caller caller, Site site, Reading reading) {
        QualityReport report;
        try {
            report = inspected(site, reading);
        } catch (ScratchUnavailableException e) {
            log.error("{}/{} was written, but could not be checked", site.id(), reading.live().slug(), e);
            report = QualityReport.of(List.of(Finding.warning("checksUnavailable", "The change was made, but the "
                    + "quality checks did not run: the server could not write the temporary files they need.")));
        }
        return view(caller, site, reading, report);
    }

    /**
     * What the quality checks find in {@code reading}'s content, in the page's main language. The page itself is
     * rendered from its own files, so that the widgets set up for it take part. Those files may have been replaced
     * since they were read; the findings are then taken again from the content that was read, because they are answered
     * beside it and beside its fingerprint.
     */
    private QualityReport inspected(Site site, Reading reading) {
        Content content = reading.content();
        if (!content.revision()) {
            QualityReport report = gate.inspectStored(site, content.page(), mainLanguage(site, content.page()));
            if (writer.pending().fingerprint(site.id(), content.page().slug()).equals(reading.fingerprint())) {
                return report;
            }
        }
        return check(site, content);
    }

    /**
     * {@link #inspected} for a read. A server that cannot write the temporary files a check needs still shows the page,
     * with a warning in place of the findings: reading may be all that works.
     */
    public QualityReport inspect(Site site, Reading reading) {
        return orSaid(site, reading.content().page(), () -> inspected(site, reading));
    }

    /** {@link #inspect(Site, Reading)} for content that need not be stored: an edit, or a change under review. */
    public QualityReport inspect(Site site, Page page, String html, String thxml) {
        return orSaid(site, page, () -> gate.inspect(site, page, html, thxml, mainLanguage(site, page)));
    }

    private static QualityReport orSaid(Site site, Page page, Supplier<QualityReport> checks) {
        try {
            return checks.get();
        } catch (ScratchUnavailableException e) {
            log.error("{}/{} could not be checked", site.id(), page.slug(), e);
            return QualityReport.of(List.of(Finding.warning("checksUnavailable", "The quality checks did not run: the "
                    + "server could not write the temporary files they need.")));
        }
    }

    /** What the quality checks find in {@code content}, whether or not it is stored. */
    private QualityReport check(Site site, Content content) {
        return gate.inspect(site, content.page(), content.html(), content.thxml(),
                mainLanguage(site, content.page()));
    }

    /** The page's main language as the site has it, which is the one its texts are kept in. */
    public static Locale mainLanguage(Site site, Page page) {
        Locale main = page.primaryLocale(site.defaultLocale());
        return Objects.requireNonNullElse(ContentUrls.ownLocale(main, site.locales()), main);
    }

    private PageDetail view(Caller caller, Site site, Reading reading, QualityReport report) {
        Content content = reading.content();
        Page live = reading.live();
        return new PageDetail(live.slug(), reading.status().key(), live.published(),
                content.revision() ? "revision" : "live", reading.fingerprint(),
                !editorial.publishesDirectly(site, live, mayApprove(caller)), ReviewOut.of(reading.status().review()),
                PageSettings.of(content.page()), content.html(), content.thxml(),
                findings(site, content.page(), report));
    }

    /** The checks' findings, then the advice about the page's paths. */
    List<FindingOut> findings(Site site, Page page, QualityReport report) {
        List<FindingOut> all = new ArrayList<>(report.findings().stream().map(FindingOut::of).toList());
        advisories.of(site, page).forEach(a -> all.add(FindingOut.of(a)));
        return List.copyOf(all);
    }

    private PageSummary visibility(String siteId, String slug, boolean draft, Mode mode, Runnable change) {
        Reading before = reading(site(siteId), slug);
        return PageRefusals.translate(() -> {
            change.run();
            if (mode.applies()) {
                return summary(siteId, page(siteId, slug));
            }
            PageStatus status = before.status();
            // Publishing a draft clears the review it waited in; anything else leaves the review as it is.
            boolean clears = !draft && before.live().draft() && !status.hasRevision();
            return PageSummary.of(before.live().withDraft(draft),
                    new PageStatus(!draft, clears ? null : status.review(), status.hasRevision()));
        });
    }

    PageSummary summary(String siteId, Page page) {
        return PageSummary.of(page, editorial.status(siteId, page));
    }

    /** How the admin API names an outcome. */
    public static String outcome(Outcome outcome) {
        return outcome == Outcome.SAVED_AS_REVISION ? "saved-as-revision" : "saved";
    }

    static void unblocked(List<Finding> blocking) {
        if (!blocking.isEmpty()) {
            throw new PageBlockedException(blocking);
        }
    }

    static AuditActor actor(Caller caller) {
        return new AuditActor(caller.auditActor(), caller.auditDetail());
    }

    Site site(String siteId) {
        return sites.find(siteId).orElseThrow(() -> new OperationException(Kind.NOT_FOUND, "site.not-found",
                "There is no site '" + siteId + "'."));
    }

    /** The page, or {@code page.not-found}; a preview's scratch page is no page. */
    Page page(String siteId, String slug) {
        return Optional.ofNullable(slug).filter(s -> !s.startsWith(PageAuthoringValidator.SCRATCH_SLUG_PREFIX))
                .flatMap(s -> pages.find(siteId, s))
                .orElseThrow(() -> PageRefusals.notFound("op.pages.error.no-such-page"));
    }

    private boolean mayApprove(Caller caller) {
        return guard.may(caller, Permissions.APPROVE_PAGES);
    }

    private boolean mayChangeWhatIsLive(Caller caller, Site site) {
        return guard.may(caller, Permissions.DISABLE_PAGES)
                && (!site.editorial().requiresReview() || mayApprove(caller));
    }

    private static String publishKeys(Site site) {
        return site.editorial().requiresReview() ? "`DISABLE_PAGES` and `APPROVE_PAGES`" : "`DISABLE_PAGES`";
    }

    private void requireReader(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.EDIT_PAGES, Permissions.DISABLE_PAGES);
    }

    private void requirePublisher(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.DISABLE_PAGES);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
