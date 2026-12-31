package mx.quest.runway.backup;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import mx.quest.runway.backup.RestoreOptions.Routing;
import mx.quest.runway.backup.RestoreOptions.Users;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserFile;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoLinkStore.Link;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.ClusterGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * Who can sign in after a restore: the links to sign-in providers it takes from an archive that a site administrator may have
 * written, the accounts it leaves without a way in, and the users no site may have. Each said by the dry run too.
 */
class BackupRestoreLinksTest {

    private static final String ISSUER = "https://idp.example";
    private static final List<String> SAID = List.of(BackupService.LINKS_LEFT_OUT, BackupService.LINKS_BROUGHT,
            BackupService.LINKS_DAMAGED, BackupService.LINKS_LOST, BackupService.LINK_AGAIN, BackupService.NO_WAY_IN,
            BackupService.SUPERADMINS_LEFT_OUT, BackupService.SUPERADMINS_UNCHECKED, BackupService.NO_ACCOUNTS_LEFT);
    private static final SsoSettings.Creation RULE = new SsoSettings.Creation("groups", "web-team", Roles.ADMIN);
    private static final User ANA = user("ana", "$hash");
    private static final User BEN = user("ben", "$hash");
    /** Made by a provider's rule: no password. */
    private static final User MALLORY = user("mallory", "");

