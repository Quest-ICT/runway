package mx.quest.runway.quality;

import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import mx.quest.runway.content.PathOwnership;
import mx.quest.runway.page.Page;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteViews;
import mx.quest.runway.spi.model.Severity;
import org.springframework.stereotype.Component;

/**
 * Advice about a page's URL paths: words joined by underscores, characters that need encoding, uppercase letters, one
 * path for every language, and content a page hides by taking its address. Shown in the page editor's quality panel and
 * in the admin API's page reads. Advice only: none of it ever blocks a save or a publication.
 */
@Component
public class PathAdvisories {

    private final PathOwnership pathOwnership;

    public PathAdvisories(PathOwnership pathOwnership) {
        this.pathOwnership = pathOwnership;
    }

    /**
     * One piece of advice.
     *
     * @param severity warning or info, never error
     * @param code     its stable identity; the console's text is {@code op.pages.quality.<code>}
     * @param message  the English sentence
     * @param args     the arguments of the console's text
     */
    public record Advisory(Severity severity, String code, String message, Object[] args) {

        static Advisory of(Severity severity, String code, String pattern, Object... args) {
            return new Advisory(severity, code, new MessageFormat(pattern, Locale.ROOT).format(args), args);
        }
    }

    /**
     * The advisories for {@code page} as it would be saved (which need not be the stored page). They are not SPI
     * {@code PageQualityCheck}s: each needs the page's raw {@code path}/{@code localizedPaths} for EVERY locale (and
     * one needs the content-source path claims), which the frozen {@code PageView} boundary does not expose — it
     * carries only the canonical URL of the one locale being inspected. A kernel check that re-read the page from
     * the store to get them would inspect the SAVED page, not the edit or revision under review, and so report on
     * the wrong content. They are advisories (warning/info), so they never take part in enforcement either way.
     */
    public List<Advisory> of(Site site, Page page) {
        List<Advisory> views = new ArrayList<>();

        // Kernel-computed i18n/URL advisory: on a multilingual site whose page URLs are not localized, the
        // unprefixed default-locale URL keeps whatever slug it was authored with — so after the default locale
        // is changed the slug no longer matches the content language (e.g. a Spanish page served at "/about").
        // This is NOT an SPI quality check because it needs the page's raw path/localizedPaths, which the frozen
        // PageView boundary deliberately does not expose.
        if (urlsNotLocalized(page, site)) {
            views.add(Advisory.of(Severity.INFO, "i18nPath",
                    "URLs are not localized: every language uses the path {0}. Set a path per language, so "
                            + "each URL matches its content language.", page.path()));
        }

        // Underscore-in-path advisory: hyphens are the URL-slug word separator (search engines split on '-' but
        // read '_' as a word joiner), so an underscore in a path is a bad practice worth flagging.
        String underscored = underscoreInAnyPath(page);
        if (underscored != null) {
            views.add(Advisory.of(Severity.WARNING, "underscorePath",
                    "The URL path {0} uses underscores; prefer hyphens (-).", underscored));
        }

        // Improper-characters advisory: a clean URL path is letters, digits and hyphens; a space or a symbol
        // (? # % & …) has to be percent-encoded. Because Runway routes paths by an EXACT, case-sensitive match
        // (PageStore.findByPath) that never decodes, such a path is fragile and often unreachable at the URL a
        // visitor would type. Non-ASCII LETTERS are handled by the softer, separate advisory below — they are
        // valid (if encoded), so they get a nuanced message, not this "characters that don't belong" one.
        String improper = improperCharsInAnyPath(page);
        if (improper != null) {
            views.add(Advisory.of(Severity.WARNING, "improperCharsPath",
                    "The URL path {0} has characters that must be percent-encoded; use "
                            + "lowercase letters, numbers and hyphens (-).", improper));
        }

        // Non-ASCII-letters advisory (softer than "improper"): an accented/other-script LETTER (é, ñ, ü, …) is a
        // VALID URL character but is percent-encoded in links (/niños → /ni%C3%B1os), which looks messy and can
        // break in older tooling. It is acceptable — even natural — for a slug aimed at that language's readers,
        // so the message explains the trade-off rather than telling the author to strip it. Kept distinct from
        // the improper (spaces/symbols) advisory precisely so each can give the right advice.
        String nonAscii = nonAsciiLetterInAnyPath(page);
        if (nonAscii != null) {
            views.add(Advisory.of(Severity.WARNING, "nonAsciiPath",
                    "The URL path {0} uses non-ASCII letters; these work but are "
                            + "percent-encoded in links. A plain-ASCII slug is more portable.", nonAscii));
        }

        // Shadowed-content advisory (the visibility triple's page-editor leg):
        // a REAL page always wins a contested URL, so if a content source (a blog entry, any plugin content)
        // also serves one of this page's paths, that content silently becomes unreachable. Say so here, where
        // the page author is looking — the conflicts panel on the Pages screen shows the same fact site-wide.
        java.util.LinkedHashSet<Locale> advisoryLocales = new java.util.LinkedHashSet<>();
        advisoryLocales.add(site.defaultLocale()); // the always-served URL space first (mirrors the router)
        advisoryLocales.addAll(site.locales());
        // ONE contributed-enumeration pass; each locale is then a map probe (not a re-enumeration).
        java.util.Map<String, List<String>> claimsByPath = pathOwnership.claimsByPath(SiteViews.toView(site));
        for (Locale siteLocale : advisoryLocales) {
            String pagePath = page.pathFor(siteLocale);
            List<String> claims = claimsByPath.getOrDefault(siteLocale.getLanguage() + '|' + pagePath, List.of());
            if (!claims.isEmpty()) {
                views.add(Advisory.of(Severity.WARNING, "pathShadowsContent",
                        "The path {0} is also served by plugin content ({1}). The page wins: that content is "
                                + "unreachable while this page is published there.", pagePath,
                        String.join(", ", claims)));
                break; // one advisory is enough; the conflicts panel lists every locale's collision
            }
        }

        // Uppercase advisory: URL paths are case-sensitive (RFC 3986) and Runway matches them exactly, so an
        // uppercase slug serves only at that exact casing — "/About" and "/about" are different addresses, a
        // broken-link / duplicate-URL risk. Prefer all-lowercase.
        String uppercased = uppercaseInAnyPath(page);
        if (uppercased != null) {
            views.add(Advisory.of(Severity.WARNING, "uppercasePath",
                    "The URL path {0} has uppercase letters; URLs are case-sensitive, so "
                            + "prefer all-lowercase.", uppercased));
        }
        return views;
    }

