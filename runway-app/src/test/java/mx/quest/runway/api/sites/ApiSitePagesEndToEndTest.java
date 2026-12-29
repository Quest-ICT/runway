package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.nio.file.Files;
import mx.quest.runway.page.PageStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * A site's pages and their review over HTTP: what each key allows, the fingerprint that keeps an edit or an approval
 * from acting on content nobody read, the editorial levels, dry runs that write nothing, and audit lines that name the
 * token.
 */
class ApiSitePagesEndToEndTest extends SiteApiTestBase {

    @Autowired
    private PageStore pages;

    @Test
    void aPageIsCreatedEditedPublishedAndDeleted() throws Exception {
        String token = token("acme", "author", "EDIT_PAGES", "DISABLE_PAGES");
        String create = "{\"slug\":\"about\",\"title\":\"About us\",\"template\":\"_master\"}";
        call(token, "POST", "acme/pages?dryRun=true", create, 201, "\"fingerprint\":null");
        assertThat(pages.find("acme", "about")).as("a dry run writes nothing").isEmpty();
        verify(siteLog, never()).auditNow(eq("acme"), anyString(), eq("page.saved"), startsWith("about "));

        var created = call(token, "POST", "acme/pages", create, 201, "\"status\":\"draft\"");
        assertThat(created.at("/settings/path").asString()).isEqualTo("/about");
        assertThat(created.at("/thxml").asString()).contains("th:replace");
        verify(siteLog).auditNow(eq("acme"), startsWith("api:"), eq("page.saved"), contains("about via=api token=author"));
        call(token, "POST", "acme/pages", create, 409, "page.already-exists");
        call(token, "GET", "acme/page-templates", null, 200, "\"templates\":[\"_master\"]");
        call(token, "GET", "acme/page-conflicts", null, 200, "\"conflicts\":[]");

        String fingerprint = created.at("/fingerprint").asString();
        String html = "<html><head><title>x</title></head><body><header id='site-header'></header>"
                + "<main id='content'><h1>Hello from the API</h1></main></body></html>";
        String edit = "{\"fingerprint\":\"" + fingerprint + "\",\"locales\":[\"en\",\"es\"],\"html\":\"" + html
                + "\",\"title\":{\"es\":\"Nosotros\"},\"localizedPaths\":{\"es\":\"/nosotros\"},"
                + "\"publishedOn\":\"2026-12-28\",\"params\":{\"tone\":\"calm\"}}";
        var dry = call(token, "PATCH", "acme/pages/about?dryRun=true", edit, 200, "\"outcome\":\"saved\"");
        assertThat(dry.at("/page/settings/title/es").asString()).isEqualTo("Nosotros");
        assertThat(pages.find("acme", "about").orElseThrow().title()).doesNotContainKey("es");

        var edited = call(token, "PATCH", "acme/pages/about", edit, 200, "\"outcome\":\"saved\"");
        assertThat(edited.at("/page/settings/title/en").asString()).as("a language not named stays")
                .isEqualTo("About us");
        assertThat(edited.at("/page/settings/publishedOn").asString()).isEqualTo("2026-12-28");
        assertThat(edited.at("/page/published").asBoolean()).as("an edit never publishes").isFalse();
        call(token, "PATCH", "acme/pages/about", edit, 409, "page.changed");

        assertThat(visit("acme", "/about").status()).isEqualTo(404);
        call(token, "POST", "acme/pages/about/publish?dryRun=true", null, 200, "\"published\":true");
        assertThat(visit("acme", "/about").status()).as("a dry run publishes nothing").isEqualTo(404);
        call(token, "POST", "acme/pages/about/publish", null, 200, "\"status\":\"published\"");
        assertThat(visit("acme", "/about").text()).contains("Hello from the API", "Head of acme");
        assertThat(visit("acme", "/es/nosotros").status()).isEqualTo(200);

        call(token, "POST", "acme/pages/about/rename", "{\"to\":\"company\"}", 200, "\"path\":\"/company\"");
        assertThat(visit("acme", "/company").status()).isEqualTo(200);
        call(token, "GET", "acme/pages/about", null, 404, "page.not-found");
        call(token, "POST", "acme/pages/company/unpublish", null, 200, "\"status\":\"draft\"");
        assertThat(visit("acme", "/company").status()).isEqualTo(404);

        call(token, "DELETE", "acme/pages/company?dryRun=true", null, 200, "company");
        assertThat(pages.find("acme", "company")).isPresent();
        call(token, "DELETE", "acme/pages/company", null, 200, "company");
        assertThat(pages.find("acme", "company")).isEmpty();
        verify(siteLog).auditNow(eq("acme"), startsWith("api:"), eq("page.deleted"),
                contains("company via=api token=author"));
    }