    @TempDir
    Path external;
    private final YamlStore yaml = new YamlStore();
    private StorageLayout layout;
    private SsoSettingsStore providers;
    private BackupService svc;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        props.setBackups(external.resolve("backups"));
        layout = StorageLayout.from(props);
        SiteStore sites = new SiteStore(layout, yaml);
        sites.save(new Site("shop", "Shop", List.of("shop.test"), Locale.ENGLISH, List.of(Locale.ENGLISH), null,
                SiteStatus.ACTIVE));
        svc = new BackupService(layout, sites, new BackupParticipantRegistry(List.of()), event -> { });
        providers = new SsoSettingsStore(layout, yaml,
                new StaticListableBeanFactory().getBeanProvider(ClusterGuard.class));
        svc.useProviders(providers);
    }

    // --- what a site's administrator can bring in ---

    /** The rule must go on being asked: an archive with the mark taken off does not take it off here. */
    @Test
    void aSitesRestoreDoesNotExemptAnAccountFromTheRule() {
        provider(true, RULE);
        users(MALLORY);
        links(link("l1", "mallory", "m-subject", true));
        byte[] forged = archiveWith(List.of(MALLORY), link("l1", "mallory", "m-subject", false));

        restoreSaying(forged, RestoreOptions.site(Users.REPLACE), BackupService.LINKS_LEFT_OUT,
                BackupService.LINKS_LOST, BackupService.NO_WAY_IN);
        assertThat(links()).isEmpty();
        assertThat(file()).doesNotExist();
    }

    @Test
    void aSitesRestoreKeepsOnlyTheLinksTheSiteHas() {
        provider(false, null);
        users(ANA, BEN);
        Link anas = link("live-id", "ana", "a-subject", false);
        links(anas, link("l2", "ben", "b-subject", false));
        byte[] archive = archiveWith(List.of(ANA, BEN, MALLORY), link("old-id", "ana", "a-subject", false),
                link("l3", "ben", "somebody-else", false), link("l4", "mallory", "any-account", false));

        for (Users choice : List.of(Users.REPLACE, Users.DISABLE)) {
            users(ANA, BEN);
            links(anas, link("l2", "ben", "b-subject", false));
            restoreSaying(archive, RestoreOptions.site(choice), BackupService.LINKS_LEFT_OUT, BackupService.LINKS_LOST,
                    BackupService.LINK_AGAIN, BackupService.NO_WAY_IN);
            assertThat(links()).as("the site's own record of the one both have").containsExactly(anas);
        }
    }

    /** An account that is somebody else's here now, or a second issuer, is not the same link. */
    @Test
    void theSameLinkIsTheSamePersonAndTheSameAccount() {
        provider(false, null);
        users(ANA, BEN);
        links(link("l1", "ana", "a-subject", false));
        for (Link other : List.of(link("l1", "ben", "a-subject", false), new Link("l1", "https://evil.example", "a-subject",
                Realm.TENANT, "ana", false, 1, ""))) {
            links(link("l1", "ana", "a-subject", false));
            restoreSaying(archiveWith(List.of(ANA, BEN), other), RestoreOptions.site(Users.REPLACE),
                    BackupService.LINKS_LEFT_OUT, BackupService.LINKS_LOST, BackupService.LINK_AGAIN);
            assertThat(links()).isEmpty();
        }
    }

    @Test
    void aSitesRestoreOfADamagedFileTakesNothingFromIt() throws IOException {
        users(ANA);
        write(file(), "links: [{");
        byte[] archive = archive();
        links(link("l1", "ana", "a-subject", false));
        restoreSaying(archive, RestoreOptions.site(Users.REPLACE), BackupService.LINKS_LEFT_OUT, BackupService.LINKS_LOST);
        assertThat(file()).doesNotExist();

        links();
        byte[] good = archiveWith(List.of(ANA), link("l1", "ana", "a-subject", false));
        write(file(), "links: [{");
        restoreSaying(good, RestoreOptions.site(Users.REPLACE), BackupService.LINKS_LEFT_OUT);
        assertThat(file()).as("nothing here says whose the archive's link is").doesNotExist();
    }

    // --- the platform's restore ---

    @Test
    void thePlatformsRestoreTakesTheLinksAndSaysSo() {
        provider(false, null);
        users(ANA);
        links();
        Link removed = link("l1", "ana", "a-subject", false);
        byte[] archive = archiveWith(List.of(ANA), removed);
        restoreSaying(archive, RestoreOptions.platform(Users.REPLACE, Routing.KEEP), BackupService.LINKS_BROUGHT);
        assertThat(links()).containsExactly(removed);
        restoreSaying(archive, RestoreOptions.platform(Users.REPLACE, Routing.KEEP));
        links(link("l1", "ana", "a-subject", true));
        restoreSaying(archive, RestoreOptions.platform(Users.REPLACE, Routing.KEEP), BackupService.LINKS_BROUGHT);
        restoreSaying(archiveWith(List.of(ANA), link("l9", "deleted", "d-subject", false)),
                RestoreOptions.platform(Users.REPLACE, Routing.KEEP), BackupService.LINKS_LOST, BackupService.LINK_AGAIN);
    }

    @Test
    void aDamagedFileOfLinksIsSaid() throws IOException {
        users(ANA);
        for (String damaged : List.of("links: [{", "", "links:\n", "links:\n- id: \"x\"\n")) {
            write(file(), damaged);
            byte[] archive = archive();
            Files.delete(file());
            restoreSaying(archive, RestoreOptions.platform(Users.REPLACE, Routing.KEEP), BackupService.LINKS_DAMAGED);
            Files.delete(file());
            restoreSaying(archive, RestoreOptions.platform(Users.KEEP, Routing.KEEP));
            createSaying(archive, Users.REPLACE, BackupService.LINKS_DAMAGED);
            createSaying(archive, Users.NONE);
        }
    }

    // --- people who cannot get in ---

    /** A backup from before the links, on a site that refuses passwords: nobody would get in, the restorer included. */
    @Test
    void whoeverLosesTheOnlyWayInIsSaid() {
        provider(true, null);
        users(ANA, BEN);
        links();
        byte[] old = archive();
        links(link("l1", "ana", "a-subject", false), link("l2", "ben", "b-subject", false));
        byte[] with = archive();
        restoreSaying(with, RestoreOptions.site(Users.REPLACE));
        restoreSaying(old, RestoreOptions.site(Users.KEEP));
        assertThat(links()).hasSize(2);
        restoreSaying(old, RestoreOptions.site(Users.REPLACE), BackupService.LINKS_LOST, BackupService.NO_WAY_IN);

        provider(false, null);
        links(link("l1", "ana", "a-subject", false));
        restoreSaying(old, RestoreOptions.site(Users.REPLACE), BackupService.LINKS_LOST, BackupService.LINK_AGAIN);
        restoreSaying(old, RestoreOptions.site(Users.REPLACE));
    }

    /** An account made by a rule has no password: it needs its provider, and the rule, set up for the site it comes to. */
    @Test
    void accountsWithoutAPasswordNeedTheirProviderHere() {
        provider(false, RULE);
        users(ANA, MALLORY);
        links(link("l1", "mallory", "m-subject", true));
        byte[] archive = archive();
        RestoreOptions replace = RestoreOptions.platform(Users.REPLACE, Routing.KEEP);
        restoreSaying(archive, replace);
        provider(false, null);
        restoreSaying(archive, replace); // she had no way in before the restore either
        users(ANA);
        restoreSaying(archive, replace, BackupService.NO_WAY_IN);
        providers.change(now -> SsoSettings.NONE);
        users(ANA);
        restoreSaying(archive, replace, BackupService.NO_WAY_IN);

        provider(false, RULE);
        createSaying(archive, Users.REPLACE, BackupService.NO_WAY_IN);
        createSaying(archive, Users.DISABLE, BackupService.NO_WAY_IN);
        createSaying(archive, Users.NONE);
        users(ANA);
        createSaying(archive(), Users.REPLACE);
    }

    /** Signing in with the password to link again is advice only for whoever has one, where it is taken. */
    @Test
    void linkingAgainIsAdvisedOnlyWhereItCanBeDone() {
        RestoreOptions replace = RestoreOptions.platform(Users.REPLACE, Routing.KEEP);
        users(MALLORY);
        byte[] withoutLinks = archive();
        provider(false, null);
        links(link("l1", "mallory", "m-subject", false));
        restoreSaying(withoutLinks, replace, BackupService.LINKS_LOST, BackupService.NO_WAY_IN);

        users(ANA);
        withoutLinks = archiveWith(List.of(ANA));
        links(link("l1", "ana", "a-subject", false));
        providers.change(now -> SsoSettings.NONE); // no button to link it with
        restoreSaying(withoutLinks, replace, BackupService.LINKS_LOST);
    }

    /** A warning about somebody who could not enter before either, or is not to enter, would hide the one that matters. */
    @Test
    void onlyWhoeverStopsGettingInIsSaid() {
        provider(true, null);
        User suspended = BEN.withEnabled(false);
        users(ANA, suspended);
        links(link("l1", "ana", "a-subject", false));
        byte[] archive = archive();
        for (Users choice : List.of(Users.REPLACE, Users.DISABLE)) {
            users(ANA);
            restoreSaying(archive, RestoreOptions.site(choice));
            links(link("l1", "ana", "a-subject", false));
        }
        createSaying(archiveWith(List.of(ANA, MALLORY.withEnabled(false))), Users.REPLACE);
        createSaying(archiveWith(List.of(ANA, MALLORY.withEnabled(false))), Users.DISABLE);

        // Ben is enabled and never was linked: he has no way in before the restore, nor after it.
        users(ANA, BEN);
        restoreSaying(archive(), RestoreOptions.site(Users.REPLACE));
        restoreSaying(archive(), RestoreOptions.site(Users.DISABLE));
        // With disable everybody arrives suspended: whoever the archive has enabled still counts.
        users(ANA, BEN);
        restoreSaying(archiveWith(List.of(ANA, BEN)), RestoreOptions.site(Users.DISABLE), BackupService.LINKS_LOST, BackupService.NO_WAY_IN);
    }

    /** Nobody can tell whom a damaged file of links let in, so nothing is taken to have been so before. */
    @Test
    void aDamagedFileOfLinksHereDoesNotSilenceTheWarning() throws IOException {
        provider(true, null);
        users(ANA);
        byte[] old = archive();
        write(file(), "links: [{");
        restoreSaying(old, RestoreOptions.site(Users.REPLACE), BackupService.NO_WAY_IN);
    }

    // --- users no site may have ---

    /** The superadmins' file has nothing to do with the site's content: damaged, it is said, and the restore goes on. */
    @Test
    void aDamagedFileOfSuperadminsStopsNoRestore() throws IOException {
        users(ANA);
        byte[] archive = archive();
        write(external.resolve("site-users.yml"), "users: [{");
        for (Users choice : List.of(Users.REPLACE, Users.DISABLE, Users.KEEP)) {
            for (RestoreReport report : restoreSaying(archive, RestoreOptions.site(choice),
                    BackupService.SUPERADMINS_UNCHECKED)) {
                assertThat(report.users().accounts()).extracting(RestoreReport.Account::username).containsExactly("ana");
            }
        }
        createSaying(archive, Users.REPLACE, BackupService.SUPERADMINS_UNCHECKED);
        createSaying(archive, Users.NONE);
        assertThat(external.resolve("site-users.yml")).hasContent("users: [{");
    }

    @Test
    void aSuperadminsIdIsLeftOutOfTheSitesUsers() throws IOException {
        yaml.write(external.resolve("site-users.yml"), new UserFile(List.of(new User("sam-id", "sam", "$hash", "Sam", "",
                true, true, Realm.TENANT, Set.of(Roles.SUPERADMIN), List.of("*")))));
        User forged = new User("sam-id", "mallory2", "$hash", "M", "", true, false, Realm.TENANT, Set.of(Roles.ADMIN),
                List.of());
        users(ANA, forged);
        byte[] archive = archive();
        for (Users choice : List.of(Users.REPLACE, Users.DISABLE)) {
            users(ANA);
            for (RestoreReport report : restoreSaying(archive, RestoreOptions.site(choice),
                    BackupService.SUPERADMINS_LEFT_OUT)) {
                assertThat(report.users().accounts()).extracting(RestoreReport.Account::username).containsExactly("ana");
            }
            assertThat(yaml.read(layout.siteDir("shop").resolve("users.yml"), UserFile.class).orElseThrow().users())
                    .extracting(User::username).containsExactly("ana");
        }
        createSaying(archive, Users.REPLACE, BackupService.SUPERADMINS_LEFT_OUT);

        users(forged);
        byte[] only = archive();
        users(ANA);
        restoreSaying(only, RestoreOptions.site(Users.REPLACE), BackupService.SUPERADMINS_LEFT_OUT,
                BackupService.NO_ACCOUNTS_LEFT);
    }

    // --- helpers ---

    private static User user(String name, String hash) {
        return new User(name, name, hash, name, "", true, false, Realm.TENANT, Set.of(Roles.ADMIN), List.of());
    }

    private static Link link(String id, String account, String subject, boolean created) {
        return new Link(id, ISSUER, subject, Realm.TENANT, account, created, 1, "");
    }

    private void provider(boolean required, SsoSettings.Creation rule) {
        providers.change(now -> new SsoSettings(List.of(new SsoSettings.Provider("idp", "IdP", ISSUER, "client", "ENC(x)",
                true, false, List.of(new SsoSettings.Use("shop", true, required, rule, false))))));
    }

    private Path file() {
        return layout.siteDir("shop").resolve(SsoLinkStore.FILE);
    }

    private static void write(Path file, String content) throws IOException {
        Files.writeString(file, content);
    }

    private void users(User... users) {
        save("users.yml", new UserFile(List.of(users)));
    }

    private void links(Link... links) {
        save(SsoLinkStore.FILE, new SsoLinkStore.Links(List.of(links)));
    }

    private void save(String name, Object content) {
        try {
            yaml.write(layout.siteDir("shop").resolve(name), content);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private List<Link> links() {
        try {
            return yaml.read(file(), SsoLinkStore.Links.class).map(SsoLinkStore.Links::links).orElse(List.of());
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private byte[] archive() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            svc.backup("shop", out);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
        return out.toByteArray();
    }

    /** An archive of the site with other accounts and links than it has, as somebody could write it. */
    private byte[] archiveWith(List<User> users, Link... links) {
        try {
            byte[] ownUsers = Files.readAllBytes(layout.siteDir("shop").resolve("users.yml"));
            byte[] ownLinks = Files.exists(file()) ? Files.readAllBytes(file()) : null;
            users(users.toArray(User[]::new));
            links(links);
            byte[] archive = archive();
            Files.write(layout.siteDir("shop").resolve("users.yml"), ownUsers);
            if (ownLinks == null) {
                Files.delete(file());
            } else {
                Files.write(file(), ownLinks);
            }
            return archive;
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    /** The dry run and the restore, both saying exactly {@code expected} of what this class is about. */
    private List<RestoreReport> restoreSaying(byte[] archive, RestoreOptions options, String... expected) {
        try {
            RestoreReport dry = svc.inspect("shop", new ByteArrayInputStream(archive), options);
            RestoreReport done = svc.restore("shop", new ByteArrayInputStream(archive), options);
            for (RestoreReport report : List.of(dry, done)) {
                assertThat(report.warnings()).filteredOn(SAID::contains).as("dry run: %s", report.dryRun())
                        .containsExactlyInAnyOrder(expected);
            }
            assertThat(done.warnings()).containsExactlyElementsOf(dry.warnings());
            return List.of(dry, done);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private void createSaying(byte[] archive, Users choice, String... expected) {
        try {
            String id = "copy-" + System.nanoTime();
            RestoreReport dry = svc.inspectCreate(id, List.of(), new ByteArrayInputStream(archive), choice);
            RestoreReport done = svc.createFromBackup(id, "Copy", List.of(), new ByteArrayInputStream(archive), choice);
            for (RestoreReport report : Arrays.asList(dry, done)) {
                assertThat(report.warnings()).filteredOn(SAID::contains).as("dry run: %s", report.dryRun())
                        .containsExactlyInAnyOrder(expected);
            }
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }
}
