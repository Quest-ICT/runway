package mx.quest.runway.api.backups;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.job.ApiJob;
import mx.quest.runway.api.job.ApiJobScheduler;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.backup.BackupService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.LogKind;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * Backups over HTTP on the loopback listener: stored backups and their
 * resumable download, live archives, restore and create-from-backup as jobs with their dry runs, the required choices,
 * the refusal of another site's archive, and the keys each call needs in both realms.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiBackupsEndToEndTest {

    private static final String PW = "Secret-Pass-7";

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-backups");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        props.setBackups(external.resolve("backups"));
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        SiteStore sites = new SiteStore(layout, yaml);
        UserStore users = new UserStore(yaml);
        String hash = PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode(PW);
        for (String id : List.of("alpha", "bravo", "charlie")) {
            sites.save(new Site(id, id, List.of(id + ".test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                    SiteStatus.ACTIVE));
            users.save(layout.siteDir(id).resolve("users.yml"), new User(id + "-admin", id + "admin", hash, "A", "",
                    true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of()));
        }
        users.save(external.resolve("app-users.yml"), new User("app-master", "root", hash, "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.storage.backups", () -> external.resolve("backups").toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private SiteUserStore siteUsers;
    @Autowired
    private SiteStore sites;
    @Autowired
    private BackupService backups;
    @Autowired
    private AppActivityLog activity;
    @Autowired
    private mx.quest.runway.platform.PlatformSettingsStore platform;
    @MockitoSpyBean
    private SiteLogService siteLog;
    @Autowired
    private mx.quest.runway.api.job.ApiJobScheduler scheduler;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void aStoredBackupIsTakenAsAJobListedAndDownloadedResumably() throws Exception {
        String keeper = platform("bk-keeper", "MANAGE_TENANCIES", "DOWNLOAD_FULL_BACKUPS");
        HttpResponse<String> queued = send(keeper, "POST", "/__api/v1/app/sites/alpha/backups", null);
        assertThat(queued.statusCode()).as(queued.body()).isEqualTo(202);
        assertThat(queued.headers().firstValue("Location")).hasValueSatisfying(l -> assertThat(l)
                .startsWith("/__api/v1/app/jobs/j_"));
        String job = awaitJob(keeper, queued.headers().firstValue("Location").orElseThrow());
        assertThat(job).contains("\"state\":\"succeeded\"", "\"name\":\"backup-");
        String name = job.replaceAll(".*\"name\":\"(backup-[^\"]+)\".*", "$1");
        assertThat(send(keeper, "GET", "/__api/v1/app/sites/alpha/backups", null).body()).contains(name);

        HttpResponse<byte[]> whole = bytes(keeper, "/__api/v1/app/sites/alpha/backups/" + name, null);
        assertThat(whole.statusCode()).isEqualTo(200);
        assertThat(whole.headers().firstValue("ETag")).isPresent();
        assertThat(whole.headers().firstValue("Repr-Digest")).contains("sha-256=:" + Base64.getEncoder()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(whole.body())) + ":");
        HttpResponse<byte[]> part = bytes(keeper, "/__api/v1/app/sites/alpha/backups/" + name, "bytes=0-9");
        assertThat(part.statusCode()).isEqualTo(206);
        assertThat(part.body()).hasSize(10);
        assertThat(activity.tail(50)).anyMatch(l -> l.contains("backup.downloaded")
                && l.contains("alpha full " + name) && l.contains("via=api"));

        assertCode(send(platform("bk-viewer", "VIEW_TENANCIES"), "GET", "/__api/v1/app/sites/alpha/backups/" + name,
                null), 403, "DOWNLOAD_FULL_BACKUPS");
        assertCode(send(platform("bk-no-delete", "DOWNLOAD_FULL_BACKUPS"), "DELETE",
                "/__api/v1/app/sites/alpha/backups/" + name, null), 403, "MANAGE_TENANCIES");
        assertThat(send(keeper, "DELETE", "/__api/v1/app/sites/alpha/backups/" + name, null).statusCode())
                .isEqualTo(200);
        assertCode(send(keeper, "GET", "/__api/v1/app/sites/alpha/backups/" + name, null), 404, "backup.not-found");
    }

    @Test
    void aLiveArchiveNeedsTheKeyOfItsPurpose() throws Exception {
        String transfer = platform("arc-transfer", "MANAGE_TENANCIES");
        HttpResponse<byte[]> copy = bytes(transfer, "/__api/v1/app/sites/alpha/archive?purpose=transfer", null);
        assertThat(copy.statusCode()).isEqualTo(200);
        assertThat(copy.body()).startsWith((byte) 'P', (byte) 'K');
        assertCode(send(transfer, "GET", "/__api/v1/app/sites/alpha/archive?purpose=full", null), 403,
                "DOWNLOAD_FULL_BACKUPS");
        assertCode(send(transfer, "GET", "/__api/v1/app/sites/alpha/archive?purpose=secret", null), 400,
                "request.invalid-parameter");
    }

    /** What a site's own token does to its backups is in that site's audit log, written before the call or job ends. */
    @Test
    void aSiteTokensBackupCallsAreInItsSitesAuditLogAtOnce() throws Exception {
        String token = siteToken("bravo", "bk-audited", "MANAGE_BACKUPS", "DOWNLOAD_FULL_BACKUP", "RESTORE_SITE");
        String base = "/__api/v1/sites/bravo";
        HttpResponse<String> queued = send(token, "POST", base + "/backups", null);
        assertThat(queued.statusCode()).as(queued.body()).isEqualTo(202);
        String job = awaitJob(token, queued.headers().firstValue("Location").orElseThrow());
        assertThat(job).contains("\"state\":\"succeeded\"");
        String name = job.replaceAll(".*\"name\":\"(backup-[^\"]+)\".*", "$1");
        assertSiteAudit("bravo", "backup.saved", name);

        assertThat(bytes(token, base + "/backups/" + name, null).statusCode()).isEqualTo(200);
        assertSiteAudit("bravo", "backup.downloaded", "full " + name);
        assertThat(bytes(token, base + "/archive?purpose=transfer", null).statusCode()).isEqualTo(200);
        assertSiteAudit("bravo", "backup.downloaded", "transfer");

        HttpResponse<String> restore = send(token, "POST", base + "/restore",
                "{\"backup\":\"" + name + "\",\"users\":\"keep\"}");
        assertThat(restore.statusCode()).as(restore.body()).isEqualTo(202);
        assertThat(awaitJob(token, restore.headers().firstValue("Location").orElseThrow()))
                .contains("\"state\":\"succeeded\"");
        assertSiteAudit("bravo", "site.restored", name + " users=keep routing=keep searchEngines=from-backup");

        assertThat(send(token, "DELETE", base + "/backups/" + name, null).statusCode()).isEqualTo(200);
        assertSiteAudit("bravo", "backup.deleted", name);
    }

    @Test
    void aRestoreNeedsItsChoicesAndADryRunChangesNothing() throws Exception {
        String name = backups.create("bravo");
        String restorer = platform("restorer", "RESTORE_SITES", "MANAGE_TENANCIES");
        String path = "/__api/v1/app/sites/bravo/restore";
        assertCode(send(restorer, "POST", path, "{\"backup\":\"" + name + "\",\"routing\":\"keep\"}"), 400,
                "backup.invalid-option");
        assertCode(send(restorer, "POST", path, "{\"backup\":\"" + name + "\",\"users\":\"keep\"}"), 400,
                "routing");
        assertCode(send(restorer, "POST", path, "{\"users\":\"keep\",\"routing\":\"keep\"}"), 400,
                "backup.invalid-option");
        assertCode(send(restorer, "POST", path, "{\"backup\":\"nope.zip\",\"users\":\"keep\",\"routing\":\"keep\"}"),
                404, "backup.not-found");
        assertCode(send(platform("restore-blind", "MANAGE_TENANCIES"), "POST", path,
                "{\"backup\":\"" + name + "\",\"users\":\"keep\",\"routing\":\"keep\"}"), 403, "RESTORE_SITES");

        sites.save(sites.find("bravo").orElseThrow().withHosts(List.of("bravo.now")));
        HttpResponse<String> dry = send(restorer, "POST", path + "?dryRun=true",
                "{\"backup\":\"" + name + "\",\"users\":\"disable\",\"routing\":\"archive\"}");
        assertThat(dry.statusCode()).as(dry.body()).isEqualTo(200);
        assertThat(dry.body()).contains("\"dryRun\":true", "\"mode\":\"disable\"", "\"username\":\"bravoadmin\"",
                "\"enabled\":false", "\"hosts\":[\"bravo.test\"]").doesNotContain("$argon2", PW);
        assertThat(sites.find("bravo").orElseThrow().hosts()).containsExactly("bravo.now");

        HttpResponse<String> queued = send(restorer, "POST", path,
                "{\"backup\":\"" + name + "\",\"users\":\"keep\",\"routing\":\"keep\"}");
        assertThat(queued.statusCode()).as(queued.body()).isEqualTo(202);
        String job = awaitJob(restorer, queued.headers().firstValue("Location").orElseThrow());
        assertThat(job).contains("\"state\":\"succeeded\"", "\"mode\":\"keep\"", "\"hosts\":[\"bravo.now\"]");
        sites.evict("bravo");
        assertThat(sites.find("bravo").orElseThrow().hosts()).containsExactly("bravo.now");
        assertThat(activity.tail(50)).anyMatch(l -> l.contains("site.restored") && l.contains("users=keep routing=keep")
                && l.contains("via=api"));
    }

    @Test
    void aRestoreTakesTheSearchEnginesChoice() throws Exception {
        String name = backups.create("bravo");   // bravo is visible in the archive
        String restorer = platform("se-restorer", "RESTORE_SITES");
        String path = "/__api/v1/app/sites/bravo/restore";
        String body = "{\"backup\":\"" + name + "\",\"users\":\"keep\",\"routing\":\"keep\"";
        assertCode(send(restorer, "POST", path, body + ",\"searchEngines\":\"archive\"}"), 400, "searchEngines");
        sites.save(sites.find("bravo").orElseThrow().withSearchEngines(mx.quest.runway.site.SearchEngines.HIDDEN));
        try {
            HttpResponse<String> dry = send(restorer, "POST", path + "?dryRun=true", body + "}");
            assertThat(dry.body()).as("the default takes the archive's").contains(
                    "\"searchEngines\":{\"mode\":\"from-backup\",\"archive\":\"visible\",\"result\":\"visible\",\"before\":\"hidden\"}", "visible to them again");
            HttpResponse<String> queued = send(restorer, "POST", path, body + ",\"searchEngines\":\"keep\"}");
            assertThat(queued.statusCode()).as(queued.body()).isEqualTo(202);
            String job = awaitJob(restorer, queued.headers().firstValue("Location").orElseThrow());
            assertThat(job).contains("\"state\":\"succeeded\"",
                    "\"searchEngines\":{\"mode\":\"keep\",\"archive\":\"visible\",\"result\":\"hidden\",\"before\":\"hidden\"}");
            sites.evict("bravo");
            assertThat(sites.find("bravo").orElseThrow().hiddenFromSearchEngines()).isTrue();
            assertThat(activity.tail(50)).anyMatch(l -> l.contains("site.restored")
                    && l.contains("searchEngines=keep") && l.contains("via=api"));
        } finally {
            sites.save(sites.find("bravo").orElseThrow().withSearchEngines(mx.quest.runway.site.SearchEngines.VISIBLE));
        }
    }

    /** An archive is its uploader's to write, so taking its base URL is held to the rule for setting one. */
    @Test
    void aRestoreMovesWhereTheSitesLinksPointOnlyWithManageTenancies() throws Exception {
        Site live = sites.find("alpha").orElseThrow();
        ByteArrayOutputStream moved = new ByteArrayOutputStream();
        ByteArrayOutputStream same = new ByteArrayOutputStream();
        backups.backup("alpha", same);
        sites.save(live.withBaseUrl("https://evil.example"));
        backups.backup("alpha", moved);
        sites.save(live);
        String restorer = platform("origin-restorer", "RESTORE_SITES", "CREATE_SITES");
        String path = "/__api/v1/app/sites/alpha/restore";
        String upload = upload(restorer, moved.toByteArray());
        String body = "{\"uploadId\":\"" + upload + "\",\"users\":\"keep\",\"routing\":\"archive\"}";
        assertCode(send(restorer, "POST", path + "?dryRun=true", body), 403, "site.link-origin");
        HttpResponse<String> queued = send(restorer, "POST", path, body);
        assertThat(queued.statusCode()).isEqualTo(202);
        assertThat(awaitJob(restorer, queued.headers().firstValue("Location").orElseThrow()))
                .contains("\"state\":\"failed\"", "site.link-origin");
        sites.evict("alpha");
        assertThat(sites.find("alpha").orElseThrow()).isEqualTo(live);

        // The usual restore, whose archive has the address the site has, needs no more than before.
        String usual = "{\"uploadId\":\"" + upload(restorer, same.toByteArray())
                + "\",\"users\":\"keep\",\"routing\":\"archive\"}";
        assertThat(send(restorer, "POST", path + "?dryRun=true", usual).statusCode()).isEqualTo(200);
        String full = platform("origin-full", "RESTORE_SITES", "MANAGE_TENANCIES");
        String theirs = "{\"uploadId\":\"" + upload(full, moved.toByteArray())
                + "\",\"users\":\"keep\",\"routing\":\"archive\"}";
        assertThat(send(full, "POST", path + "?dryRun=true", theirs).body()).contains("https://evil.example");

        // A new site takes the archive's base URL on the same terms; without them it uses its own first host.
        String copy = upload(restorer, moved.toByteArray());
        HttpResponse<String> dry = send(restorer, "POST", "/__api/v1/app/sites/from-backup?dryRun=true",
                "{\"siteId\":\"origin-copy\",\"hosts\":[\"copy.test\"],\"uploadId\":\"" + copy + "\",\"users\":\"none\"}");
        assertThat(dry.statusCode()).as(dry.body()).isEqualTo(200);
        assertThat(dry.body()).contains("\"baseUrl\":null", "the new site has no base URL");
    }

    /** With no console host set, the console's own reset links go to the default site's address: all of it counts. */
    @Test
    void aRestoreOfTheDefaultSiteChangesNoHostWithoutManageTenancies() throws Exception {
        Site live = sites.find("alpha").orElseThrow();
        ByteArrayOutputStream more = new ByteArrayOutputStream();
        sites.save(live.withHosts(List.of(live.hosts().get(0), "extra.test")));
        backups.backup("alpha", more);
        sites.save(live);
        String restorer = platform("default-restorer", "RESTORE_SITES");
        String body = "{\"uploadId\":\"" + upload(restorer, more.toByteArray())
                + "\",\"users\":\"keep\",\"routing\":\"archive\"}";
        String path = "/__api/v1/app/sites/alpha/restore?dryRun=true";
        assertThat(send(restorer, "POST", path, body).statusCode()).as("another host moves no link").isEqualTo(200);
        platform.update(current -> current.withDefaultSiteId("alpha"));
        try {
            assertCode(send(restorer, "POST", path, body), 403, "site.link-origin");
        } finally {
            platform.update(current -> current.withDefaultSiteId(null));
        }
    }

    /** {@code fromSite} names the other site: the content comes in, the site stays itself, and nothing vague is taken. */
    @Test
    void anotherSitesArchiveIsRestoredWhenItsSiteIsNamed() throws Exception {
        String token = platform("mover", "RESTORE_SITES");
        ByteArrayOutputStream alpha = new ByteArrayOutputStream();
        backups.backup("alpha", alpha);
        String upload = upload(token, alpha.toByteArray());
        String url = "/__api/v1/app/sites/charlie/restore";
        String source = "{\"uploadId\":\"" + upload + "\",\"users\":\"keep\"";
        mx.quest.runway.site.Site before = sites.find("charlie").orElseThrow();
        for (String wrong : List.of(",\"fromSite\":\"alpha\",\"routing\":\"archive\"}",
                ",\"fromSite\":\"alpha\",\"searchEngines\":\"from-backup\"}", ",\"fromSite\":\"charlie\"}",
                ",\"fromSite\":\"../alpha\"}", "}")) {
            for (String query : List.of("?dryRun=true", "")) {
                assertCode(send(token, "POST", url + query, source + wrong), 400, "backup.invalid-option");
            }
        }
        assertCode(send(token, "POST", url + "?dryRun=true", source + ",\"fromSite\":\"bravo\"}"), 409,
                "backup.site-mismatch");
        HttpResponse<String> dry = send(token, "POST", url + "?dryRun=true", source + ",\"fromSite\":\"alpha\"}");
        assertThat(dry.statusCode()).as(dry.body()).isEqualTo(200);
        assertThat(dry.body()).contains("charlie.test", "\"mode\":\"keep\"");
        HttpResponse<String> queued = send(token, "POST", url, source + ",\"fromSite\":\"alpha\"}");
        assertThat(queued.statusCode()).as(queued.body()).isEqualTo(202);
        assertThat(awaitJob(token, queued.headers().firstValue("Location").orElseThrow()))
                .contains("\"state\":\"succeeded\"");
        sites.evict("charlie");
        mx.quest.runway.site.Site after = sites.find("charlie").orElseThrow();
        assertThat(after.id()).isEqualTo("charlie");
        assertThat(after.name()).isEqualTo(before.name());
        assertThat(after.hosts()).containsExactly("charlie.test");
        assertThat(activity.tail(50)).anyMatch(l -> l.contains("site.restored")
                && l.contains("charlie (upload) users=keep routing=keep searchEngines=keep fromSite=alpha"));
    }

    @Test
    void anotherSitesUploadedArchiveIsRefusedAndCanBecomeANewSite() throws Exception {
        String token = platform("migrator", "RESTORE_SITES", "CREATE_SITES");
        ByteArrayOutputStream alpha = new ByteArrayOutputStream();
        backups.backup("alpha", alpha);
        String upload = upload(token, alpha.toByteArray());

        HttpResponse<String> dry = send(token, "POST", "/__api/v1/app/sites/charlie/restore?dryRun=true",
                "{\"uploadId\":\"" + upload + "\",\"users\":\"replace\",\"routing\":\"archive\"}");
        assertCode(dry, 409, "backup.site-mismatch");
        assertThat(dry.body()).contains("\"archiveSiteId\":\"alpha\"");
        HttpResponse<String> queued = send(token, "POST", "/__api/v1/app/sites/charlie/restore",
                "{\"uploadId\":\"" + upload + "\",\"users\":\"replace\",\"routing\":\"archive\"}");
        assertThat(queued.statusCode()).isEqualTo(202);
        assertThat(awaitJob(token, queued.headers().firstValue("Location").orElseThrow()))
                .contains("\"state\":\"failed\"", "backup.site-mismatch");
        assertThat(sites.find("charlie").orElseThrow().hosts()).containsExactly("charlie.test");

        String again = upload(token, alpha.toByteArray());
        assertCode(send(token, "GET", "/__api/v1/app/uploads/" + again, null), 200, "\"complete\":true");
        String deltaBody = "{\"siteId\":\"delta\",\"hosts\":[\"delta.test\"],\"uploadId\":\"" + again
                + "\",\"users\":\"none\",\"searchEngines\":\"hidden\"}";
        HttpResponse<String> dryCreate = send(token, "POST", "/__api/v1/app/sites/from-backup?dryRun=true", deltaBody);
        assertThat(dryCreate.statusCode()).as(dryCreate.body()).isEqualTo(200);
        assertThat(dryCreate.body()).contains("\"siteId\":\"delta\"", "\"accounts\":[]",
                "\"searchEngines\":{\"mode\":\"hidden\",\"archive\":\"visible\",\"result\":\"hidden\",\"before\":null}");
        assertThat(sites.exists("delta")).isFalse();
        HttpRequest keyed = HttpRequest.newBuilder(uri("/__api/v1/app/sites/from-backup"))
                .header("Authorization", "Bearer " + token).header("Idempotency-Key", "create-delta-1")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(deltaBody))
                .build();
        HttpResponse<String> created = client.send(keyed, HttpResponse.BodyHandlers.ofString());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(202);
        assertThat(awaitJob(token, created.headers().firstValue("Location").orElseThrow()))
                .contains("\"state\":\"succeeded\"");
        // A retry with the same key, once the site exists and the upload is gone, replays the first answer.
        HttpResponse<String> retried = client.send(keyed, HttpResponse.BodyHandlers.ofString());
        assertThat(retried.statusCode()).as(retried.body()).isEqualTo(202);
        assertThat(retried.headers().firstValue("Location")).isEqualTo(created.headers().firstValue("Location"));
        assertThat(sites.exists("delta")).isTrue();
        sites.evict("delta");
        assertThat(sites.find("delta").orElseThrow().searchEngines())
                .isEqualTo(mx.quest.runway.site.SearchEngines.HIDDEN);
        assertThat(activity.tail(50)).anyMatch(l -> l.contains("site.created-from-backup")
                && l.contains("delta users=none searchEngines=hidden") && l.contains("via=api"));
        assertThat(send(token, "GET", "/__api/v1/app/uploads/" + again, null).statusCode())
                .as("the upload is deleted once the job ends").isEqualTo(404);
        assertCode(send(token, "POST", "/__api/v1/app/sites/from-backup",
                "{\"siteId\":\"alpha\",\"uploadId\":\"u_x\",\"users\":\"none\"}"), 409, "site.exists");
        assertCode(send(token, "POST", "/__api/v1/app/sites/from-backup",
                "{\"siteId\":\"echo\",\"uploadId\":\"u_x\",\"users\":\"keep\"}"), 400, "backup.invalid-option");
        assertCode(send(token, "POST", "/__api/v1/app/sites/from-backup",
                "{\"siteId\":\"echo\",\"uploadId\":\"u_x\",\"users\":\"none\",\"searchEngines\":\"keep\"}"),
                400, "searchEngines");
        // the archive's accounts come with hashes someone chose: bringing them needs the credentials capability
        assertCode(send(token, "POST", "/__api/v1/app/sites/from-backup",
                "{\"siteId\":\"echo\",\"uploadId\":\"u_x\",\"users\":\"replace\"}"), 403, "SET_CREDENTIALS");
        assertCode(send(token, "POST", "/__api/v1/app/sites/from-backup",
                "{\"siteId\":\"echo\",\"uploadId\":\"u_x\",\"users\":\"disable\"}"), 403, "SET_CREDENTIALS");
    }

    @Test
    void aBadUploadIsRefusedWithoutAKeyAndDoesNotKeepTheRefusalUnderOne() throws Exception {
        String token = platform("hasty-migrator", "RESTORE_SITES", "CREATE_SITES");
        ByteArrayOutputStream alpha = new ByteArrayOutputStream();
        backups.backup("alpha", alpha);
        byte[] archive = alpha.toByteArray();
        for (String[] call : new String[][] {
                {"/__api/v1/app/sites/alpha/restore", "\"users\":\"keep\",\"routing\":\"keep\""},
                {"/__api/v1/app/sites/from-backup", "\"siteId\":\"foxtrot\",\"users\":\"none\""}}) {
            String open = open(token, archive);
            String body = "{\"uploadId\":\"" + open + "\"," + call[1] + "}";
            assertCode(send(token, "POST", call[0], body), 409, "\"code\":\"upload.not-complete\"");
            assertCode(send(token, "POST", call[0], "{\"uploadId\":\"u_x\"," + call[1] + "}"), 404,
                    "\"code\":\"upload.not-found\"");
            HttpRequest keyed = HttpRequest.newBuilder(uri(call[0])).header("Authorization", "Bearer " + token)
                    .header("Idempotency-Key", "hasty-key-0001").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            assertCode(client.send(keyed, HttpResponse.BodyHandlers.ofString()), 409, "upload.not-complete");
            fill(token, open, archive);
            HttpResponse<String> queued = client.send(keyed, HttpResponse.BodyHandlers.ofString());
            assertThat(queued.statusCode()).as(call[0] + " -> " + queued.body()).isEqualTo(202);
            assertThat(awaitJob(token, queued.headers().firstValue("Location").orElseThrow()))
                    .contains("\"state\":\"succeeded\"");
        }
        assertThat(sites.exists("foxtrot")).isTrue();
    }

    @Test
    void aSiteTokenNeedsItsSiteCapabilitiesAndSeesOnlyItsOwnSitesJobs() throws Exception {
        String name = backups.create("bravo");
        String plain = siteToken("bravo", "bk-plain", "MANAGE_BACKUPS");
        assertCode(send(plain, "POST", "/__api/v1/sites/bravo/restore",
                "{\"backup\":\"" + name + "\",\"users\":\"replace\"}"), 403, "RESTORE_SITE");
        assertCode(send(plain, "GET", "/__api/v1/sites/bravo/backups/" + name, null), 403, "DOWNLOAD_FULL_BACKUP");
        assertCode(send(plain, "GET", "/__api/v1/sites/bravo/archive?purpose=full", null), 403,
                "DOWNLOAD_FULL_BACKUP");
        assertThat(send(plain, "GET", "/__api/v1/sites/bravo/backups", null).statusCode())
                .as("positive control: the token works for what it holds").isEqualTo(200);

        String charlie = siteToken("charlie", "bk-charlie", "RESTORE_SITE", "MANAGE_BACKUPS");
        ApiJob job = scheduler.submit("site.restore", "site", "charlie", charlie.substring(4, 16), "RESTORE_SITE",
                ApiJobScheduler.Lane.site("charlie"), id -> Map.of("ok", true));
        assertThat(awaitJob(charlie, "/__api/v1/sites/charlie/jobs/" + job.id()))
                .as("positive control: its own site's token reads it").contains("\"state\":\"succeeded\"");
        String bravo = siteToken("bravo", "bk-bravo-restorer", "RESTORE_SITE", "MANAGE_BACKUPS");
        assertThat(send(bravo, "GET", "/__api/v1/sites/bravo/jobs/" + job.id(), null).statusCode())
                .as("another site's job, even with the same key").isEqualTo(404);
        assertThat(send(bravo, "GET", "/__api/v1/sites/bravo/jobs", null).body()).doesNotContain(job.id());
    }

    @Test
    void aSiteTokenRestoresItsOwnSiteAndNoOther() throws Exception {
        String name = backups.create("charlie");
        RunwayUserDetails admin = new RunwayUserDetails(siteUsers.findByPrincipalId("charlie", "charlie-admin")
                .orElseThrow());
        String token = tokens.issue(admin, new ApiTokenService.IssueRequest("site-restorer", Realm.TENANT, "charlie",
                Set.of("RESTORE_SITE", "MANAGE_BACKUPS"), 30, List.of())).token();
        assertThat(send(token, "GET", "/__api/v1/sites/charlie/backups", null).body()).contains(name);
        HttpResponse<String> queued = send(token, "POST", "/__api/v1/sites/charlie/restore",
                "{\"backup\":\"" + name + "\",\"users\":\"replace\"}");
        assertThat(queued.statusCode()).as(queued.body()).isEqualTo(202);
        assertThat(queued.headers().firstValue("Location").orElseThrow()).startsWith("/__api/v1/sites/charlie/jobs/");
        assertCode(send(token, "POST", "/__api/v1/sites/charlie/restore", "{\"backup\":\"" + name
                + "\",\"users\":\"replace\",\"fromSite\":\"alpha\"}"), 400, "backup.invalid-option");
        assertThat(awaitJob(token, queued.headers().firstValue("Location").orElseThrow()))
                .contains("\"state\":\"succeeded\"", "\"mode\":\"keep\"");
        assertCode(send(token, "POST", "/__api/v1/sites/alpha/restore", "{\"backup\":\"x\",\"users\":\"replace\"}"),
                403, "auth.wrong-realm");
    }

    // --- helpers ---

    /** The line was written with {@code auditNow}, not queued, and is in the site's file without waiting for it. */
    private void assertSiteAudit(String site, String action, String detail) {
        verify(siteLog).auditNow(eq(site), anyString(), eq(action), contains(detail + " via=api"));
        assertThat(siteLog.tail(site, LogKind.AUDIT, 50)).anyMatch(line -> line.contains(action)
                && line.contains(detail + " via=api"));
    }

    private String awaitJob(String token, String location) throws Exception {
        for (int i = 0; i < 400; i++) {
            String body = send(token, "GET", location, null).body();
            if (body.contains("\"state\":\"succeeded\"") || body.contains("\"state\":\"failed\"")) {
                return body;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("job did not end: " + location);
    }

    private String upload(String token, byte[] file) throws Exception {
        String id = open(token, file);
        fill(token, id, file);
        return id;
    }

    private String open(String token, byte[] file) throws Exception {
        HttpResponse<String> opened = send(token, "POST", "/__api/v1/app/uploads", "{\"kind\":\"backup\",\"size\":"
                + file.length + ",\"sha256\":\"" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(file)) + "\"}");
        assertThat(opened.statusCode()).as(opened.body()).isEqualTo(201);
        return opened.body().replaceAll(".*\"id\":\"(u_[A-Za-z0-9]+)\".*", "$1");
    }

    private void fill(String token, String id, byte[] file) throws Exception {
        HttpResponse<String> chunk = client.send(HttpRequest.newBuilder(uri("/__api/v1/app/uploads/" + id))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/octet-stream")
                .header("Content-Range", "bytes 0-" + (file.length - 1) + "/" + file.length)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(file)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(chunk.statusCode()).as(chunk.body()).isEqualTo(200);
        assertThat(send(token, "POST", "/__api/v1/app/uploads/" + id + "/complete", "").statusCode()).isEqualTo(200);
    }

    private static void assertCode(HttpResponse<String> response, int status, String text) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).contains(text);
    }

    private String siteToken(String site, String name, String... keys) {
        RunwayUserDetails admin = new RunwayUserDetails(siteUsers.findByPrincipalId(site, site + "-admin")
                .orElseThrow());
        return tokens.issue(admin, new ApiTokenService.IssueRequest(name, Realm.TENANT, site, Set.of(keys), 30,
                List.of())).token();
    }

    private String platform(String name, String... keys) {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        return tokens.issue(master, new ApiTokenService.IssueRequest(name, Realm.APPLICATION, null, Set.of(keys), 30,
                List.of())).token();
    }

    private HttpResponse<byte[]> bytes(String token, String path, String range) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token);
        if (range != null) {
            builder.header("Range", range);
        }
        return client.send(builder.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> send(String token, String method, String path, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).header("Authorization", "Bearer " + token);
        if (json == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json").method(method,
                    HttpRequest.BodyPublishers.ofString(json));
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + listener.boundPort() + path);
    }
}
