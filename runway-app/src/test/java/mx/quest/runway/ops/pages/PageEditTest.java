package mx.quest.runway.ops.pages;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.page.Page;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import org.junit.jupiter.api.Test;

/** What each field of a page edit does when it is absent, {@code null}, blank, or names a language. */
class PageEditTest {

    private static final Site REGIONAL = site("es-MX", "pt-BR", "en");
    private static final Page BASE = new Page("about", "/us", Map.of("es", "/nosotros", "fr", "/nous"),
            List.of(Locale.forLanguageTag("es-MX")), Map.of("es", "Nosotros", "fr", "Nous"), Map.of("es", "Quienes"),
            "about", "_wide", false, true, "https://x.test/a", "no-store", Map.of("tone", "calm", "size", "big"), "Ada",
            Instant.parse("2026-02-03T00:00:00Z"), true, true);

    private static Site site(String... tags) {
        List<Locale> locales = Arrays.stream(tags).map(Locale::forLanguageTag).toList();
        return new Site("acme", "Acme", List.of("acme.test"), locales.get(0), locales, null, SiteStatus.ACTIVE);
    }

    /** An edit of the fields a test sets; the rest stay. */
    private static final class Change {
        private Patch<String> path = Patch.keep();
        private Patch<Map<String, String>> localizedPaths = Patch.keep();
        private Patch<List<String>> locales = Patch.keep();
        private Patch<Map<String, String>> title = Patch.keep();
        private Patch<String> text = Patch.keep();
        private Patch<Boolean> flag = Patch.keep();
        private Patch<Map<String, String>> params = Patch.keep();

        Page on(Site site) {
            return new PageEdit(path, localizedPaths, locales, title, Patch.keep(), text, text, text, text, text, text,
                    flag, flag, flag, params, Patch.keep(), Patch.keep()).applyTo(BASE, site);
        }
    }

    private static Page locales(Site site, String... tags) {
        Change change = new Change();
        change.locales = Patch.of(List.of(tags));
        return change.on(site);
    }

    private static Page title(Site site, String tag, String value) {
        Change change = new Change();
        Map<String, String> title = new LinkedHashMap<>();
        title.put(tag, value);
        change.title = Patch.of(title);
        return change.on(site);
    }