    @Test
    void aValueThatWouldBeIgnoredIsRefused() throws Exception {
        String token = token("acme", "strict", "EDIT_PAGES");
        String at = call(token, "POST", "acme/pages", "{\"slug\":\"strict\"}", 201, "strict").at("/fingerprint")
                .asString();
        String head = "{\"fingerprint\":\"" + at + "\",";
        call(token, "PATCH", "acme/pages/strict", "{\"title\":{\"en\":\"x\"}}", 400, "page.fingerprint-required");
        call(token, "PATCH", "acme/pages/strict", head + "\"titel\":\"x\"}", 400, "request.unknown-field");
        call(token, "PATCH", "acme/pages/strict", head + "\"title\":{\"fr\":\"x\"}}", 400, "page.invalid-locale");
        call(token, "PATCH", "acme/pages/strict", head + "\"locales\":[\"fr\"]}", 400, "page.invalid-locale");
        call(token, "PATCH", "acme/pages/strict", head + "\"localizedPaths\":{\"es\":\"/__admin\"}}", 400,
                "page.unsafe-path");
        call(token, "PATCH", "acme/pages/strict", head + "\"path\":\"/static/x\"}", 400, "page.unsafe-path");
        call(token, "PATCH", "acme/pages/strict", head + "\"publishedOn\":\"28/12/2026\"}", 400, "page.invalid-date");
        call(token, "PATCH", "acme/pages/strict", head + "\"title\":{\"en\":7}}", 400, "request.invalid-field");
        call(token, "PATCH", "acme/pages/strict", head + "\"template\":\"../x\"}", 400, "page.unsafe-master");
        call(token, "POST", "acme/pages", "{\"slug\":\"../x\"}", 400, "page.unsafe-slug");
        call(token, "POST", "acme/pages", "{}", 400, "page.unsafe-slug");
        call(token, "POST", "acme/pages", "{\"slug\":\"rw-preview-x\"}", 400, "page.reserved-slug");
        call(token, "POST", "acme/pages", "{\"slug\":\"y\",\"template\":\"_none\"}", 422, "page.missing-master");
        assertThat(call(token, "GET", "acme/pages/strict", null, 200, "strict").at("/fingerprint").asString())
                .as("nothing above changed the page").isEqualTo(at);
    }

    @Test
    void eachActionNeedsItsKeyAndTheTokensOwnSite() throws Exception {
        String editor = token("acme", "only-edits", "EDIT_PAGES");
        String publisher = token("acme", "only-publishes", "DISABLE_PAGES");
        String other = token("acme", "neither", "CONFIGURE_SITE");
        call(editor, "POST", "acme/pages", "{\"slug\":\"keys\"}", 201, "keys");
        call(editor, "POST", "acme/pages/keys/publish", null, 403, "DISABLE_PAGES");
        call(publisher, "GET", "acme/pages/keys", null, 403, "EDIT_PAGES");
        call(publisher, "POST", "acme/pages/keys/publish", null, 200, "published");
        call(editor, "DELETE", "acme/pages/keys", null, 403, "page.published");
        call(editor, "POST", "acme/pages/keys/rename", "{\"to\":\"moved\"}", 403, "page.published");
        call(editor, "POST", "acme/pages/keys/rename?dryRun=true", "{\"to\":\"moved\"}", 403, "page.published");
        call(publisher, "PATCH", "acme/pages/keys", "{\"nonsense\":1}", 403, "EDIT_PAGES");
        call(other, "GET", "acme/pages", null, 403, "EDIT_PAGES or DISABLE_PAGES");
        call(editor, "GET", "acme/review", null, 403, "APPROVE_PAGES");
        assertThat(send(editor, "GET", "beta/pages", null).statusCode()).isIn(403, 404);
        assertThat(pages.find("acme", "keys")).isPresent();
    }

