package mx.quest.runway.api.sites;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.List;
import mx.quest.runway.platform.PlatformSettings.EmbedHost;
import mx.quest.runway.site.EditorialLevel;
import mx.quest.runway.site.SiteStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** A site's configuration, tags, security policy, maintenance mode, logs, bandwidth and insights over HTTP. */
class ApiSiteSettingsEndToEndTest extends SiteApiTestBase {

    @Autowired
    private SiteStore sites;
    @Autowired
    private mx.quest.runway.platform.PlatformSettingsStore platform;

    @Test
    void theConfigurationChangesFieldByFieldOrNotAtAll() throws Exception {
        String token = token("acme", "config", "CONFIGURE_SITE");
        call(token, "GET", "acme/config", null, 200, "\"locales\":[\"en\",\"es\"]");
        String change = "{\"name\":\"Acme Corp\",\"contact\":{\"email\":\"hi@acme.test\"},"
                + "\"params\":{\"tone\":\"calm\",\"year\":\"2026\"}}";
        call(token, "PATCH", "acme/config?dryRun=true", change, 200, "Acme Corp");
        assertThat(sites.find("acme").orElseThrow().name()).isEqualTo("acme");
        call(token, "PATCH", "acme/config", change, 200, "Acme Corp");
        verify(siteLog).auditNow(eq("acme"), startsWith("api:"), eq("site-config.changed"),
                contains("name,contact,params via=api token=config"));
        var next = call(token, "PATCH", "acme/config", "{\"contact\":{\"phone\":\"55\"},\"params\":{\"year\":null}}",
                200, "hi@acme.test");
        assertThat(next.at("/config/params").toString()).isEqualTo("{\"tone\":\"calm\"}");
        assertThat(next.at("/config/name").asString()).isEqualTo("Acme Corp");

        for (String bad : new String[] {"{\"name\":\"\"}", "{\"locales\":[\"es\"]}", "{\"locales\":[]}",
                "{\"locales\":[\"en\",\"!\"]}", "{\"defaultLocale\":\"fr\"}",
                "{\"name\":\"Other\",\"editorial\":\"loose\"}"}) {
            call(token, "PATCH", "acme/config", bad, 400, "config.invalid");
        }
        call(token, "PATCH", "acme/config", "{\"name\":\"Other\",\"editorial\":\"reviewed\"}", 403,
                "config.editorial-needs-approval");
        assertThat(sites.find("acme").orElseThrow().name()).as("a refused change writes nothing")
                .isEqualTo("Acme Corp");
        call(token("acme", "chief", "CONFIGURE_SITE", "APPROVE_PAGES"), "PATCH", "acme/config",
                "{\"editorial\":\"enforced\"}", 200, "\"editorial\":\"enforced\"");
        assertThat(sites.find("acme").orElseThrow().editorial()).isEqualTo(EditorialLevel.ENFORCED);

        String editor = token("acme", "pages", "EDIT_PAGES");
        String fp = call(editor, "POST", "acme/pages", "{\"slug\":\"dos\"}", 201, "dos").at("/fingerprint").asString();
        call(editor, "PATCH", "acme/pages/dos", "{\"fingerprint\":\"" + fp + "\",\"locales\":[\"en\",\"es\"]}", 200,
                "saved");
        call(token, "PATCH", "acme/config?dryRun=true", "{\"locales\":[\"en\"]}", 200,
                "\"pagesWithRemovedLanguages\":[\"dos\"]");
    }