    /**
     * The first of the page's URL paths (its default {@link Page#path()} or any per-locale override) that uses
     * an underscore, or {@code null} if none — hyphens are the URL-slug word separator; underscores are a slug
     * bad practice. Package-private and pure for unit testing.
     */
    static String underscoreInAnyPath(Page page) {
        if (page.path() != null && page.path().indexOf('_') >= 0) {
            return page.path();
        }
        for (String localized : page.localizedPaths().values()) {
            if (localized != null && localized.indexOf('_') >= 0) {
                return localized;
            }
        }
        return null;
    }

    /**
     * A character that does NOT belong in a clean URL path: anything other than a letter (of ANY script —
     * {@code \p{L}}, so an accented localized slug like {@code /café} is NOT flagged), an ASCII digit, or one
     * of the URL-safe path punctuation marks {@code - . _ ~ /}. Matches spaces and symbols ({@code ? # % & +}
     * …), which must be percent-encoded. ({@code _} is allowed here because underscores have their own,
     * softer, best-practice advisory; uppercase letters likewise — they are letters, flagged separately.)
     */
    private static final Pattern IMPROPER_PATH_CHAR = Pattern.compile("[^\\p{L}0-9._~/-]");

    /**
     * The first of the page's URL paths (its default {@link Page#path()} or any per-locale override) that
     * contains a character that does not belong in a clean URL (see {@link #IMPROPER_PATH_CHAR}), or {@code
     * null} if none. Such characters must be percent-encoded, which makes links fragile and — because Runway
     * routes paths by an exact, undecoded, case-sensitive match — can leave the page unreachable at the URL a
     * visitor would type. Package-private and pure for unit testing.
     */
    static String improperCharsInAnyPath(Page page) {
        if (hasImproperChar(page.path())) {
            return page.path();
        }
        for (String localized : page.localizedPaths().values()) {
            if (hasImproperChar(localized)) {
                return localized;
            }
        }
        return null;
    }