    @Test
    void onAReviewedSiteAnEditWaitsForAnApprovalOfExactlyThatContent() throws Exception {
        String editor = token("beta", "writer", "EDIT_PAGES", "DISABLE_PAGES");
        String approver = token("beta", "chief", "APPROVE_PAGES");
        call(editor, "POST", "beta/pages", "{\"slug\":\"news\",\"title\":\"News\",\"template\":\"_master\"}", 201,
                "\"savesAsRevision\":false");
        call(editor, "POST", "beta/pages/news/publish", null, 403, "page.needs-approval");
        call(editor, "POST", "beta/pages/news/submit", null, 200, "\"status\":\"in-review\"");

        var queue = call(approver, "GET", "beta/review", null, 200, "\"kind\":\"first-publication\"");
        String seen = queue.at("/items/0/fingerprint").asString();
        assertThat(queue.at("/items/0/submittedBy").asString()).startsWith("api:");
        call(approver, "POST", "beta/review/news/approve", "{\"fingerprint\":\"0000\"}", 409, "page.changed");
        call(approver, "POST", "beta/review/news/approve", "{}", 409, "page.changed");
        call(approver, "POST", "beta/review/news/approve?dryRun=true", "{\"fingerprint\":\"" + seen + "\"}", 200,
                "\"status\":\"published\"");
        assertThat(visit("beta", "/news").status()).isEqualTo(404);
        call(approver, "POST", "beta/review/news/approve", "{\"fingerprint\":\"" + seen + "\"}", 200,
                "\"status\":\"published\"");
        assertThat(visit("beta", "/news").status()).isEqualTo(200);
        verify(siteLog).auditNow(eq("beta"), startsWith("api:"), eq("page.review.approved"),
                contains("news via=api token=chief"));

        // An edit of the published page is kept aside, and the next edit starts from it.
        var live = call(editor, "GET", "beta/pages/news", null, 200, "\"savesAsRevision\":true");
        var kept = call(editor, "PATCH", "beta/pages/news", "{\"fingerprint\":\"" + live.at("/fingerprint").asString()
                + "\",\"title\":{\"en\":\"Fresh news\"}}", 200, "\"outcome\":\"saved-as-revision\"");
        assertThat(kept.at("/page/editing").asString()).isEqualTo("revision");
        assertThat(pages.find("beta", "news").orElseThrow().title()).containsEntry("en", "News");
        var second = call(editor, "PATCH", "beta/pages/news", "{\"fingerprint\":\""
                + kept.at("/page/fingerprint").asString() + "\",\"noindex\":true}", 200, "saved-as-revision");
        assertThat(second.at("/page/settings/title/en").asString()).isEqualTo("Fresh news");

        var item = call(approver, "GET", "beta/review/news", null, 200, "\"kind\":\"revision\"");
        assertThat(item.at("/changed").toString()).isEqualTo("[\"title.en\",\"noindex\"]");
        assertThat(item.at("/live/settings/title/en").asString()).isEqualTo("News");
        call(approver, "POST", "beta/review/news/approve", "{\"fingerprint\":\""
                + kept.at("/page/fingerprint").asString() + "\"}", 409, "page.changed");
        call(editor, "DELETE", "beta/pages/news", null, 403, "`DISABLE_PAGES` and `APPROVE_PAGES`");
        call(approver, "POST", "beta/review/news/return", "{\"note\":\" \"}", 400, "page.note-required");
        call(approver, "POST", "beta/review/news/return", "{\"note\":\"Shorter\"}", 200, "\"note\":\"Shorter\"");
        call(approver, "GET", "beta/review/news", null, 409, "page.not-in-review");
        call(editor, "POST", "beta/pages/news/submit", null, 200, "published-pending");
        call(editor, "POST", "beta/pages/news/withdraw", null, 200, "\"status\":\"published\"");
        assertThat(pages.find("beta", "news").orElseThrow().title()).containsEntry("en", "News");
    }

    @Test
    void aQualityErrorBlocksPublishingAndSaysWhatToFix() throws Exception {
        String chief = token("beta", "all", "EDIT_PAGES", "DISABLE_PAGES", "APPROVE_PAGES");
        call(chief, "POST", "beta/pages", "{\"slug\":\"untitled\",\"template\":\"_master\"}", 201, "untitled");
        for (String mode : new String[] {"?dryRun=true", ""}) {
            var refused = call(chief, "POST", "beta/pages/untitled/publish" + mode, null, 422,
                    "page.quality-blocked");
            assertThat(refused.at("/findings/0/severity").asString()).isEqualTo("error");
            assertThat(refused.at("/findings/0/message").asString()).isNotBlank();
        }
        assertThat(pages.find("beta", "untitled").orElseThrow().draft()).isTrue();
    }