    @Test
    void readingNeedsAKeyOfTheSiteAndTheReadKeyChangesNothing() throws Exception {
        String reader = token("beta", "reader", "READ_SITE_SETTINGS");
        for (String path : List.of("config", "seo", "security-policy", "maintenance", "manifest", "icons",
                "logs/settings")) {
            call(reader, "GET", "beta/" + path, null, 200, "{");
        }
        for (String path : List.of("config", "seo", "security-policy", "maintenance", "manifest", "logs/settings")) {
            call(reader, "PATCH", "beta/" + path, "{}", 403, "auth.forbidden");
        }
        String other = token("beta", "editor-only", "EDIT_PAGES");
        for (String path : List.of("config", "seo", "security-policy", "maintenance", "manifest", "icons",
                "logs/settings", "logs/access", "logs/audit", "logs/audit.csv", "bandwidth", "insights")) {
            call(other, "GET", "beta/" + path, null, 403, "auth.forbidden");
        }
        assertThat(send(token("acme", "stranger", "CONFIGURE_SITE"), "GET", "beta/config", null).statusCode())
                .isIn(403, 404);
    }

    @Test
    void theTagsReachThePagesAndABadOneIsNamed() throws Exception {
        String token = token("beta", "seo", "CONFIGURE_SITE", "EDIT_PAGES", "DISABLE_PAGES", "APPROVE_PAGES");
        call(token, "POST", "beta/pages", "{\"slug\":\"tagged\",\"title\":\"Tagged\",\"template\":\"_master\"}", 201,
                "tagged");
        call(token, "POST", "beta/pages/tagged/publish", null, 200, "\"status\":\"published\"");
        String verification = "name=\"google-site-verification\" content=\"g-123\"";
        assertThat(visit("beta", "/tagged").text()).contains("</head>").doesNotContain("google-site-verification");

        call(token, "PATCH", "beta/seo", "{\"googleVerification\":\"g-123\",\"twitterCard\":\"summary\","
                + "\"ogImage\":\"https://beta.test/share.png\"}", 200, "\"googleVerification\":\"g-123\"");
        assertThat(visit("beta", "/tagged").text()).contains(verification)
                .contains("name=\"twitter:card\" content=\"summary\"");
        call(token, "PATCH", "beta/seo", "{\"twitterCard\":null}", 200, "g-123");
        assertThat(visit("beta", "/tagged").text()).as("a tag not named stays, and the card follows the image again")
                .contains(verification).contains("name=\"twitter:card\" content=\"summary_large_image\"");
        verify(siteLog).auditNow(eq("beta"), startsWith("api:"), eq("seo.changed"),
                contains("googleVerification via=api token=seo"));
        var bad = call(token, "PATCH", "beta/seo", "{\"ogType\":\"not a type\"}", 400, "seo.invalid");
        assertThat(bad.at("/field").asString()).isEqualTo("ogType");
        call(token, "PATCH", "beta/seo", "{\"googleVerification\":null}", 200, "\"googleVerification\":null");
        assertThat(visit("beta", "/tagged").text()).contains("</head>").doesNotContain("google-site-verification");
    }

    @Test
    void onlyApprovedHostsAreSwitchedOnAndTheStrictPolicyReachesTheHeader() throws Exception {
        platform.update(now -> now.withEmbedHosts(List.of(new EmbedHost("maps", "Maps", "https://maps.example.com",
                List.of("frame-src")))));
        String token = token("beta", "policy", "CONFIGURE_SITE");
        call(token, "PATCH", "beta/security-policy", "{\"embedHosts\":[\"maps\",\"evil\"]}", 422,
                "policy.unknown-host");
        call(token, "PATCH", "beta/security-policy?dryRun=true", "{\"strict\":true,\"embedHosts\":[\"maps\"]}", 200,
                "\"strict\":true");
        call(token, "GET", "beta/security-policy", null, 200, "\"strict\":false");
        verify(siteLog, never()).auditNow(eq("beta"), startsWith("api:"), eq("site.strict-policy-changed"),
                contains("on"));
        call(token, "PATCH", "beta/security-policy", "{\"strict\":true,\"embedHosts\":[\"maps\",\"maps\"]}", 200,
                "\"on\":true");
        assertThat(visit("beta", "/").text()).contains("https://maps.example.com").doesNotContain("'unsafe-inline'");
        verify(siteLog).auditNow(eq("beta"), startsWith("api:"), eq("site.strict-policy-changed"),
                contains("on via=api token=policy"));
        verify(siteLog).auditNow(eq("beta"), startsWith("api:"), eq("site.embeds-changed"),
                contains("maps via=api token=policy"));
        call(token, "PATCH", "beta/security-policy", "{\"embedHosts\":null}", 200, "\"strict\":true");
        assertThat(visit("beta", "/").text()).doesNotContain("https://maps.example.com");
        verify(siteLog, times(2)).auditNow(eq("beta"), startsWith("api:"), eq("site.embeds-changed"),
                contains("via=api token=policy"));
        verify(siteLog).auditNow(eq("beta"), startsWith("api:"), eq("site.strict-policy-changed"), anyString());
    }

