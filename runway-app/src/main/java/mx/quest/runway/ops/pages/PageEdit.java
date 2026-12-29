package mx.quest.runway.ops.pages;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.page.LocaleNegotiator;
import mx.quest.runway.page.Page;
import mx.quest.runway.site.Site;
import mx.quest.runway.storage.PathSafety;

/**
 * A partial change of a page. A field that is not set keeps its value. The maps merge: a key with a value sets it, a
 * key with {@code null} removes it, a key not named stays, and {@code null} for the whole map empties it.
 *
 * <p>Unlike the editor's form, which drops what it cannot use, a value that would be ignored is refused, so a program
 * never believes it set something it did not.
 */
public record PageEdit(Patch<String> path, Patch<Map<String, String>> localizedPaths, Patch<List<String>> locales,
                       Patch<Map<String, String>> title, Patch<Map<String, String>> description,
                       Patch<String> activeNav, Patch<String> template, Patch<String> author,
                       Patch<String> publishedOn, Patch<String> canonical, Patch<String> cacheControl,
                       Patch<Boolean> noindex, Patch<Boolean> nosnippet, Patch<Boolean> gone,
                       Patch<Map<String, String>> params, Patch<String> html, Patch<String> thxml) {

    /** {@code base} with this change's settings applied; its id and draft state are kept. */
    Page applyTo(Page base, Site site) {
        Map<String, String> paths = byLanguage("localizedPaths", base.localizedPaths(), localizedPaths, site);
        paths.forEach((language, value) -> {
            if (!PathSafety.isSafePagePath(value)) {
                throw invalid("page.unsafe-path", "The path for `" + language + "` starts with `/`, has no `//` or "
                        + "`..`, and is not one that Runway keeps for itself.", "localizedPaths." + language);
            }
        });
        return new Page(base.slug(), text(path, base.path()) == null ? "/" + base.slug() : text(path, base.path()),
                paths, locales(base, site), byLanguage("title", base.title(), title, site),
                byLanguage("description", base.description(), description, site),
                text(activeNav, base.activeNav()), text(template, base.template()), base.draft(),
                flag(noindex, base.noindex()), text(canonical, base.canonical()),
                text(cacheControl, base.cacheControl()), params(base), text(author, base.author()),
                publishedOn.set() ? date(publishedOn.value()) : base.publishedAt(), flag(nosnippet, base.nosnippet()),
                flag(gone, base.gone()));
    }

    /**
     * The locales, each as the site has it: every address compares whole locales, so {@code es} stored for a site that
     * speaks {@code es-MX} would name a language the site does not offer.
     */
    private List<Locale> locales(Page base, Site site) {
        if (!locales.set()) {
            return base.locales();
        }
        if (locales.value() == null) {
            return List.of();
        }
        return locales.value().stream().map(tag -> language(tag, site, "locales")).distinct().toList();
    }

    private Map<String, String> params(Page base) {
        if (!params.set()) {
            return base.params();
        }
        Map<String, String> merged = new LinkedHashMap<>();
        if (params.value() != null) {
            merged.putAll(base.params());
            params.value().forEach((key, value) -> {
                if (key.isBlank()) {
                    throw invalid("page.invalid-param", "A parameter needs a name.", "params");
                }
                if (value == null) {
                    merged.remove(key.trim());
                } else {
                    merged.put(key.trim(), value);
                }
            });
        }
        return merged;
    }

    private static Map<String, String> byLanguage(String field, Map<String, String> current,
                                                  Patch<Map<String, String>> change, Site site) {
        if (!change.set()) {
            return current;
        }
        Map<String, String> merged = new LinkedHashMap<>();
        if (change.value() != null) {
            merged.putAll(current);
            Set<String> named = new HashSet<>();
            change.value().forEach((tag, value) -> {
                boolean removes = value == null || value.isBlank();
                Locale own = LocaleNegotiator.resolve(tag, site);
                // Removing a language the site no longer has is how it is cleaned up, so only a value needs one it has.
                String language = own != null || !removes ? language(tag, site, field).getLanguage() : tag;
                if (!named.add(language)) {
                    throw invalid("page.invalid-locale", "`" + field + "` names the language `" + language
                            + "` twice.", field);
                }
                if (removes) {
                    merged.remove(language);
                } else {
                    merged.put(language, value.trim());
                }
            });
        }
        return merged;
    }

    /** Refuses a page offered in a language in which visitors could not reach it on this site. */
    static void requireLanguages(List<Locale> declared, Site site) {
        declared.forEach(locale -> language(locale.toLanguageTag(), site, "locales"));
    }

    /** The site's own locale that {@code tag} names; one in which visitors could not reach the page is refused. */
    private static Locale language(String tag, Site site, String field) {
        Locale own = LocaleNegotiator.resolve(tag, site);
        if (own == null) {
            throw invalid("page.invalid-locale", "`" + field + "` takes the languages of this site: "
                    + Stream.concat(Stream.of(site.defaultLocale()), site.locales().stream()).distinct()
                    .filter(l -> l.equals(LocaleNegotiator.resolve(l.toLanguageTag(), site)))
                    .map(Locale::toLanguageTag).collect(Collectors.joining(", ")) + ".", field)
                    .withConsoleMessage("op.pages.error.invalid-locale", tag);
        }
        return own;
    }

    private static java.time.Instant date(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim()).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException e) {
            throw invalid("page.invalid-date", "`publishedOn` is a date such as `2026-12-28`.", "publishedOn");
        }
    }

    private static String text(Patch<String> change, String current) {
        String value = change.or(current);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static boolean flag(Patch<Boolean> change, boolean current) {
        return Boolean.TRUE.equals(change.or(current));
    }

    private static OperationException invalid(String code, String detail, String field) {
        return new OperationException(Kind.INVALID, code, detail, field, Map.of());
    }
}