    @Test
    void aPreviewRendersWithoutTouchingThePageOrLeavingFilesBehind() throws Exception {
        String editor = token("acme", "previewer", "EDIT_PAGES");
        String approver = token("acme", "looker", "APPROVE_PAGES");
        call(editor, "POST", "acme/pages", "{\"slug\":\"peek\",\"template\":\"_master\"}", 201, "peek");
        call(approver, "POST", "acme/pages/peek/preview", "{}", 200, "Head of acme");
        call(approver, "POST", "acme/pages/peek/preview", "{\"html\":\"<p>x</p>\"}", 403, "EDIT_PAGES");
        call(editor, "POST", "acme/pages/peek/preview", "{\"html\":\"<html><body>Try me</body></html>\","
                + "\"thxml\":\"\"}", 200, "Try me");
        call(editor, "POST", "acme/pages/peek/preview", "{\"locale\":\"es\"}", 400, "page.invalid-locale");
        for (String broken : new String[] {"{\"html\":\"<p th:text='${'>x</p>\",\"thxml\":\"<broken\"}",
                "{\"html\":\"<p>x</p>\",\"thxml\":\"<broken\"}", "{\"html\":\"<p a='1' a='2'>x</p>\",\"thxml\":\"\"}",
                "{\"html\":\"<p id='x'>x</p>\",\"thxml\":\"<thlogic><attr sel='#x' th:replace='~{_none}'/></thlogic>\"}",
                "{\"html\":\"<p id='x'>x</p>\",\"thxml\":\"<thlogic><attr sel='#x' th:text='${a.b.c}'/></thlogic>\"}"}) {
            String reason = call(editor, "POST", "acme/pages/peek/preview", broken, 422, "page.render-failed")
                    .at("/reason").asString();
            assertThat(reason).as(broken).isNotBlank().doesNotContain("rw-preview-", "__site__", "templates/",
                    layout.siteDir("acme").toString());
        }
        call(editor, "GET", "acme/pages/peek", null, 200, "\"html\"");
        try (var files = Files.list(layout.siteDir("acme").resolve("templates"))) {
            assertThat(files.map(f -> f.getFileName().toString())).noneMatch(n -> n.startsWith("rw-preview-"));
        }
        assertThat(pages.find("acme", "peek").orElseThrow().draft()).isTrue();
    }

    /** A name that stands for something else in the store's own keys is still only an id no page has. */
    @Test
    void anIdNoPageCanHaveIsRefusedOrNotFound() throws Exception {
        String token = token("acme", "odd-ids", "EDIT_PAGES");
        call(token, "POST", "acme/pages", "{\"slug\":\"a|b\"}", 400, "page.unsafe-slug");
        call(token, "POST", "acme/pages?dryRun=true", "{\"slug\":\"a|b\"}", 400, "page.unsafe-slug");
        call(token, "GET", "acme/pages/a%7Cb", null, 404, "page.not-found");
        call(token, "PATCH", "acme/pages/a%7Cb", "{\"fingerprint\":\"x\"}", 404, "page.not-found");
        call(token, "DELETE", "acme/pages/a%7Cb", null, 404, "page.not-found");
    }

    @Test
    void aNullHtmlIsRefusedAndAnEmptyOneIsNot() throws Exception {
        String token = token("acme", "nuller", "EDIT_PAGES");
        String at = call(token, "POST", "acme/pages", "{\"slug\":\"nulled\"}", 201, "nulled").at("/fingerprint")
                .asString();
        call(token, "PATCH", "acme/pages/nulled", "{\"fingerprint\":\"" + at + "\",\"html\":null}", 400,
                "request.invalid-field");
        // A client that sends null for what it did not set must not switch anything off.
        for (String flag : new String[] {"noindex", "nosnippet", "gone"}) {
            call(token, "PATCH", "acme/pages/nulled", "{\"fingerprint\":\"x\",\"" + flag + "\":null}", 400,
                    "request.invalid-field");
        }
        call(token, "PATCH", "acme/pages/nulled", "{\"fingerprint\":\"" + at + "\",\"html\":\"\"}", 200,
                "\"html\":\"\"");
    }

