package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.verify;

import java.nio.file.Files;
import org.junit.jupiter.api.Test;

/** A site's fragments, error pages and messages over HTTP: what visitors then see, and what is refused. */
class ApiSiteFragmentsMessagesEndToEndTest extends SiteApiTestBase {

    @Test
    void aFragmentIsCreatedEditedFromWhatWasReadAndDeleted() throws Exception {
        String token = token("acme", "designer", "CONFIGURE_SITE");
        String create = "{\"name\":\"_promo\",\"html\":\"<p>One</p>\"}";
        call(token, "POST", "acme/fragments?dryRun=true", create, 201, "\"fingerprint\":null");
        call(token, "GET", "acme/fragments/_promo", null, 404, "fragment.not-found");
        var made = call(token, "POST", "acme/fragments", create, 201, "\"thxml\":null");
        call(token, "POST", "acme/fragments", create, 409, "fragment.already-exists");
        call(token, "GET", "acme/fragments", null, 200, "\"name\":\"_promo\",\"kind\":\"fragment\"");

        String first = made.at("/fingerprint").asString();
        String edit = "{\"fingerprint\":\"" + first + "\",\"thxml\":\"<thlogic/>\"}";
        call(token, "PATCH", "acme/fragments/_promo?dryRun=true", edit, 200, "<thlogic/>");
        var edited = call(token, "PATCH", "acme/fragments/_promo", edit, 200, "<thlogic/>");
        assertThat(edited.at("/html").asString()).as("an absent source stays").isEqualTo("<p>One</p>");
        call(token, "PATCH", "acme/fragments/_promo", edit, 409, "fragment.changed");
        call(token, "PATCH", "acme/fragments/_promo", "{\"html\":\"x\"}", 400, "fragment.fingerprint-required");

        call(token, "DELETE", "acme/fragments/_promo?dryRun=true", null, 200, "_promo");
        call(token, "POST", "acme/fragments/_promo/reload", null, 204, "");
        String now = call(token, "GET", "acme/fragments/_promo", null, 200, "_promo").at("/fingerprint").asString();
        call(token, "PATCH", "acme/fragments/_promo", "{\"fingerprint\":\"" + now + "\",\"html\":null}", 400,
                "request.invalid-field");
        assertThat(call(token, "GET", "acme/fragments/_promo", null, 200, "_promo").at("/fingerprint").asString())
                .as("not emptied").isEqualTo(now);
        call(token, "DELETE", "acme/fragments/_promo", null, 200, "_promo");
        call(token, "GET", "acme/fragments/_promo", null, 404, "fragment.not-found");
        for (String action : new String[] {"fragment.created", "fragment.saved", "fragment.deleted"}) {
            verify(siteLog).auditNow(eq("acme"), startsWith("api:"), eq(action),
                    contains("_promo via=api token=designer"));
        }
    }

    @Test
    void namesThatAreNotFragmentsAreRefusedAndStayInTheFolder() throws Exception {
        String token = token("acme", "names", "CONFIGURE_SITE");
        for (String name : new String[] {"promo", "_", "_404", "../_x", "_../x"}) {
            call(token, "POST", "acme/fragments", "{\"name\":\"" + name + "\"}", 400, "fragment.unsafe-name");
        }
        call(token, "POST", "acme/fragments", "{}", 400, "fragment.unsafe-name");
        assertThat(send(token, "GET", "acme/fragments/..%2F..%2Fsite", null).statusCode()).isIn(400, 404);
        call(token("acme", "pages-only", "EDIT_PAGES"), "GET", "acme/fragments", null, 403, "CONFIGURE_SITE");
        call(token("acme", "pages-only-2", "EDIT_PAGES"), "PATCH", "acme/messages", "{}", 403, "CONFIGURE_SITE");
    }