    private static boolean hasImproperChar(String path) {
        return path != null && IMPROPER_PATH_CHAR.matcher(path).find();
    }

    /**
     * The first of the page's URL paths (its default {@link Page#path()} or any per-locale override) that
     * contains a non-ASCII letter (an accented or other-script letter such as {@code é ñ ü}), or {@code null}
     * if none. Such letters are valid URL characters but are percent-encoded in links; this is a softer
     * advisory than {@link #improperCharsInAnyPath} (which is about characters that must never appear), and it
     * matches only LETTERS — a non-ASCII symbol/emoji is not a letter and is caught by the improper advisory
     * instead, so the two never double-report the same character. Package-private and pure for unit testing.
     */
    static String nonAsciiLetterInAnyPath(Page page) {
        if (hasNonAsciiLetter(page.path())) {
            return page.path();
        }
        for (String localized : page.localizedPaths().values()) {
            if (hasNonAsciiLetter(localized)) {
                return localized;
            }
        }
        return null;
    }

    /** Any letter outside the ASCII range, by code point (accented/other-script letters; not symbols/emoji). */
    private static boolean hasNonAsciiLetter(String path) {
        return path != null && path.codePoints().anyMatch(cp -> cp > 0x7F && Character.isLetter(cp));
    }

    /**
     * The first of the page's URL paths (its default {@link Page#path()} or any per-locale override) that
     * contains an uppercase letter of ANY script (so {@code /Éxito} is flagged, not only {@code /Exito}), or
     * {@code null} if none. URL paths are case-sensitive (RFC 3986) and Runway matches them with an exact
     * {@code String.equals} ({@code PageStore.findByPath}), so an uppercase slug serves only at that exact
     * casing — a broken-link / duplicate-URL risk that is independent of the letter's script. Package-private
     * and pure for unit testing.
     */
    static String uppercaseInAnyPath(Page page) {
        if (hasUppercase(page.path())) {
            return page.path();
        }
        for (String localized : page.localizedPaths().values()) {
            if (hasUppercase(localized)) {
                return localized;
            }
        }
        return null;
    }

    /** Any uppercase letter, by code point (so supplementary and non-ASCII uppercase letters count too). */
    private static boolean hasUppercase(String path) {
        return path != null && path.codePoints().anyMatch(Character::isUpperCase);
    }

    /**
     * Whether this page — <b>offered in more than one language</b> — uses one URL path for every locale (no
     * per-locale slug override): the standing condition that lets a default-locale change strand a page at a
     * slug in the wrong language. Scoped to the page's own locales (a page offered in a single language has no
     * other-locale URL to mismatch, even on a multilingual site). Package-private and pure for unit testing.
     */
    static boolean urlsNotLocalized(Page page, Site site) {
        // The locales this page is actually offered in (an empty declaration means site-default only).
        List<Locale> pageLocales = page.locales().isEmpty() ? List.of(site.defaultLocale()) : page.locales();
        if (pageLocales.size() <= 1) {
            return false; // offered in a single language: nothing to localize
        }
        String defaultPath = page.pathFor(site.defaultLocale());
        return pageLocales.stream()
                .filter(loc -> !loc.equals(site.defaultLocale()))
                .allMatch(loc -> page.pathFor(loc).equals(defaultPath));
    }
}
