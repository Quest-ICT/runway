package mx.quest.runway.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import mx.quest.runway.crypto.AesGcmSecretCipher;
import mx.quest.runway.security.RunwaySecurityProperties;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.Enrolment;
import mx.quest.runway.twofactor.TwoFactorStore;
import java.util.Locale;
import java.util.Set;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.SearchEngines;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The restore choices: what becomes of the accounts, whose routing the site keeps, the
 * live state a site manager's restore keeps, the refusal of another site's archive, and the dry run that changes
 * nothing.
 */
class BackupRestoreOptionsTest {

    private static final String HASH = "$argon2id$v=19$m=19456,t=2,p=1$SECRET-SALT$SECRET-HASH";

    @TempDir
    Path external;
    private StorageLayout layout;
    private SiteStore sites;
    private BackupService svc;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        props.setBackups(external.resolve("backups"));
        layout = StorageLayout.from(props);
        sites = new SiteStore(layout, new YamlStore());
        svc = new BackupService(layout, sites, new BackupParticipantRegistry(List.of()), event -> { });
        site("alpha", List.of("alpha.test"), SiteStatus.ACTIVE);
        site("bravo", List.of("bravo.test"), SiteStatus.ACTIVE);
    }

    // --- mismatch ---

    @Test
    void anotherSitesArchiveIsRefusedAndTheTargetIsUntouched() throws IOException {
        users("bravo", user("b-admin", true));
        byte[] alpha = backup("alpha");
        String before = Files.readString(layout.siteDir("bravo").resolve("site.yml"));
        SiteMismatchException refused = (SiteMismatchException) catchIt(() -> svc.restore("bravo",
                new ByteArrayInputStream(alpha), RestoreOptions.platform(RestoreOptions.Users.REPLACE,
                        RestoreOptions.Routing.ARCHIVE)));
        assertThat(refused.archiveSiteId()).isEqualTo("alpha");
        assertThat(refused.targetSiteId()).isEqualTo("bravo");
        assertThat(Files.readString(layout.siteDir("bravo").resolve("site.yml"))).isEqualTo(before);
        assertThat(usernames("bravo")).containsExactly("b-admin");
        assertThatThrownBy(() -> svc.inspect("bravo", new ByteArrayInputStream(alpha),
                RestoreOptions.site(RestoreOptions.Users.REPLACE))).isInstanceOf(SiteMismatchException.class);
        assertThatThrownBy(() -> svc.restore("bravo", new ByteArrayInputStream(alpha), true))
                .as("the console's older entry points get the same guard").isInstanceOf(SiteMismatchException.class);
    }

    /** Named on purpose, another site's content comes in and the target stays itself. */
    @Test
    void anotherSitesArchiveNamedOnPurposeBringsItsContentAndTheSiteStaysItself() throws IOException {
        Site alpha = sites.find("alpha").orElseThrow();
        sites.save(new Site("alpha", "Alpha dev", alpha.hosts(), Locale.FRENCH, List.of(Locale.FRENCH, Locale.ENGLISH),
                "https://alpha.test", SiteStatus.SUSPENDED).withMaintenance(true, "dev is down")
                .withSearchEngines(SearchEngines.HIDDEN).withConsoleUrl("https://admin.alpha.test"));
        content("alpha", "static/new.txt");
        users("alpha", user("dev-admin", true));
        sites.save(sites.find("bravo").orElseThrow().withBaseUrl("https://bravo.test")
                .withConsoleUrl("https://admin.bravo.test"));
        content("bravo", "static/old.txt");
        byte[] archive = backup("alpha");
        Site before = sites.find("bravo").orElseThrow();
        RestoreOptions options = RestoreOptions.fromOtherSite(RestoreOptions.Users.DISABLE, "alpha");

        RestoreReport dry = svc.inspect("bravo", new ByteArrayInputStream(archive), options);
        assertThat(sites.find("bravo").orElseThrow()).as("a dry run changes nothing").isEqualTo(before);
        RestoreReport done = svc.restore("bravo", new ByteArrayInputStream(archive), options);

        sites.evict("bravo");
        Site after = sites.find("bravo").orElseThrow();
        assertThat(after).isEqualTo(before.withConfig("bravo", Locale.FRENCH, List.of(Locale.FRENCH, Locale.ENGLISH)));
        assertThat(layout.siteDir("bravo").resolve("static/new.txt")).exists();
        assertThat(layout.siteDir("bravo").resolve("static/old.txt")).doesNotExist();
        assertThat(usernames("bravo")).containsExactly("dev-admin");
        assertThat(sites.find("alpha").orElseThrow().hosts()).containsExactly("alpha.test");
        for (RestoreReport report : List.of(dry, done)) {
            assertThat(report.routing().hosts()).containsExactly("bravo.test");
            assertThat(report.searchEngines().result()).isEqualTo("visible");
            assertThat(report.users().accounts()).extracting(RestoreReport.Account::enabled).containsOnly(false);
        }
        // The next backup is the site's own again, so an ordinary restore takes it.
        svc.restore("bravo", new ByteArrayInputStream(backup("bravo")), RestoreOptions.site(RestoreOptions.Users.KEEP));
    }

    @Test
    void onlyTheNamedSitesArchiveIsTaken() throws IOException {
        site("charlie", List.of(), SiteStatus.ACTIVE);
        content("bravo", "static/old.txt");
        RestoreOptions fromAlpha = RestoreOptions.fromOtherSite(RestoreOptions.Users.KEEP, "alpha");
        for (String wrong : List.of("charlie", "bravo")) {
            byte[] archive = backup(wrong);
            assertThatThrownBy(() -> svc.inspect("bravo", new ByteArrayInputStream(archive), fromAlpha))
                    .isInstanceOf(SiteMismatchException.class);
            SiteMismatchException refused = (SiteMismatchException) catchIt(
                    () -> svc.restore("bravo", new ByteArrayInputStream(archive), fromAlpha));
            assertThat(refused.archiveSiteId()).isEqualTo(wrong);
            assertThat(refused.targetSiteId()).isEqualTo("alpha");
        }
        assertThat(layout.siteDir("bravo").resolve("static/old.txt")).exists();
        assertThatThrownBy(() -> new RestoreOptions(RestoreOptions.Users.KEEP, RestoreOptions.Routing.ARCHIVE, true,
                RestoreOptions.SearchEnginesChoice.KEEP, null, "alpha")).isInstanceOf(IllegalArgumentException.class);
    }

    // --- users ---

    @Test
    void replaceBringsTheArchivesAccountsAsTheyWere() throws IOException {
        users("alpha", user("old-admin", true));
        byte[] archive = backup("alpha");
        users("alpha", user("new-admin", true));
        RestoreReport report = svc.restore("alpha", new ByteArrayInputStream(archive),
                RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.KEEP));
        assertThat(usernames("alpha")).containsExactly("old-admin");
        assertThat(report.users().mode()).isEqualTo("replace");
        assertThat(report.users().accounts()).containsExactly(new RestoreReport.Account("old-admin", Roles.ADMIN,
                true));
        assertThat(report.toString()).doesNotContain("SECRET", "@example.com");
    }

    @Test
    void anArchivedAccountWithAReservedNameComesBackWithAWarning() throws IOException {
        new YamlStore().write(layout.siteDir("alpha").resolve("users.yml"),
                new mx.quest.runway.security.UserFile(List.of(user("api:7Hq2", true), user("system", true))));
        byte[] archive = backup("alpha");
        users("alpha", user("new-admin", true));
        RestoreOptions options = RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.KEEP);
        for (RestoreReport report : List.of(svc.inspect("alpha", new ByteArrayInputStream(archive), options),
                svc.restore("alpha", new ByteArrayInputStream(archive), options))) {
            for (String name : List.of("api:7Hq2", "system")) {
                assertThat(report.warnings()).anyMatch(w -> w.contains("'" + name + "' has a reserved name")
                        && w.contains("the server itself"));
            }
        }
        assertThat(usernames("alpha")).containsExactlyInAnyOrder("api:7Hq2", "system");
    }

    @Test
    void keepLeavesTheSitesOwnAccountsRolesAndGrants() throws IOException {
        users("alpha", user("old-admin", true));
        Files.writeString(layout.siteDir("alpha").resolve("roles.yml"), "roles: []\n# archived\n");
        byte[] archive = backup("alpha");
        users("alpha", user("new-admin", true));
        Files.writeString(layout.siteDir("alpha").resolve("roles.yml"), "roles: []\n# live\n");
        Files.deleteIfExists(layout.siteDir("alpha").resolve("permissions.yml"));
        RestoreReport report = svc.restore("alpha", new ByteArrayInputStream(archive),
                RestoreOptions.site(RestoreOptions.Users.KEEP));
        assertThat(usernames("alpha")).containsExactly("new-admin");
        assertThat(Files.readString(layout.siteDir("alpha").resolve("roles.yml"))).contains("# live");
        assertThat(report.users().accounts()).extracting(RestoreReport.Account::username).containsExactly(
                "new-admin");
    }

    @Test
    void disableBringsTheArchivesAccountsDisabled() throws IOException {
        users("alpha", user("old-admin", true), user("old-editor", true));
        byte[] archive = backup("alpha");
        RestoreReport report = svc.restore("alpha", new ByteArrayInputStream(archive),
                RestoreOptions.site(RestoreOptions.Users.DISABLE));
        assertThat(new UserStore(new YamlStore()).list(layout.siteDir("alpha").resolve("users.yml")))
                .extracting(User::enabled).containsOnly(false);
        assertThat(report.users().accounts()).extracting(RestoreReport.Account::enabled).containsOnly(false);
    }

    // --- routing and live state ---

    @Test
    void routingIsKeptOrTakenFromTheArchiveLessHostsTakenSince() throws IOException {
        byte[] archive = backup("alpha");   // hosts alpha.test
        sites.save(sites.find("alpha").orElseThrow().withHosts(List.of("now.test")));
        RestoreReport kept = svc.restore("alpha", new ByteArrayInputStream(archive),
                RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.KEEP));
        assertThat(kept.routing().hosts()).containsExactly("now.test");
        assertThat(hosts("alpha")).containsExactly("now.test");

        sites.save(sites.find("bravo").orElseThrow().withHosts(List.of("bravo.test", "alpha.test")));
        RestoreReport archived = svc.restore("alpha", new ByteArrayInputStream(archive),
                RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.ARCHIVE));
        assertThat(archived.routing().released()).containsExactly("alpha.test");
        assertThat(archived.routing().hosts()).isEmpty();
        assertThat(archived.warnings()).anyMatch(w -> w.contains("alpha.test"));
    }

    @Test
    void aSiteManagersRestoreKeepsTheSuspensionAndMaintenanceState() throws IOException {
        byte[] archive = backup("alpha");   // taken while active
        sites.save(sites.find("alpha").orElseThrow().withStatus(SiteStatus.SUSPENDED).withMaintenance(true, "Soon"));
        svc.restore("alpha", new ByteArrayInputStream(archive), RestoreOptions.site(RestoreOptions.Users.REPLACE));
        sites.evict("alpha");
        Site after = sites.find("alpha").orElseThrow();
        assertThat(after.status()).isEqualTo(SiteStatus.SUSPENDED);
        assertThat(after.maintenance()).isTrue();
        assertThat(after.maintenanceMessage()).isEqualTo("Soon");

        svc.restore("alpha", new ByteArrayInputStream(archive),
                RestoreOptions.platform(RestoreOptions.Users.REPLACE, RestoreOptions.Routing.ARCHIVE));
        sites.evict("alpha");
        assertThat(sites.find("alpha").orElseThrow().status()).as("a platform restore takes the archive's state")
                .isEqualTo(SiteStatus.ACTIVE);
    }

    // --- dry run ---

    @Test
    void aDryRunReportsWithoutChangingAnything() throws IOException {
        users("alpha", user("old-admin", true));
        byte[] archive = backup("alpha");
        users("alpha", user("new-admin", true));
        String usersBefore = Files.readString(layout.siteDir("alpha").resolve("users.yml"));
        RestoreReport report = svc.inspect("alpha", new ByteArrayInputStream(archive),
                RestoreOptions.platform(RestoreOptions.Users.DISABLE, RestoreOptions.Routing.ARCHIVE));
        assertThat(report.dryRun()).isTrue();
        assertThat(report.archiveSiteId()).isEqualTo("alpha");
        assertThat(report.users().accounts()).containsExactly(new RestoreReport.Account("old-admin", Roles.ADMIN,
                false));
        assertThat(report.routing().hosts()).containsExactly("alpha.test");
        assertThat(report.entries()).isPositive();
        assertThat(report.totalBytes()).isPositive();
        assertThat(Files.readString(layout.siteDir("alpha").resolve("users.yml"))).isEqualTo(usersBefore);
        assertThat(Files.exists(layout.sites().resolve(".restore-work"))).isFalse();
        assertThat(report.toString()).doesNotContain("SECRET");
    }

    @Test
    void aDryRunRefusesWhatTheRestoreWouldRefuse() {
        assertThatThrownBy(() -> svc.inspect("alpha", new ByteArrayInputStream(new byte[] {1, 2, 3}),
                RestoreOptions.site(RestoreOptions.Users.REPLACE))).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> svc.inspect("ghost", new ByteArrayInputStream(new byte[0]),
                RestoreOptions.site(RestoreOptions.Users.REPLACE))).isInstanceOf(IOException.class);
    }

    // --- what a restore warns about ---

    /** Bringing the accounts of an archive that has none empties the site's: said before and after, never when kept. */
    @Test
    void aRestoreThatLeavesNoAccountsSaysSo() throws IOException {
        users("alpha", user("admin", true));
        ByteArrayOutputStream transfer = new ByteArrayOutputStream();
        svc.backup("alpha", transfer, BackupService.BackupPurpose.TRANSFER);
        assertThat(svc.restore("alpha", new ByteArrayInputStream(transfer.toByteArray()),
                RestoreOptions.site(RestoreOptions.Users.KEEP)).warnings())
                .doesNotContain(BackupService.NO_ACCOUNTS_LEFT);
        assertThat(usernames("alpha")).containsExactly("admin");
        for (RestoreOptions.Users choice : List.of(RestoreOptions.Users.REPLACE, RestoreOptions.Users.DISABLE)) {
            users("alpha", user("admin", true));
            assertThat(svc.inspect("alpha", new ByteArrayInputStream(transfer.toByteArray()),
                    RestoreOptions.site(choice)).warnings()).contains(BackupService.NO_ACCOUNTS_LEFT);
            assertThat(svc.restore("alpha", new ByteArrayInputStream(transfer.toByteArray()),
                    RestoreOptions.site(choice)).warnings()).contains(BackupService.NO_ACCOUNTS_LEFT);
            assertThat(usernames("alpha")).isEmpty();
        }
        assertThat(svc.restore("alpha", new ByteArrayInputStream(transfer.toByteArray()),
                RestoreOptions.site(RestoreOptions.Users.REPLACE)).warnings())
                .as("a site without accounts loses none").doesNotContain(BackupService.NO_ACCOUNTS_LEFT);
    }

    private void secondFactors(String key, User... users) {
        RunwaySecurityProperties security = new RunwaySecurityProperties();
        security.setSecretKey(key);
        AesGcmSecretCipher cipher = new AesGcmSecretCipher(security);
        TwoFactorStore store = new TwoFactorStore(layout, new YamlStore());
        store.list("alpha").forEach(e -> store.update(AccountRef.siteUser("alpha", e.principalId()), old -> null));
        for (User user : users) {
            store.update(AccountRef.siteUser("alpha", user.principalId()), none -> new Enrolment(user.principalId(), key,
                    cipher.encrypt("SECRET"), List.of(), 1, 1, 0, 0, List.of()));
        }
        svc.useSecretCipher(cipher);
    }

    private List<String> secondFactors() {
        return new TwoFactorStore(layout, new YamlStore()).list("alpha").stream().map(Enrolment::principalId).toList();
    }

    /** Second factors go with the accounts, never into a transfer copy, and a weaker sign-in is said by the dry run too. */
    @Test
    void secondFactorsTravelWithTheAccountsAndALossIsSaid() throws IOException {
        User admin = user("admin", true);
        User other = user("other", true);
        users("alpha", admin, other);
        byte[] before = backup("alpha");
        secondFactors("key one", admin);
        Path settings = layout.siteDir("alpha").resolve("sign-in.yml");
        Files.writeString(settings, "twoFactorRequired: true\n");
        byte[] with = backup("alpha");

        restoreSaying(with, RestoreOptions.Users.REPLACE);
        assertThat(secondFactors()).containsExactly(admin.principalId());
        restoreSaying(before, RestoreOptions.Users.KEEP);
        assertThat(secondFactors()).containsExactly(admin.principalId());
        assertThat(settings).exists();
        restoreSaying(before, RestoreOptions.Users.REPLACE, BackupService.TWO_FACTOR_LOST,
                BackupService.TWO_FACTOR_NOT_REQUIRED);
        assertThat(secondFactors()).isEmpty();
        assertThat(settings).doesNotExist();

        secondFactors("key two", admin);
        restoreSaying(with, RestoreOptions.Users.REPLACE, BackupService.TWO_FACTOR_OLDER,
                BackupService.TWO_FACTOR_UNREADABLE);
        assertThat(secondFactors()).containsExactly(admin.principalId());

        for (RestoreOptions.Users choice : List.of(RestoreOptions.Users.REPLACE, RestoreOptions.Users.NONE)) {
            var created = svc.createFromBackup("copy-" + choice.name().toLowerCase(Locale.ROOT), "Copy", List.of(),
                    new ByteArrayInputStream(with), choice, RestoreOptions.SearchEnginesChoice.FROM_BACKUP);
            assertThat(created.warnings().contains(BackupService.TWO_FACTOR_UNREADABLE)).as("a site made from it, %s", choice)
                    .isEqualTo(choice == RestoreOptions.Users.REPLACE);
        }

        TwoFactorStore store = new TwoFactorStore(layout, new YamlStore());
        AccountRef account = AccountRef.siteUser("alpha", admin.principalId());
        store.update(account, e -> new Enrolment(e.principalId(), e.id(), e.secret(), List.of("old"), 1, 1, 0, 0, List.of()));
        byte[] oldCodes = backup("alpha");
        restoreSaying(oldCodes, RestoreOptions.Users.REPLACE, BackupService.TWO_FACTOR_UNREADABLE);
        store.update(account, e -> new Enrolment(e.principalId(), e.id(), e.secret(), List.of("new"), 1, 1, 0, 0, List.of()));
        restoreSaying(oldCodes, RestoreOptions.Users.REPLACE, BackupService.TWO_FACTOR_OLDER,
                BackupService.TWO_FACTOR_UNREADABLE);
        Path file = layout.siteDir("alpha").resolve(TwoFactorStore.FILE);
        String good = Files.readString(file);
        Files.writeString(file, "accounts:\n");
        byte[] damaged = backup("alpha");
        Files.writeString(file, good);
        restoreSaying(damaged, RestoreOptions.Users.REPLACE, BackupService.TWO_FACTOR_LOST, BackupService.TWO_FACTOR_DAMAGED);
        restoreSaying(oldCodes, RestoreOptions.Users.REPLACE, BackupService.TWO_FACTOR_UNREADABLE);

        ByteArrayOutputStream transfer = new ByteArrayOutputStream();
        svc.backup("alpha", transfer, BackupService.BackupPurpose.TRANSFER);
        try (var zip = new java.util.zip.ZipInputStream(new ByteArrayInputStream(transfer.toByteArray()))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                assertThat(entry.getName()).doesNotContain("two-factor");
            }
        }
    }

    /** Whose account is whose at a sign-in provider belongs to the accounts: it comes with them, or stays with them. */
    @Test
    void providerLinksTravelWithTheAccountsAndNeverInATransfer() throws IOException {
        Path file = layout.siteDir("alpha").resolve("sso-links.yml");
        Files.writeString(file, "links: []\n# archived\n");
        byte[] archive = backup("alpha");
        Files.writeString(file, "links: []\n# mine\n");
        svc.restore("alpha", new ByteArrayInputStream(archive), RestoreOptions.site(RestoreOptions.Users.KEEP));
        assertThat(file).content().contains("mine");
        svc.restore("alpha", new ByteArrayInputStream(archive), RestoreOptions.platform(RestoreOptions.Users.REPLACE,
                RestoreOptions.Routing.KEEP));
        assertThat(file).content().contains("archived");
        ByteArrayOutputStream transfer = new ByteArrayOutputStream();
        svc.backup("alpha", transfer, BackupService.BackupPurpose.TRANSFER);
        try (var zip = new java.util.zip.ZipInputStream(new ByteArrayInputStream(transfer.toByteArray()))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                assertThat(entry.getName()).doesNotContain("sso-links");
            }
        }
    }

    private void restoreSaying(byte[] archive, RestoreOptions.Users users, String... expected) throws IOException {
        List<String> all = List.of(BackupService.TWO_FACTOR_LOST, BackupService.TWO_FACTOR_OLDER, BackupService.TWO_FACTOR_DAMAGED, BackupService.TWO_FACTOR_UNREADABLE,
                BackupService.TWO_FACTOR_NOT_REQUIRED);
        assertThat(svc.inspect("alpha", new ByteArrayInputStream(archive), RestoreOptions.site(users)).warnings())
                .as("dry run").filteredOn(all::contains).containsExactly(expected);
        assertThat(svc.restore("alpha", new ByteArrayInputStream(archive), RestoreOptions.site(users)).warnings())
                .filteredOn(all::contains).containsExactly(expected);
    }

    /** The strict policy follows the archive, and a change of it is said, by the dry run too. */
    @Test
    void aChangeOfTheStrictPolicyIsSaid() throws IOException {
        Path csp = layout.siteDir("alpha").resolve("csp.yml");
        Files.writeString(csp, "strict: true\n");
        byte[] strict = backup("alpha");
        Files.delete(csp);
        byte[] plain = backup("alpha");
        assertStrictWarning(plain, null);
        assertStrictWarning(strict, BackupService.STRICT_POLICY_ON);
        assertStrictWarning(strict, null);
        // As the pages read it: an unknown word, or a line of a broken file, still asks for the strict policy.
        Files.writeString(csp, "hosts: [\nstrict: yes\n");
        assertStrictWarning(strict, null);
        Files.writeString(csp, "\ufeffstrict: true\nhosts: [\n");
        assertStrictWarning(strict, null);
        assertStrictWarning(plain, BackupService.STRICT_POLICY_OFF);
        assertThat(csp).doesNotExist();
    }

    private void assertStrictWarning(byte[] archive, String expected) throws IOException {
        RestoreOptions options = RestoreOptions.site(RestoreOptions.Users.KEEP);
        for (RestoreReport report : List.of(svc.inspect("alpha", new ByteArrayInputStream(archive), options),
                svc.restore("alpha", new ByteArrayInputStream(archive), options))) {
            assertThat(report.warnings().stream().filter(w -> w.contains("strict policy")).toList())
                    .isEqualTo(expected == null ? List.of() : List.of(expected));
        }
    }

    // --- create from a backup ---

    @Test
    void createFromABackupBringsTheAccountsReplacedDisabledOrNone() throws IOException {
        users("alpha", user("old-admin", true));
        byte[] archive = backup("alpha");
        svc.createFromBackup("copy-none", "Copy", List.of("none.test"), new ByteArrayInputStream(archive),
                RestoreOptions.Users.NONE);
        assertThat(Files.exists(layout.siteDir("copy-none").resolve("users.yml"))).isFalse();
        RestoreReport disabled = svc.createFromBackup("copy-off", "Copy", List.of("off.test"),
                new ByteArrayInputStream(archive), RestoreOptions.Users.DISABLE);
        assertThat(disabled.users().accounts()).extracting(RestoreReport.Account::enabled).containsOnly(false);
        assertThat(disabled.routing().hosts()).containsExactly("off.test");
        assertThatThrownBy(() -> svc.createFromBackup("copy-keep", "Copy", List.of(),
                new ByteArrayInputStream(archive), RestoreOptions.Users.KEEP))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(sites.exists("copy-keep")).isFalse();

        RestoreReport dry = svc.inspectCreate("copy-dry", List.of("dry.test"), new ByteArrayInputStream(archive),
                RestoreOptions.Users.REPLACE);
        assertThat(dry.siteId()).isEqualTo("copy-dry");
        assertThat(dry.users().accounts()).extracting(RestoreReport.Account::username).containsExactly("old-admin");
        assertThat(sites.exists("copy-dry")).isFalse();
        assertThatThrownBy(() -> svc.inspectCreate("alpha", List.of(), new ByteArrayInputStream(archive),
                RestoreOptions.Users.REPLACE)).isInstanceOf(IllegalStateException.class);
    }

    // --- helpers ---

    private void content(String siteId, String file) throws IOException {
        Path path = layout.siteDir(siteId).resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, siteId);
    }

    private void site(String id, List<String> hosts, SiteStatus status) {
        sites.save(new Site(id, id, hosts, Locale.ENGLISH, List.of(Locale.ENGLISH), null, status));
    }

    private static User user(String username, boolean enabled) {
        return new User(username.replace(':', '_') + "-id", username, HASH, username, username + "@example.com", enabled, false,
                Realm.TENANT, Set.of(Roles.ADMIN), List.of());
    }

    private void users(String siteId, User... users) throws IOException {
        Path file = layout.siteDir(siteId).resolve("users.yml");
        Files.deleteIfExists(file);
        UserStore store = new UserStore(new YamlStore());
        for (User user : users) {
            store.save(file, user);
        }
    }

    private List<String> usernames(String siteId) {
        return new UserStore(new YamlStore()).list(layout.siteDir(siteId).resolve("users.yml")).stream()
                .map(User::username).toList();
    }

    private List<String> hosts(String siteId) {
        sites.evict(siteId);
        return sites.find(siteId).orElseThrow().hosts();
    }

    private byte[] backup(String siteId) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        svc.backup(siteId, out);
        return out.toByteArray();
    }

    private interface Call {
        void run() throws Exception;
    }

    private static Exception catchIt(Call call) {
        try {
            call.run();
        } catch (Exception e) {
            return e;
        }
        throw new AssertionError("expected a refusal");
    }
}