    @Test
    void aRenameOntoAnotherPagesAddressIsRefusedInADryRunToo() throws Exception {
        String token = token("acme", "mover", "EDIT_PAGES", "DISABLE_PAGES");
        for (String slug : new String[] {"crew", "staff"}) {
            call(token, "POST", "acme/pages", "{\"slug\":\"" + slug + "\"" + (slug.equals("crew")
                    ? ",\"path\":\"/firm\"" : "") + "}", 201, slug);
            call(token, "POST", "acme/pages/" + slug + "/publish", null, 200, "published");
        }
        for (String mode : new String[] {"?dryRun=true", ""}) {
            call(token, "POST", "acme/pages/staff/rename" + mode, "{\"to\":\"firm\"}", 409, "page.path-collision");
        }
        assertThat(visit("acme", "/staff").status()).isEqualTo(200);
        verify(siteLog, never()).auditNow(eq("acme"), anyString(), eq("page.deleted"), startsWith("staff "));
        call(token, "POST", "acme/pages/staff/rename?dryRun=true", "{\"to\":\"people\"}", 200, "\"path\":\"/people\"");
        assertThat(pages.find("acme", "staff")).isPresent();
    }

    /** The settings a review names are the ones it carries, each under its own name. */
    @Test
    void aReviewNamesChangedSettingsAsTheSettingsDo() throws Exception {
        String chief = token("beta", "both", "EDIT_PAGES", "DISABLE_PAGES", "APPROVE_PAGES");
        String editor = token("beta", "suggester", "EDIT_PAGES");
        call(chief, "POST", "beta/pages", "{\"slug\":\"named\",\"title\":\"Named\"}", 201, "named");
        call(chief, "POST", "beta/pages/named/publish", null, 200, "published");
        String at = call(editor, "GET", "beta/pages/named", null, 200, "named").at("/fingerprint").asString();
        String change = "{\"fingerprint\":\"" + at + "\",\"localizedPaths\":{\"es\":\"/nombrado\"},"
                + "\"publishedOn\":\"2026-12-28\",\"locales\":[\"en\",\"es\"]}";
        call(editor, "PATCH", "beta/pages/named?dryRun=true", change, 200, "\"status\":\"published-pending\"");
        call(editor, "PATCH", "beta/pages/named", change, 200, "\"status\":\"published-pending\"");
        var item = call(chief, "GET", "beta/review/named", null, 200, "revision");
        assertThat(item.at("/changed").toString())
                .isEqualTo("[\"localizedPaths.es\",\"locales\",\"publishedOn\"]");
        for (var name : item.at("/changed")) {
            String field = name.asString().split("\\.")[0];
            assertThat(item.at("/proposed/settings").has(field)).as(field).isTrue();
        }

        // Unpublished meanwhile, the change takes the draft's place and the page stays off the site.
        call(chief, "POST", "beta/pages/named/unpublish", null, 200, "\"published\":false");
        String approval = "{\"fingerprint\":\"" + item.at("/entry/fingerprint").asString() + "\"}";
        for (String mode : new String[] {"?dryRun=true", ""}) {
            call(chief, "POST", "beta/review/named/approve" + mode, approval, 200, "\"published\":false");
        }
        assertThat(visit("beta", "/named").status()).isEqualTo(404);
        assertThat(pages.find("beta", "named").orElseThrow().localizedPaths()).containsEntry("es", "/nombrado");
    }