    @Test
    void anErrorPageReplacesThePlatformsOwn() throws Exception {
        String token = token("beta", "errors", "CONFIGURE_SITE");
        assertThat(visit("beta", "/nowhere").text()).doesNotContain("Head of beta");
        call(token, "POST", "beta/fragments/error-pages", "{\"status\":200}", 400, "fragment.invalid-status");
        call(token, "POST", "beta/fragments/error-pages", "{}", 400, "fragment.invalid-status");
        call(token, "POST", "beta/fragments/error-pages", "{\"status\":404}", 201, "\"kind\":\"error-page\"");
        Answer own = visit("beta", "/nowhere");
        assertThat(own.status()).isEqualTo(404);
        assertThat(own.text()).contains("Head of beta", "Page not found");
        call(token, "DELETE", "beta/fragments/_404", null, 200, "_404");
        assertThat(visit("beta", "/nowhere").text()).doesNotContain("Head of beta");
    }

    @Test
    void theMasterSaysWhichPagesItCarries() throws Exception {
        String token = token("acme", "master", "CONFIGURE_SITE", "EDIT_PAGES");
        call(token, "POST", "acme/pages", "{\"slug\":\"carried\",\"template\":\"_master\"}", 201, "carried");
        var master = call(token, "DELETE", "acme/fragments/_master?dryRun=true", null, 200, "_master");
        assertThat(master.at("/masterOf").toString()).contains("\"carried\"");
        call(token, "GET", "acme/fragments/_master", null, 200, "Head of acme");
    }

    @Test
    void messagesAreSetClearedAndRemovedOneByOne() throws Exception {
        String token = token("acme", "translator", "CONFIGURE_SITE");
        String set = "{\"set\":{\"nav.home\":{\"en\":\"Home\",\"es\":\"Inicio\"},\"nav.shop\":{\"en\":\"Shop\"}}}";
        call(token, "PATCH", "acme/messages?dryRun=true", set, 200, "\"values\":3");
        assertThat(call(token, "GET", "acme/messages", null, 200, "items").at("/items").size()).isZero();
        call(token, "PATCH", "acme/messages", set, 200, "\"values\":3,\"removed\":0");
        var home = call(token, "GET", "acme/messages?prefix=nav.h", null, 200, "nav.home").at("/items");
        assertThat(home.toString()).isEqualTo("[{\"key\":\"nav.home\",\"values\":{\"en\":\"Home\",\"es\":\"Inicio\"}}]");

        call(token, "PATCH", "acme/messages", "{\"set\":{\"nav.home\":{\"es\":null}},\"remove\":[\"nav.shop\"]}", 200,
                "\"values\":1,\"removed\":1");
        assertThat(call(token, "GET", "acme/messages", null, 200, "nav").at("/items").toString())
                .isEqualTo("[{\"key\":\"nav.home\",\"values\":{\"en\":\"Home\",\"es\":\"\"}}]");
        verify(siteLog).auditNow(eq("acme"), startsWith("api:"), eq("messages.changed"),
                contains("1 set, 1 removed via=api token=translator"));

        call(token, "PATCH", "acme/messages", "{\"set\":{\"a\":{\"fr\":\"x\"}}}", 400, "messages.invalid-locale");
        call(token, "PATCH", "acme/messages", "{\"set\":{\"a\":{\"../x\":\"x\"}}}", 400, "messages.invalid-locale");
        call(token, "PATCH", "acme/messages", "{\"set\":{\"a\":{\"en\":\"x\"}},\"remove\":[\"a\"]}", 400,
                "messages.invalid");
        call(token, "PATCH", "acme/messages", "{\"set\":{\" \":{\"en\":\"x\"}}}", 400, "messages.invalid");
        call(token, "PATCH", "acme/messages", "{\"set\":{\"a\":\"x\"}}", 400, "request.invalid-field");
        call(token, "PATCH", "acme/messages", "{\"set\":{\"a\":null}}", 400, "request.invalid-field");
        try (var files = Files.list(layout.siteDir("acme").resolve("i18n"))) {
            assertThat(files.map(f -> f.getFileName().toString())).containsExactly("messages.properties");
        }
    }
}