    @Test
    void maintenanceIsSwitchedOnAndOffAndTheApiKeepsAnswering() throws Exception {
        String token = token("acme", "maint", "MAINTENANCE_MODE");
        call(token, "PATCH", "acme/maintenance?dryRun=true", "{\"on\":true}", 200, "\"on\":true");
        assertThat(visit("acme", "/").status()).isNotEqualTo(503);
        call(token, "PATCH", "acme/maintenance", "{\"on\":true,\"message\":\"Back at noon\"}", 200, "Back at noon");
        Answer down = visit("acme", "/");
        assertThat(down.status()).isEqualTo(503);
        assertThat(down.text()).contains("Back at noon");
        call(token, "PATCH", "acme/maintenance", "{\"on\":false}", 200, "\"on\":false");
        assertThat(visit("acme", "/").status()).isNotEqualTo(503);
        verify(siteLog).auditNow(eq("acme"), startsWith("api:"), eq("site.maintenance-changed"), startsWith("off "));
    }

    @Test
    void theLogsAreReadAndATokenCannotShortenThem() throws Exception {
        String token = token("beta", "logs", "VIEW_SITE_LOGS", "CONFIGURE_SITE", "VIEW_SITE_INSIGHTS");
        visit("beta", "/looked-for-and-missing");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> call(token, "GET", "beta/logs/access?lines=1000",
                null, 200, "/looked-for-and-missing"));
        call(token, "GET", "beta/logs/access?lines=0", null, 400, "request.invalid-parameter");

        call(token, "PATCH", "beta/manifest", "{\"name\":\"For the log\"}", 200, "For the log");
        var page = call(token, "GET", "beta/logs/audit?action=manifest&limit=1", null, 200, "manifest.changed");
        assertThat(page.at("/items/0/actor").asString()).startsWith("api:");
        assertThat(send(token, "GET", "beta/logs/audit.csv?action=manifest", null).body())
                .startsWith("time,actor,action,detail\r\n").contains("manifest.changed");
        call(token, "GET", "beta/logs/audit?from=yesterday", null, 400, "activity.invalid-filter");
        call(token, "GET", "beta/logs/audit?cursor=nonsense", null, 400, "request.invalid-parameter");

        int days = call(token, "GET", "beta/logs/settings", null, 200, "retentionDays").at("/retentionDays").asInt();
        int max = call(token, "GET", "beta/logs/settings", null, 200, "max").at("/maxRetentionDays").asInt();
        call(token, "PATCH", "beta/logs/settings", "{\"retentionDays\":" + (days - 1) + "}", 403,
                "logs.retention-shortened");
        call(token, "PATCH", "beta/logs/settings", "{\"retentionDays\":" + (max + 1) + "}", 400,
                "logs.invalid-retention");
        call(token, "PATCH", "beta/logs/settings", "{\"anonymize\":true}", 200, "\"anonymize\":true,\"retentionDays\":"
                + days);
        call(token("beta", "log-reader", "VIEW_SITE_LOGS"), "PATCH", "beta/logs/settings", "{\"anonymize\":false}", 403,
                "CONFIGURE_SITE");

        assertThat(call(token, "GET", "beta/bandwidth", null, 200, "\"quotaBytes\":null").at("/daily").size())
                .isEqualTo(30);
        call(token, "GET", "beta/insights?days=8", null, 400, "request.invalid-parameter");
        call(token, "GET", "beta/insights", null, 200, "\"topNotFound\"");
    }
}
