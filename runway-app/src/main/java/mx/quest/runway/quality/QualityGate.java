package mx.quest.runway.quality;

import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import mx.quest.runway.page.ContentUrls;
import mx.quest.runway.page.Page;
import mx.quest.runway.page.PageAuthoringValidator;
import mx.quest.runway.page.PageWriteService;
import mx.quest.runway.page.ScratchUnavailableException;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteViews;
import mx.quest.runway.spi.model.Finding;
import mx.quest.runway.spi.model.Severity;
import mx.quest.runway.web.DraftRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Runs the quality checks over page content that is <b>not</b> (or not yet) the page's live files — an edit being
 * saved, a pending revision being approved — and decides what blocks publishing on a site that enforces quality.
 *
 * <p>The render pipeline reads templates from disk, so candidate content is written to a per-call, non-routable
 * preview <b>scratch</b> page ({@link PageAuthoringValidator#SCRATCH_SLUG_PREFIX}), rendered, and deleted in a
 * {@code finally} — the same mechanism the editor's unsaved-draft preview uses. The checks then inspect the
 * rendered markup against the candidate's metadata under its <b>real</b> slug, so a site-wide check (duplicate
 * title) compares the page with its siblings, not with a throwaway name.
 *
 * <p><b>What blocks:</b> only {@link Severity#ERROR} findings, plus a render that fails outright (a page that
 * cannot be rendered is broken, whatever the checks would have said). Warnings and infos never block. The gate is
 * run for <em>every</em> locale the page is offered in, because a title missing in one language is just as
 * missing there.
 *
 * <p>A scratch page that cannot be written is no finding: it is thrown as {@link ScratchUnavailableException}, so a
 * full disk never reads as an error in somebody's page.
 */
@Component
public class QualityGate {

    private static final Logger log = LoggerFactory.getLogger(QualityGate.class);

    /** The code of the synthetic error reported when the candidate cannot be rendered at all. */
    public static final String RENDER_FAILED = "renderFailed";

    private final PageWriteService writer;
    private final DraftRenderer renderer;
    private final PageQualityService quality;

    public QualityGate(PageWriteService writer, DraftRenderer renderer, PageQualityService quality) {
        this.writer = writer;
        this.renderer = renderer;
        this.quality = quality;
    }

    /**
     * Renders {@code candidate}'s content ({@code html}/{@code thxml}) in {@code locale} and runs every check.
     * A render failure yields a report holding just the {@link #RENDER_FAILED} error.
     */
    public QualityReport inspect(Site site, Page candidate, String html, String thxml, Locale locale) {
        return onScratch(site, candidate, html, thxml, scratch -> inspectAs(site, candidate, scratch, locale));
    }

    /**
     * As {@link #inspect(Site, Page, String, String, Locale)}, for a page exactly as it is stored: rendered under its
     * own id, so widgets set up for this page render as they do for visitors.
     */
    public QualityReport inspectStored(Site site, Page page, Locale locale) {
        return inspectAs(site, page, page, locale);
    }

    /** Renders {@code stored}, a page there are files for, and checks the outcome as {@code page}'s. */
    private QualityReport inspectAs(Site site, Page page, Page stored, Locale locale) {
        String rendered;
        try {
            rendered = renderStored(site, stored, locale);
        } catch (RuntimeException ex) {
            log.warn("quality render failed for {}/{}", site.id(), page.slug(), ex);
            return QualityReport.of(List.of(Finding.error(RENDER_FAILED, "the page could not be rendered")));
        }
        return quality.inspect(SiteViews.toView(site), page, locale, rendered);
    }

    /** The HTML a page renders to in {@code locale} exactly as it is stored. Links are relative. */
    public String renderStored(Site site, Page page, Locale locale) {
        return renderer.render(site, page, locale, "");
    }

    /**
     * What the gate says of a candidate.
     *
     * @param blocking every {@code ERROR} across the page's locales, each distinct (code, message) once, in the order
     *                 first seen; empty means "may publish"
     * @param main     everything found in the page's main language
     */
    public record Verdict(List<Finding> blocking, QualityReport main) {
    }

    /** The findings that block publishing {@code candidate}; empty means "may publish". */
    public List<Finding> blocking(Site site, Page candidate, String html, String thxml) {
        return judge(site, candidate, html, thxml).blocking();
    }

    /** Checks {@code candidate} in every locale it is offered in. */
    public Verdict judge(Site site, Page candidate, String html, String thxml) {
        return onScratch(site, candidate, html, thxml, scratch -> {
            Map<String, Finding> errors = new LinkedHashMap<>();
            QualityReport main = null;
            for (Locale locale : locales(site, candidate)) {
                QualityReport report = inspectAs(site, candidate, scratch, locale);
                main = main == null ? report : main;
                for (Finding finding : report.ofSeverity(Severity.ERROR)) {
                    errors.putIfAbsent(finding.code() + '|' + finding.message(), finding);
                }
            }
            return new Verdict(List.copyOf(errors.values()), main);
        });
    }

    /** The locales the page is offered in, its main one first. */
    private static List<Locale> locales(Site site, Page page) {
        Set<Locale> ordered = new LinkedHashSet<>();
        ordered.add(served(site, page.primaryLocale(site.defaultLocale())));
        page.locales().forEach(locale -> ordered.add(served(site, locale)));
        return List.copyOf(ordered);
    }

    /** The site's own form of a page's locale, or the locale itself when the site no longer has it. */
    private static Locale served(Site site, Locale locale) {
        return Objects.requireNonNullElse(ContentUrls.ownLocale(locale, site.locales()), locale);
    }

    /**
     * The HTML {@code html}/{@code thxml} render to in {@code locale} under {@code candidate}'s metadata, through a
     * scratch page deleted before this returns. Links are relative.
     *
     * @throws ScratchUnavailableException when the scratch page cannot be written
     * @throws RuntimeException            when the page, its logic or its master cannot be rendered
     */
    public String render(Site site, Page candidate, String html, String thxml, Locale locale) {
        return onScratch(site, candidate, html, thxml, scratch -> renderStored(site, scratch, locale));
    }

    /** Runs {@code work} on a scratch page holding the candidate, however many renders that takes. */
    private <T> T onScratch(Site site, Page candidate, String html, String thxml, Function<Page, T> work) {
        String scratchSlug = PageAuthoringValidator.SCRATCH_SLUG_PREFIX
                + UUID.randomUUID().toString().replace("-", "");
        // The candidate's own metadata under a throwaway, never-routable slug, always a draft.
        Page scratch = candidate.renamedTo(scratchSlug, candidate.path()).withDraft(true);
        try {
            writer.writeScratch(site.id(), scratch, html, thxml);
            return work.apply(scratch);
        } finally {
            try {
                writer.delete(site.id(), scratchSlug);
            } catch (UncheckedIOException e) {
                // The outcome stands whether or not the file goes; PreviewScratchSweeper takes what is left.
                log.warn("could not delete the scratch page {}/{}", site.id(), scratchSlug, e);
            }
        }
    }
}
