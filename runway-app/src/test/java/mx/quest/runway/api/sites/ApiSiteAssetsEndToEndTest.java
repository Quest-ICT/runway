package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.verify;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;

/** A site's files, documents, icons and manifest over HTTP: what visitors then get, and what is refused. */
class ApiSiteAssetsEndToEndTest extends SiteApiTestBase {

    private static final String SVG = "<svg xmlns=\\\"http://www.w3.org/2000/svg\\\" viewBox=\\\"0 0 8 8\\\">"
            + "<rect width=\\\"8\\\" height=\\\"8\\\" fill=\\\"red\\\"/></svg>";

    @Test
    void aFileIsStoredListedDownloadedAndDeleted() throws Exception {
        String token = token("acme", "files", "CONFIGURE_SITE");
        String css = "{\"folder\":\"css\",\"name\":\"site.css\",\"text\":\"body{color:red}\"}";
        call(token, "POST", "acme/files?dryRun=true", css, 201, "\"path\":\"css/site.css\"");
        assertThat(visit("acme", "/static/css/site.css").status()).as("a dry run stores nothing").isEqualTo(404);
        call(token, "POST", "acme/files", css, 201, "\"url\":\"/static/css/site.css\"");
        assertThat(visit("acme", "/static/css/site.css").text()).contains("body{color:red}");
        for (String mode : new String[] {"?dryRun=true", ""}) {
            call(token, "POST", "acme/files" + mode, css, 409, "file.already-exists");
        }
        call(token, "POST", "acme/files", css.replace("red", "blue").replace("}\"}", "}\",\"replace\":true}"), 201,
                "css/site.css");
        assertThat(visit("acme", "/static/css/site.css").text()).contains("blue");
        verify(siteLog, org.mockito.Mockito.times(2)).auditNow(eq("acme"), startsWith("api:"), eq("static.uploaded"),
                contains("css/site.css via=api token=files"));

        byte[] image = {(byte) 0x89, 'P', 'N', 'G', 0, 1, 2, 3};
        String id = upload(token, "acme", "static-file", image);
        String body = "{\"name\":\"a b.png\",\"uploadId\":\"" + id + "\"}";
        call(token, "POST", "acme/files?dryRun=true", body, 201, ".png");
        String path = call(token, "POST", "acme/files", body, 201, ".png").at("/path").asString();
        call(token, "POST", "acme/files", body.replace("a b", "c"), 404, "upload.not-found");
        HttpRequest get = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.boundPort()
                + "/__api/v1/sites/acme/files/content?path=" + java.net.URLEncoder.encode(path,
                StandardCharsets.UTF_8))).header("Authorization", "Bearer " + token).build();
        HttpResponse<byte[]> got = client.send(get, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(got.body()).isEqualTo(image);
        assertThat(got.headers().firstValue("Content-Type")).hasValue("application/octet-stream");

        call(token, "GET", "acme/files", null, 200, "\"path\":\"css\",\"kind\":\"folder\"");
        call(token, "GET", "acme/files?folder=css", null, 200, "\"path\":\"css/site.css\",\"kind\":\"file\"");
        call(token, "GET", "acme/storage", null, 200, "\"ceilingBytes\":null");
        call(token, "DELETE", "acme/files?path=css", null, 409, "file.folder-not-empty");
        call(token, "DELETE", "acme/files?path=css/site.css&dryRun=true", null, 200, "css/site.css");
        assertThat(visit("acme", "/static/css/site.css").status()).isEqualTo(200);
        call(token, "DELETE", "acme/files?path=css/site.css", null, 200, "css/site.css");
        call(token, "DELETE", "acme/files?path=css", null, 200, "\"kind\":\"folder\"");
        call(token, "DELETE", "acme/files?path=css", null, 404, "file.not-found");
        call(token, "POST", "acme/files/folders", "{\"name\":\"img\"}", 201, "\"path\":\"img\"");
    }

    @Test
    void nothingOutsideTheStaticFolderIsReachedOrStored() throws Exception {
        String token = token("beta", "escape", "CONFIGURE_SITE");
        for (String path : new String[] {"../site.yml", "..%2Fsite.yml", "css/../../users.yml", "%5C..%5Cusers.yml"}) {
            call(token, "GET", "beta/files/content?path=" + path, null, 400, "file.invalid-path");
            call(token, "DELETE", "beta/files?path=" + path, null, 400, "file.invalid-path");
        }
        call(token, "DELETE", "beta/files?path=", null, 400, "file.invalid-path");
        call(token, "GET", "beta/files?folder=nowhere", null, 404, "file.not-found");
        call(token, "POST", "beta/files", "{\"folder\":\"../x\",\"name\":\"a.css\",\"text\":\"\"}", 400,
                "file.invalid-path");
        call(token, "POST", "beta/files", "{\"name\":\"x.html\",\"text\":\"<p>\"}", 422, "file.type-not-allowed");
        call(token, "POST", "beta/files", "{\"name\":\".htaccess\",\"text\":\"\"}", 400, "file.invalid-name");
        call(token, "POST", "beta/files", "{\"folder\":\"doc\",\"name\":\"a.txt\",\"text\":\"\"}", 409,
                "file.documents-folder");
        call(token, "POST", "beta/files", "{\"name\":\"a.txt\"}", 400, "request.one-source");
        call(token, "POST", "beta/files", "{\"name\":\"a.txt\",\"text\":\"\",\"uploadId\":\"u_x\"}", 400,
                "request.one-source");
        call(token, "POST", "beta/files/folders", "{\"name\":\"..\"}", 400, "file.invalid-folder-name");
        call(token, "POST", "beta/files/folders", "{}", 400, "file.invalid-folder-name");
        call(token("beta", "docs-only", "MANAGE_DOCUMENTS"), "GET", "beta/files", null, 403, "CONFIGURE_SITE");
        call(token, "GET", "beta/documents", null, 403, "MANAGE_DOCUMENTS");
        // A link placed in the folder on the server must not lead out of it.
        Path folder = Files.createDirectories(layout.siteDir("beta").resolve("static"));
        Files.createSymbolicLink(folder.resolve("link.txt"), layout.siteDir("beta").resolve("users.yml"));
        call(token, "GET", "beta/files/content?path=link.txt", null, 404, "file.not-found");
    }

    @Test
    void aDocumentIsOfferedWithheldAndDeleted() throws Exception {
        String token = token("acme", "docs", "MANAGE_DOCUMENTS");
        byte[] pdf = "%PDF-1.4 the terms".getBytes(StandardCharsets.UTF_8);
        String body = "{\"name\":\"terms.pdf\",\"uploadId\":\"" + upload(token, "acme", "document", pdf) + "\"}";
        call(token, "POST", "acme/documents", body, 201, "\"disabled\":false");
        assertThat(visit("acme", "/static/doc/terms.pdf").text()).contains("the terms");
        String again = "{\"name\":\"terms.pdf\",\"uploadId\":\"" + upload(token, "acme", "document", pdf) + "\"}";
        call(token, "POST", "acme/documents", again, 409, "document.already-exists");
        call(token, "POST", "acme/documents", again.replace("}", ",\"replace\":true}"), 201, "terms.pdf");

        call(token, "PATCH", "acme/documents?name=terms.pdf", "{}", 400, "request.invalid-field");
        call(token, "PATCH", "acme/documents?name=terms.pdf&dryRun=true", "{\"disabled\":true}", 200, "\"disabled\":true");
        assertThat(visit("acme", "/static/doc/terms.pdf").status()).isEqualTo(200);
        call(token, "PATCH", "acme/documents?name=terms.pdf", "{\"disabled\":true}", 200, "\"disabled\":true");
        assertThat(visit("acme", "/static/doc/terms.pdf").status()).isEqualTo(404);
        assertThat(send(token, "GET", "acme/documents/content?name=terms.pdf", null).body()).contains("the terms");
        call(token, "PATCH", "acme/documents?name=terms.pdf", "{\"disabled\":false}", 200, "\"disabled\":false");
        call(token, "GET", "acme/documents", null, 200, "\"name\":\"terms.pdf\"");

        call(token, "PATCH", "acme/documents?name=none.pdf", "{\"disabled\":true}", 404, "document.not-found");
        call(token, "DELETE", "acme/documents?name=none.pdf", null, 404, "document.not-found");
        call(token, "DELETE", "acme/documents?name=terms.pdf", null, 200, "terms.pdf");
        assertThat(visit("acme", "/static/doc/terms.pdf").status()).isEqualTo(404);
        for (String action : new String[] {"disabled", "enabled", "deleted"}) {
            verify(siteLog).auditNow(eq("acme"), startsWith("api:"), eq("document." + action),
                    contains("terms.pdf via=api token=docs"));
        }
    }

    @Test
    void iconsAreGeneratedSetReadAndDeleted() throws Exception {
        String token = token("acme", "icons", "CONFIGURE_SITE");
        call(token, "POST", "acme/icons/generate?dryRun=true", "{\"svg\":\"" + SVG + "\"}", 200, "icon-512");
        assertThat(call(token, "GET", "acme/icons", null, 200, "icons").toString()).doesNotContain("\"present\":true");
        call(token, "POST", "acme/icons/generate", "{\"svg\":\"not an image\"}", 422, "icon.invalid-svg");
        assertThat(call(token, "POST", "acme/icons/generate", "{\"svg\":\"" + SVG + "\"}", 200, "icon-512")
                .toString()).doesNotContain("\"present\":false");
        assertThat(visit("acme", "/icon-192.png").status()).isEqualTo(200);

        byte[] mine = {1, 2, 3};
        String body = "{\"base64\":\"" + Base64.getEncoder().encodeToString(mine) + "\"}";
        call(token, "PUT", "acme/icons/icon-192", body, 200, "\"present\":true");
        call(token, "GET", "acme/icons/icon-192", null, 200, "\"base64\":\"AQID\"");
        call(token, "PUT", "acme/icons/icon-192", "{\"base64\":\"%%\"}", 400, "icon.invalid-base64");
        call(token, "PUT", "acme/icons/icon-192", "{}", 400, "icon.empty");
        call(token, "PUT", "acme/icons/icon-13", body, 404, "icon.unknown-slot");
        call(token, "PUT", "acme/icons/icon-192", "{\"base64\":\"" + Base64.getEncoder().encodeToString(
                new byte[256 * 1024 + 1]) + "\"}", 422, "icon.too-large");
        call(token, "DELETE", "acme/icons/icon-192", null, 200, "\"present\":false");
        call(token, "DELETE", "acme/icons/icon-192", null, 404, "icon.not-found");
    }

    @Test
    void theManifestChangesFieldByField() throws Exception {
        String token = token("beta", "manifest", "CONFIGURE_SITE");
        call(token, "GET", "beta/manifest", null, 200, "\"name\":null");
        call(token, "PATCH", "beta/manifest", "{\"name\":\"Beta\",\"themeColor\":\"#ABCDEF\"}", 200, "#abcdef");
        call(token, "PATCH", "beta/manifest", "{\"display\":\"browser\",\"themeColor\":null}", 200,
                "\"name\":\"Beta\",\"shortName\":null");
        var bad = call(token, "PATCH", "beta/manifest", "{\"backgroundColor\":\"blue\"}", 400, "manifest.invalid");
        assertThat(bad.at("/field").asString()).isEqualTo("backgroundColor");
        call(token, "PATCH", "beta/manifest", "{\"colour\":\"blue\"}", 400, "request.unknown-field");
        verify(siteLog, org.mockito.Mockito.times(2)).auditNow(eq("beta"), startsWith("api:"),
                eq("manifest.changed"), contains("via=api token=manifest"));
    }
}