    /** Deleting a page would take the work somebody submitted with it, and nothing brings that back. */
    @Test
    void aPageWithWorkInReviewIsNotDeleted() throws Exception {
        String chief = token("beta", "deleter", "EDIT_PAGES", "DISABLE_PAGES", "APPROVE_PAGES");
        String editor = token("beta", "submitter", "EDIT_PAGES");
        call(editor, "POST", "beta/pages", "{\"slug\":\"first\",\"title\":\"First\"}", 201, "first");
        call(editor, "POST", "beta/pages/first/submit", null, 200, "in-review");
        call(chief, "POST", "beta/pages", "{\"slug\":\"second\",\"title\":\"Second\"}", 201, "second");
        call(chief, "POST", "beta/pages/second/publish", null, 200, "published");
        String at = call(editor, "GET", "beta/pages/second", null, 200, "second").at("/fingerprint").asString();
        call(editor, "PATCH", "beta/pages/second", "{\"fingerprint\":\"" + at + "\",\"noindex\":true}", 200,
                "saved-as-revision");
        for (String slug : new String[] {"first", "second"}) {
            for (String mode : new String[] {"?dryRun=true", ""}) {
                call(chief, "DELETE", "beta/pages/" + slug + mode, null, 409, "page.review-pending");
            }
            assertThat(call(chief, "GET", "beta/review", null, 200, "items").toString()).contains("\"" + slug + "\"");
            call(editor, "POST", "beta/pages/" + slug + "/withdraw", null, 200, slug);
            call(chief, "DELETE", "beta/pages/" + slug, null, 200, slug);
            assertThat(pages.find("beta", slug)).isEmpty();
        }
    }

    /** On a site that speaks es-MX, a page offered in Spanish is served, however its language was written down. */
    @Test
    void aPageIsServedInTheSitesRegionalLanguage() throws Exception {
        String editor = token("acme", "regional", "EDIT_PAGES", "DISABLE_PAGES", "CONFIGURE_SITE");
        call(editor, "PATCH", "acme/config", "{\"defaultLocale\":\"es-MX\",\"locales\":[\"es-MX\",\"pt-BR\"]}", 200, "es-MX");
        try {
            String at = call(editor, "POST", "acme/pages", "{\"slug\":\"region\"}", 201, "region").at("/fingerprint")
                    .asString();
            call(editor, "POST", "acme/pages/region/publish", null, 200, "published");
            for (String locales : new String[] {"[\"es-MX\"]", "[\"es\"]"}) {
                at = call(editor, "GET", "acme/pages/region", null, 200, "region").at("/fingerprint").asString();
                call(editor, "PATCH", "acme/pages/region", "{\"fingerprint\":\"" + at + "\",\"locales\":" + locales
                        + "}", 200, "\"locales\":[\"es-MX\"]");
                assertThat(visit("acme", "/region").status()).as(locales).isEqualTo(200);
            }
            at = call(editor, "GET", "acme/pages/region", null, 200, "region").at("/fingerprint").asString();
            call(editor, "PATCH", "acme/pages/region", "{\"fingerprint\":\"" + at + "\",\"locales\":[\"es-ES\"]}", 400,
                    "page.invalid-locale");
            call(editor, "PATCH", "acme/pages/region", "{\"fingerprint\":\"" + at + "\",\"locales\":[\"es\",\"pt\"]}",
                    200, "\"locales\":[\"es-MX\",\"pt-BR\"]");
            assertThat(visit("acme", "/pt/region").status()).isEqualTo(200);
            for (String locale : new String[] {"pt", "pt-BR"}) {
                call(editor, "POST", "acme/pages/region/preview", "{\"locale\":\"" + locale + "\"}", 200,
                        "\"locale\":\"pt-BR\"");
            }

            // A page file written before languages were resolved, or by hand, says only the language.
            var meta = layout.siteDir("acme").resolve("templates/region.meta.yml");
            Files.writeString(meta, Files.readString(meta).replaceAll("es-MX", "es").replaceAll("pt-BR", "pt"));
            pages.evict("acme", "region");
            assertThat(Files.readString(meta)).doesNotContain("es-MX", "pt-BR");
            assertThat(visit("acme", "/region").status()).isEqualTo(200);
            assertThat(visit("acme", "/pt/region").text()).startsWith("HTTP/1.1 200").contains("hreflang=\"pt");
        } finally {
            call(editor, "PATCH", "acme/config", "{\"defaultLocale\":\"en\",\"locales\":[\"en\",\"es\"]}", 200, "\"en\"");
        }
    }

    @Test
    void aReseedReportsWhetherAnythingChanged() throws Exception {
        String token = token("acme", "reseeder", "EDIT_PAGES");
        call(token, "POST", "acme/pages", "{\"slug\":\"seeded\",\"template\":\"_master\"}", 201, "seeded");
        call(token, "POST", "acme/pages/seeded/reseed", null, 200, "\"outcome\":\"saved\"");
        call(token, "POST", "acme/pages/seeded/reseed", null, 200, "\"outcome\":\"unchanged\"");
    }
}