    private static void refused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(OperationException.class,
                e -> assertThat(e.code()).isEqualTo(code));
    }

    @Test
    void whatIsNotNamedStays() {
        assertThat(new Change().on(REGIONAL)).isEqualTo(BASE);
    }

    @Test
    void nullClearsAFieldAndAPathGoesBackToTheId() {
        Change change = new Change();
        change.path = Patch.of(null);
        change.localizedPaths = Patch.of(null);
        change.locales = Patch.of(null);
        change.title = Patch.of(null);
        change.text = Patch.of(null);
        change.flag = Patch.of(null);
        change.params = Patch.of(null);
        Page cleared = change.on(REGIONAL);
        assertThat(cleared.path()).isEqualTo("/about");
        assertThat(cleared.localizedPaths()).isEmpty();
        assertThat(cleared.locales()).isEmpty();
        assertThat(cleared.title()).isEmpty();
        assertThat(cleared.description()).as("not named").isEqualTo(BASE.description());
        assertThat(cleared.activeNav()).isEmpty();
        assertThat(cleared.template()).isEqualTo("_master");
        assertThat(cleared.author()).isNull();
        assertThat(cleared.publishedAt()).isNull();
        assertThat(cleared.canonical()).isNull();
        assertThat(cleared.cacheControl()).isNull();
        assertThat(cleared.noindex() || cleared.nosnippet() || cleared.gone()).isFalse();
        assertThat(cleared.params()).isEmpty();
        assertThat(cleared.draft()).as("visibility is not a setting").isEqualTo(BASE.draft());
    }

    @Test
    void aNameSetToNullIsRemovedAndTheOthersStay() {
        Change change = new Change();
        Map<String, String> params = new LinkedHashMap<>();
        params.put("tone", null);
        params.put("new", "");
        change.params = Patch.of(params);
        assertThat(change.on(REGIONAL).params()).containsOnly(Map.entry("size", "big"), Map.entry("new", ""));
        assertThat(title(REGIONAL, "fr", null).title()).as("a language the site no longer has can be cleaned up")
                .containsOnlyKeys("es");
        assertThat(title(REGIONAL, "es", "  ").title()).containsOnlyKeys("fr");
        refused(() -> title(REGIONAL, "fr", "Nous aussi"), "page.invalid-locale");
    }

    /** A page's languages are compared whole when it is served, so they are kept as the site has them. */
    @Test
    void aLanguageIsKeptAsTheSiteHasIt() {
        Locale mexican = Locale.forLanguageTag("es-MX");
        assertThat(locales(REGIONAL, "es-MX", "en").locales()).containsExactly(mexican, Locale.ENGLISH);
        assertThat(locales(REGIONAL, "es").locales()).containsExactly(mexican);
        assertThat(locales(REGIONAL, "es", "es-MX").locales()).containsExactly(mexican);
        assertThat(locales(REGIONAL).locales()).isEmpty();
        assertThat(locales(site("en", "es"), "es").locales()).containsExactly(Locale.forLanguageTag("es"));
        assertThat(PageResults.PageSettings.of(locales(REGIONAL, "es", "pt")).locales())
                .as("what is read can be sent back").containsExactly("es-MX", "pt-BR");
    }

    @Test
    void aLanguageVisitorsCouldNotReachThePageInIsRefused() {
        refused(() -> locales(REGIONAL, "es-ES"), "page.invalid-locale");
        refused(() -> locales(REGIONAL, "fr"), "page.invalid-locale");
        refused(() -> locales(REGIONAL, ""), "page.invalid-locale");
        refused(() -> locales(REGIONAL, "es_MX"), "page.invalid-locale");
        refused(() -> locales(site("en", "es"), "es-MX"), "page.invalid-locale");
        // Addresses carry the language alone, so /pt is always the first of the two.
        assertThat(locales(site("en", "pt-BR", "pt-PT"), "pt").locales())
                .containsExactly(Locale.forLanguageTag("pt-BR"));
        refused(() -> locales(site("en", "pt-BR", "pt-PT"), "pt-PT"), "page.invalid-locale");
    }

    @Test
    void textsAreKeptByLanguageWhicheverWayItIsNamed() {
        assertThat(title(REGIONAL, "es-MX", "Hola").title()).containsEntry("es", "Hola").doesNotContainKey("es-MX");
        assertThat(title(REGIONAL, "es-MX", null).title()).doesNotContainKey("es");
        Change twice = new Change();
        twice.title = Patch.of(Map.of("es", "a", "es-MX", "b"));
        refused(() -> twice.on(REGIONAL), "page.invalid-locale");
    }

    /** The console's form goes through the same rule as an edit by the API. */
    @Test
    void aLanguageNoVisitorCouldReachIsRefusedForTheWholePageToo() {
        java.util.Locale br = java.util.Locale.forLanguageTag("pt-BR");
        java.util.Locale pt = java.util.Locale.forLanguageTag("pt-PT");
        mx.quest.runway.site.Site site = new mx.quest.runway.site.Site("acme", "Acme", java.util.List.of("acme.test"), br,
                java.util.List.of(br, pt), null, mx.quest.runway.site.SiteStatus.ACTIVE);
        PageEdit.requireLanguages(java.util.List.of(br), site);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> PageEdit.requireLanguages(java.util.List.of(pt), site))
                .isInstanceOfSatisfying(mx.quest.runway.ops.OperationException.class, refused ->
                        org.assertj.core.api.Assertions.assertThat(refused.code()).isEqualTo("page.invalid-locale"));
    }
}
