package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Locale;
import mx.quest.runway.content.PagesContentSource;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.site.SiteViews;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** What every call about a site's content is held to: names, sizes, null and unknown fields, dry runs and retries. */
class ApiSiteAssetRulesEndToEndTest extends SiteApiTestBase {

    @Autowired
    private PlatformSettingsStore platform;
    @Autowired
    private PagesContentSource pageTexts;
    @Autowired
    private SiteStore sites;

    /** A {@code POST} with an {@code Idempotency-Key}. */
    private HttpResponse<String> keyed(String token, String path, String body, String key) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.boundPort()
                                + "/__api/v1/sites/" + path)).header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json").header("Idempotency-Key", key)
                        .POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    // --- dry runs -----------------------------------------------------------------------------------

    @Test
    void aCallWithoutADryRunRefusesOneAndDoesNothing() throws Exception {
        String token = token("beta", "prober", "EDIT_PAGES", "APPROVE_PAGES", "DISABLE_PAGES", "CONFIGURE_SITE");
        String editor = token("beta", "prober-editor", "EDIT_PAGES");
        call(token, "POST", "beta/pages", "{\"slug\":\"probed\",\"title\":\"Probed\",\"template\":\"_master\"}", 201, "probed");
        call(token, "POST", "beta/pages/probed/publish", null, 200, "published");
        var page = call(editor, "GET", "beta/pages/probed", null, 200, "fingerprint");
        call(editor, "PATCH", "beta/pages/probed", "{\"fingerprint\":\"" + page.at("/fingerprint").asString()
                + "\",\"html\":\"<main id=\\\"content\\\"><h1>Pending</h1></main>\"}", 200, "saved-as-revision");
        for (String[] probe : new String[][] {{"beta/pages/probed/withdraw", null}, {"beta/pages/probed/submit", null},
                {"beta/pages/probed/reseed", null}, {"beta/review/probed/return", "{\"note\":\"No\"}"},
                {"beta/files/folders", "{\"name\":\"probed\"}"}, {"beta/fragments/_master/reload", null},
                {"beta/pages/probed/preview", "{}"}}) {
            for (String value : new String[] {"?dryRun=true", "?x=1&dryRun=1", "?dryRun"}) {
                var refused = call(token, "POST", probe[0] + value, probe[1], 400, "operation.no-dry-run");
                assertThat(refused.at("/field").asString()).isEqualTo("dryRun");
            }
        }
        call(token, "GET", "beta/pages?dryRun=true", null, 400, "operation.no-dry-run");
        call(token, "GET", "beta/pages?dryRun=false", null, 200, "probed");
        for (String unclear : new String[] {"?dryRun", "?dryRun="}) {
            call(token, "POST", "beta/pages/probed/unpublish" + unclear, null, 400, "request.invalid-parameter");
        }
        assertThat(visit("beta", "/probed").status()).as("still published").isEqualTo(200);
        assertThat(call(editor, "GET", "beta/pages/probed", null, 200, "Pending").at("/editing").asString())
                .isEqualTo("revision");
        call(token, "GET", "beta/review/probed", null, 200, "\"kind\":\"revision\"");
        call(token, "GET", "beta/files?folder=probed", null, 404, "file.not-found");
        call(token, "POST", "beta/pages/probed/withdraw", null, 200, "published");
    }

    @Test
    void aDryRunOfAStoreDoesNotReadTheUploadAndNeitherDoesARefusal() throws Exception {
        String token = token("acme", "unread", "CONFIGURE_SITE", "MANAGE_DOCUMENTS");
        for (String[] kind : new String[][] {{"static-file", "files"}, {"document", "documents"}}) {
            String id = upload(token, "acme", kind[0], "0123456789".getBytes(StandardCharsets.UTF_8));
            Path staged = layout.external().resolve("api-uploads/" + id + ".bin");
            Files.setPosixFilePermissions(staged, PosixFilePermissions.fromString("---------"));
            String body = "{\"name\":\"unread.pdf\",\"uploadId\":\"" + id + "\"}";
            var would = call(token, "POST", "acme/" + kind[1] + "?dryRun=true", body, 201, "unread.pdf");
            assertThat(would.at("/size").asInt()).isEqualTo(10);
            call(token, "POST", "acme/" + kind[1], body.replace("unread.pdf", "..."), 400, "invalid-name");
            Files.setPosixFilePermissions(staged, PosixFilePermissions.fromString("rw-------"));
            call(token, "POST", "acme/" + kind[1], body, 201, "unread.pdf");
            assertThat(staged).doesNotExist();
        }
        assertThat(visit("acme", "/static/unread.pdf").text()).contains("0123456789");
        assertThat(visit("acme", "/static/doc/unread.pdf").text()).contains("0123456789");
    }

    // --- names and places ---------------------------------------------------------------------------

    @Test
    void theAnswerAndTheLogNameThePathThatWasUsed() throws Exception {
        String token = token("acme", "padded", "CONFIGURE_SITE");
        String body = "{\"folder\":\"theme \",\"name\":\"a.css\",\"text\":\"a{}\"}";
        for (String mode : new String[] {"?dryRun=true", ""}) {
            call(token, "POST", "acme/files" + mode, body, 201, "\"path\":\"theme/a.css\"");
        }
        verify(siteLog).auditNow(eq("acme"), any(), eq("static.uploaded"), contains("theme/a.css via=api"));
        for (int i = 0; i < 2; i++) {
            call(token, "POST", "acme/files/folders", "{\"folder\":\" theme\",\"name\":\"img\"}", 201,
                    "\"path\":\"theme/img\"");
        }
        verify(siteLog, org.mockito.Mockito.times(1)).auditNow(eq("acme"), any(), eq("static.folder-created"),
                contains("theme/img via=api"));
        for (String mode : new String[] {"?dryRun=true", ""}) {
            call(token, "POST", "acme/files" + mode, "{\"folder\":\"1/2/3/4/5/6/7/8/9\",\"name\":\"a.css\","
                    + "\"text\":\"\"}", 400, "file.too-deep");
        }
    }

    @Test
    void aNameTooLongToStoreIsRefusedByTheDryRunToo() throws Exception {
        String token = token("acme", "long", "CONFIGURE_SITE", "EDIT_PAGES", "MANAGE_DOCUMENTS");
        String name = "a".repeat(217);
        String id = upload(token, "acme", "document", new byte[] {1});
        for (String mode : new String[] {"?dryRun=true", ""}) {
            call(token, "POST", "acme/files" + mode, "{\"name\":\"" + name + ".css\",\"text\":\"\"}", 400,
                    "file.invalid-name");
            call(token, "POST", "acme/documents" + mode, "{\"name\":\"" + name + ".pdf\",\"uploadId\":\"" + id + "\"}",
                    400, "document.invalid-name");
            call(token, "POST", "acme/pages" + mode, "{\"slug\":\"" + name + "aaaa\"}", 400, "page.unsafe-slug");
            call(token, "POST", "acme/fragments" + mode, "{\"name\":\"_" + name + "aaa\"}", 400,
                    "fragment.unsafe-name");
        }
        String longest = "a".repeat(220);
        call(token, "POST", "acme/pages", "{\"slug\":\"" + longest + "\"}", 201, longest);
        call(token, "DELETE", "acme/pages/" + longest, null, 200, longest);
        call(token, "POST", "acme/fragments", "{\"name\":\"_" + longest.substring(1) + "\",\"thxml\":\"<thlogic/>\"}",
                201, "thlogic");
        call(token, "DELETE", "acme/fragments/_" + longest.substring(1), null, 200, "thlogic");
    }

    @Test
    void everyDocumentTheListGivesCanBeDownloadedWithheldAndDeleted() throws Exception {
        String token = token("acme", "any-name", "MANAGE_DOCUMENTS");
        Path doc = Files.createDirectories(layout.siteDir("acme").resolve("static/doc/2024"));
        Files.writeString(doc.resolve("a b.pdf"), "in a folder");
        Files.writeString(doc.resolveSibling("50%;x.pdf"), "odd");
        call(token, "POST", "acme/documents", "{\"name\":\"Informe..2026.pdf\",\"uploadId\":\""
                + upload(token, "acme", "document", new byte[] {'x'}) + "\"}", 201, "Informe..2026.pdf");
        for (String name : List.of("2024/a b.pdf", "50%;x.pdf", "Informe..2026.pdf")) {
            assertThat(call(token, "GET", "acme/documents", null, 200, "items").at("/items").findValuesAsString("name"))
                    .contains(name);
            String query = "?name=" + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8);
            assertThat(send(token, "GET", "acme/documents/content" + query, null).statusCode()).isEqualTo(200);
            for (String mode : new String[] {"&dryRun=true", ""}) {
                call(token, "PATCH", "acme/documents" + query + mode, "{\"disabled\":true}", 200, "\"disabled\":true");
            }
            for (String mode : new String[] {"&dryRun=true", ""}) {
                call(token, "DELETE", "acme/documents" + query + mode, null, 200, "\"disabled\":true");
            }
            call(token, "DELETE", "acme/documents" + query, null, 404, "document.not-found");
        }
        for (String bad : List.of("../../site.yml", "..", "", "2024")) {
            call(token, "DELETE", "acme/documents?name=" + bad, null, 404, "document.not-found");
        }
        assertThat(visit("acme", "/static/doc/2024/a%20b.pdf").status()).isEqualTo(404);
    }

    @Test
    void aPlaceThatGoesThroughALinkIsRefusedInADryRunToo() throws Exception {
        String token = token("beta", "linked", "CONFIGURE_SITE", "MANAGE_DOCUMENTS");
        Path elsewhere = Files.createTempDirectory("runway-elsewhere");
        Path folder = Files.createDirectories(layout.siteDir("beta").resolve("static"));
        Files.createSymbolicLink(folder.resolve("doc"), elsewhere);
        Files.createSymbolicLink(folder.resolve("media"), elsewhere);
        String id = upload(token, "beta", "document", new byte[] {1});
        for (String mode : new String[] {"?dryRun=true", ""}) {
            call(token, "POST", "beta/documents" + mode, "{\"name\":\"a.pdf\",\"uploadId\":\"" + id + "\"}", 409,
                    "document.not-writable");
            call(token, "POST", "beta/files" + mode, "{\"folder\":\"media\",\"name\":\"a.css\",\"text\":\"\"}", 409,
                    "file.not-writable");
        }
        assertThat(elsewhere).isEmptyDirectory();
        Files.delete(folder.resolve("doc"));
        Files.delete(folder.resolve("media"));
    }

    // --- the storage limit --------------------------------------------------------------------------

    @Test
    void theStorageLimitDecidesTheSameInADryRun() throws Exception {
        String token = token("beta", "limited", "CONFIGURE_SITE", "MANAGE_DOCUMENTS");
        String file = "{\"name\":\"%s\",\"text\":\"%s\",\"replace\":true}";
        String document = "{\"name\":\"%s\",\"uploadId\":\"%s\",\"replace\":true}";
        call(token, "POST", "beta/files", file.formatted("limit.css", "x".repeat(60)), 201, "limit.css");
        call(token, "POST", "beta/documents", document.formatted("limit.pdf", upload(token, "beta", "document",
                new byte[20])), 201, "limit.pdf");
        long used = call(token, "GET", "beta/storage", null, 200, "usedBytes").at("/usedBytes").asLong();
        String more = upload(token, "beta", "document", new byte[41]);
        String fits = upload(token, "beta", "document", new byte[40]);
        String smaller = upload(token, "beta", "document", new byte[10]);
        platform.update(p -> p.withSiteStorageCeiling("beta", used + 20));
        try {
            for (String mode : new String[] {"?dryRun=true", ""}) {
                call(token, "POST", "beta/files" + mode, file.formatted("more.css", "x".repeat(21)), 409,
                        "file.over-storage-limit");
                call(token, "POST", "beta/files" + mode, file.formatted("limit.css", "x".repeat(81)), 409,
                        "file.over-storage-limit");
                call(token, "POST", "beta/documents" + mode, document.formatted("limit.pdf", more), 409,
                        "document.over-storage-limit");
            }
            // A replacement counts only for what it adds.
            call(token, "POST", "beta/files?dryRun=true", file.formatted("limit.css", "x".repeat(80)), 201, "limit");
            for (String mode : new String[] {"?dryRun=true", ""}) {
                call(token, "POST", "beta/documents" + mode, document.formatted("limit.pdf", fits), 201, "limit.pdf");
            }
            // Over the limit already, a smaller file is still an improvement.
            platform.update(p -> p.withSiteStorageCeiling("beta", 10L));
            for (String mode : new String[] {"?dryRun=true", ""}) {
                call(token, "POST", "beta/files" + mode, file.formatted("limit.css", "x".repeat(50)), 201, "limit");
                call(token, "POST", "beta/documents" + mode, document.formatted("limit.pdf", smaller), 201, "limit");
                call(token, "POST", "beta/files" + mode, file.formatted("one.css", "x"), 409,
                        "file.over-storage-limit");
            }
        } finally {
            platform.update(p -> p.withSiteStorageCeiling("beta", null));
        }
    }

    // --- bodies -------------------------------------------------------------------------------------

    @Test
    void aFieldTheCallDoesNotTakeIsRefusedWithItsName() throws Exception {
        String token = token("beta", "typos", "CONFIGURE_SITE", "MANAGE_DOCUMENTS", "EDIT_PAGES", "APPROVE_PAGES");
        for (String[] call : new String[][] {{"POST", "pages", "slug"}, {"POST", "pages/x/rename", "to"},
                {"POST", "pages/x/preview", "html"}, {"POST", "review/x/approve", "fingerprint"},
                {"POST", "review/x/return", "note"}, {"POST", "fragments", "name"},
                {"POST", "fragments/error-pages", null}, {"POST", "files", "name"}, {"POST", "files/folders", "name"},
                {"POST", "documents", "name"}, {"PUT", "icons/icon-192", "base64"}, {"POST", "icons/generate", "svg"},
                {"PATCH", "messages", null}}) {
            String body = "{" + (call[2] == null ? "" : "\"" + call[2] + "\":\"typo\",") + "\"descripton\":{\"en\":\"x\"}}";
            var refused = call(token, call[0], "beta/" + call[1], body, 400, "request.unknown-field");
            assertThat(refused.at("/field").asString()).isEqualTo("descripton");
        }
        call(token, "GET", "beta/pages/typo", null, 404, "page.not-found");
    }

    /** What 1.4 and 1.5 calls accept, they go on accepting. */
    @Test
    void anOlderCallStillIgnoresAFieldItDoesNotKnow() throws Exception {
        String token = token("beta", "older", "CONFIGURE_SITE");
        call(token, "POST", "beta/uploads", "{\"kind\":\"static-file\",\"size\":1,\"sha256\":\"" + "0".repeat(64)
                + "\",\"comment\":\"x\"}", 201, "id");
    }

    @Test
    void nullIsNoValueWhereItMeansNothing() throws Exception {
        String token = token("acme", "nulls", "CONFIGURE_SITE", "MANAGE_DOCUMENTS");
        var made = call(token, "POST", "acme/fragments", "{\"name\":\"_nulls\",\"html\":\"<p>Kept</p>\","
                + "\"thxml\":\"<thlogic/>\"}", 201, "Kept");
        String print = "{\"fingerprint\":\"" + made.at("/fingerprint").asString() + "\",";
        call(token, "PATCH", "acme/fragments/_nulls", print + "\"html\":null}", 400, "'html' cannot be null");
        assertThat(call(token, "PATCH", "acme/fragments/_nulls", print + "\"html\":5}", 400, "request.invalid-field")
                .at("/detail").asString()).doesNotContain("null");
        call(token, "PATCH", "acme/fragments/_nulls", print + "\"thxml\":null}", 200, "\"thxml\":null");
        call(token, "GET", "acme/fragments/_nulls", null, 200, "Kept");
        call(token, "PATCH", "acme/documents?name=x.pdf", "{\"disabled\":null}", 400, "request.invalid-field");
        for (String field : new String[] {"set", "remove"}) {
            call(token, "PATCH", "acme/messages", "{\"" + field + "\":null}", 400, "request.invalid-field");
        }
    }

    // --- retries ------------------------------------------------------------------------------------

    /** The case that cannot be undone: between the call and its retry an editor saves another change. */
    @Test
    void aRetriedWithdrawalDoesNotDiscardAChangeMadeSince() throws Exception {
        String token = token("beta", "retry", "EDIT_PAGES", "APPROVE_PAGES", "DISABLE_PAGES");
        String editor = token("beta", "retry-editor", "EDIT_PAGES");
        call(token, "POST", "beta/pages", "{\"slug\":\"retried\",\"title\":\"Retried\",\"template\":\"_master\"}", 201, "retried");
        String published = keyed(token, "beta/pages/retried/publish", null, "publish-1").body();
        assertThat(published).contains("published");
        assertThat(keyed(token, "beta/pages/retried/publish", null, "publish-1").headers()
                .firstValue("Idempotent-Replayed")).hasValue("true");
        for (String text : new String[] {"First", "Second"}) {
            String print = call(editor, "GET", "beta/pages/retried", null, 200, "fingerprint").at("/fingerprint")
                    .asString();
            call(editor, "PATCH", "beta/pages/retried", "{\"fingerprint\":\"" + print
                    + "\",\"html\":\"<main id=\\\"content\\\"><h1>" + text + "</h1></main>\"}", 200, "revision");
            assertThat(keyed(token, "beta/pages/retried/withdraw", null, "withdraw-1").statusCode()).isEqualTo(200);
        }
        assertThat(call(editor, "GET", "beta/pages/retried", null, 200, "Second").at("/editing").asString())
                .isEqualTo("revision");

        String print = call(token, "GET", "beta/review/retried", null, 200, "fingerprint").at("/entry/fingerprint").asString();
        String approve = "{\"fingerprint\":\"" + print + "\"}";
        String first = keyed(token, "beta/review/retried/approve", approve, "approve-1").body();
        HttpResponse<String> again = keyed(token, "beta/review/retried/approve", approve, "approve-1");
        assertThat(again.statusCode()).as(again.body()).isEqualTo(200);
        assertThat(again.body()).isEqualTo(first);
    }

    // --- fragments and messages ---------------------------------------------------------------------

    @Test
    void aFragmentsTextIsFoundBySearchAsSoonAsItIsSaved() throws Exception {
        String token = token("acme", "search", "CONFIGURE_SITE", "EDIT_PAGES", "DISABLE_PAGES");
        call(token, "POST", "acme/fragments", "{\"name\":\"_hours\",\"html\":\"<p id=\\\"h\\\">Nine to five</p>\"}", 201,
                "_hours");
        String fingerprint = call(token, "POST", "acme/pages", "{\"slug\":\"visit\",\"title\":\"Visit\",\"template\":\"_master\"}", 201, "visit")
                .at("/fingerprint").asString();
        call(token, "PATCH", "acme/pages/visit", "{\"fingerprint\":\"" + fingerprint + "\",\"html\":"
                + "\"<!DOCTYPE html><html><head><title>V</title></head><body><main id=\\\"content\\\"><h1>Visit</h1>"
                + "<div id=\\\"hours\\\"></div></main></body></html>\",\"thxml\":\"<thlogic><attr sel=\\\"#hours\\\" "
                + "th:insert=\\\"~{${#strings.replace(master,'_master','_hours')} :: #h}\\\"/></thlogic>\"}", 200, "visit");
        call(token, "POST", "acme/pages/visit/publish", null, 200, "published");
        var site = SiteViews.toView(sites.find("acme").orElseThrow());
        assertThat(pageTexts.indexableText(site, "visit", Locale.ENGLISH)).contains("Nine to five");
        Path source = layout.siteDir("acme").resolve("templates/_hours.html");
        Files.writeString(source, "<p id=\"h\">Ten to six</p>");
        assertThat(pageTexts.indexableText(site, "visit", Locale.ENGLISH)).as("changed on the server")
                .contains("Ten to six");
    }

    @Test
    void whoMayNotListThePagesLearnsHowManyAMasterCarriesNotWhich() throws Exception {
        String editor = token("acme", "lister", "CONFIGURE_SITE", "EDIT_PAGES");
        String designer = token("acme", "no-lister", "CONFIGURE_SITE");
        call(editor, "POST", "acme/pages", "{\"slug\":\"secret-launch\",\"template\":\"_master\"}", 201, "secret");
        var seen = call(editor, "GET", "acme/fragments/_master", null, 200, "secret-launch");
        var hidden = call(designer, "GET", "acme/fragments/_master", null, 200, "\"masterOf\":[]");
        assertThat(hidden.at("/masterOfCount").asInt()).isPositive().isEqualTo(seen.at("/masterOf").size());
        assertThat(hidden.toString()).doesNotContain("secret-launch");
        call(editor, "DELETE", "acme/pages/secret-launch", null, 200, "secret-launch");
    }

    @Test
    void messagesCountWhatChanged() throws Exception {
        String token = token("beta", "counter", "CONFIGURE_SITE");
        String set = "{\"set\":{\" count.a \":{\"en\":\"A\"},\"count.b\":{\"en\":\"B\"}},\"remove\":[\"count.none\"]}";
        for (String mode : new String[] {"?dryRun=true", ""}) {
            call(token, "PATCH", "beta/messages" + mode, set, 200, "\"values\":2,\"removed\":0");
        }
        call(token, "PATCH", "beta/messages", set, 200, "\"values\":0,\"removed\":0");
        verify(siteLog, org.mockito.Mockito.times(1)).auditNow(eq("beta"), any(), eq("messages.changed"),
                contains("token=counter"));
        call(token, "PATCH", "beta/messages", "{\"set\":{\"count.a\":{\"en\":\"x\"}},\"remove\":[\" count.a\"]}", 400,
                "messages.invalid");
        for (String mode : new String[] {"?dryRun=true", ""}) {
            call(token, "PATCH", "beta/messages" + mode, "{\"set\":{\"count.b\":{\"en\":\"\",\"es\":\"\"}},"
                    + "\"remove\":[\"count.a \"]}", 200, "\"values\":1,\"removed\":1");
        }
        verify(siteLog, never()).auditNow(eq("beta"), any(), eq("messages.changed"), contains("0 set, 0 removed"));
    }
}
