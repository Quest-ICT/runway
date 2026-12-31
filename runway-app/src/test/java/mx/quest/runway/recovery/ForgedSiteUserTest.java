package mx.quest.runway.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import mx.quest.runway.console.OperatorMessageSource;
import mx.quest.runway.mail.PlatformMailer;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.RunwaySecurityProperties;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.crypto.password.NoOpPasswordEncoder;

/**
 * An administrator of one site restores a backup of it that they wrote: one of its users has the principal id of a
 * superadmin who manages other sites as well. Over the real stores.
 */
@SuppressWarnings("deprecation") // the encoder shows in clear whose password was set
class ForgedSiteUserTest {

    @TempDir
    Path external;

    @Test
    void aSitesResetLinkNeverSetsASuperadminsPassword() throws Exception {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        Path siteUsersFile = layout.siteDir("bravo").resolve("users.yml");
        Files.createDirectories(siteUsersFile.getParent());
        UserStore users = new UserStore(new YamlStore());
        users.save(external.resolve("site-users.yml"), new User("sam-id", "sam", "sams-password", "Sam", "sam@example.com",
                true, true, Realm.TENANT, Set.of("SUPERADMIN"), List.of("alpha", "bravo")));
        users.save(siteUsersFile, new User("sam-id", "mallory2", "x", "M", "mallory@example.com", true, false,
                Realm.TENANT, Set.of("OPERATOR"), List.of()));
        users.save(siteUsersFile, new User("ed-id", "ed", "eds-password", "Ed", "ed@example.com", true, false,
                Realm.TENANT, Set.of("OPERATOR"), List.of()));

        AtomicReference<String> mailedLink = new AtomicReference<>();
        PlatformMailer mailer = mock(PlatformMailer.class);
        when(mailer.isConfigured()).thenReturn(true);
        OperatorMessageSource messages = mock(OperatorMessageSource.class);
        when(messages.getMessage(anyString(), any(), anyString(), any(Locale.class))).thenAnswer(i -> i.getArgument(2));
        SiteUserStore siteUsers = new SiteUserStore(layout, users);
        PasswordRecoveryService recovery = new PasswordRecoveryService(
                new AppUserStore(layout, users, new RunwaySecurityProperties()), siteUsers,
                new TenantMasterStore(layout, users), new RecoveryTokenStore(layout, new YamlStore()), mailer,
                NoOpPasswordEncoder.getInstance(), messages);

        recovery.requestTenant("bravo", "mallory@example.com", "Bravo", token -> link(mailedLink, token), Locale.ENGLISH);
        assertThat(mailedLink.get()).as("a record with a superadmin's id is nobody's").isNull();
        users.delete(siteUsersFile, "sam-id");
        assertThat(sam(users)).isEqualTo("sams-password");

        // The real links go on working, each for its own account.
        recovery.requestTenant("bravo", "sam@example.com", "Bravo", token -> link(mailedLink, token), Locale.ENGLISH);
        recovery.resetTenant(mailedLink.get(), "bravo", "sams-new-one");
        assertThat(sam(users)).isEqualTo("sams-new-one");
        recovery.requestTenant("bravo", "ed@example.com", "Bravo", token -> link(mailedLink, token), Locale.ENGLISH);
        recovery.resetTenant(mailedLink.get(), "bravo", "eds-new-one");
        assertThat(siteUsers.findByPrincipalId("bravo", "ed-id").orElseThrow().passwordHash()).isEqualTo("eds-new-one");
    }

    /** A link says which kind of account it is for: a site user's never reaches a superadmin made later under the same id. */
    @Test
    void aLinkIsForTheKindOfAccountItWasMadeFor() throws Exception {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        UserStore users = new UserStore(new YamlStore());
        users.save(external.resolve("site-users.yml"), new User("sam-id", "sam", "sams-password", "Sam", "", true, true,
                Realm.TENANT, Set.of("SUPERADMIN"), List.of("bravo")));
        RecoveryTokenStore tokens = new RecoveryTokenStore(layout, new YamlStore());
        PasswordRecoveryService recovery = new PasswordRecoveryService(
                new AppUserStore(layout, users, new RunwaySecurityProperties()), new SiteUserStore(layout, users),
                new TenantMasterStore(layout, users), tokens, mock(PlatformMailer.class), NoOpPasswordEncoder.getInstance(),
                mock(OperatorMessageSource.class));
        String forSiteUser = tokens.issue(Realm.TENANT, "bravo", "sam-id", "x", false, java.time.Duration.ofHours(1),
                System.currentTimeMillis());
        assertThat(recovery.resetTenant(forSiteUser, "bravo", "other"))
                .isEqualTo(PasswordRecoveryService.ResetOutcome.ACCOUNT_UNAVAILABLE);
        assertThat(sam(users)).isEqualTo("sams-password");
    }

    private String sam(UserStore users) {
        return users.findByPrincipalId(external.resolve("site-users.yml"), "sam-id").orElseThrow().passwordHash();
    }

    private static String link(AtomicReference<String> mailed, String token) {
        mailed.set(token);
        return "https://bravo.example/reset?token=" + token;
    }
}
