package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.AuthorizationAdminService;
import mx.quest.runway.authz.RoleStore;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.sites.SiteSuperadminOperations;
import mx.quest.runway.ops.users.AppUserOperations;
import mx.quest.runway.ops.users.PlatformUserAuthorityRules;
import mx.quest.runway.ops.users.SiteUserAuthorityRules;
import mx.quest.runway.ops.users.SiteUserOperations;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.PermissiveLoginAttemptGate;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

/**
 * A change of a user works on the record as it is when it is written. Hashing a password takes long, so another change
 * made meanwhile is the likely case: here the encoder makes it, at that exact moment. A suspension made meanwhile
 * stands, a deleted user does not come back, and other fields changed meanwhile are kept.
 */
@SpringBootTest
class UserChangeRaceTest {

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-user-race");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        new SiteStore(StorageLayout.from(props), new YamlStore()).save(new Site("acme", "Acme", List.of("acme.test"),
                Locale.ENGLISH, List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        new UserStore(new YamlStore()).save(external.resolve("app-users.yml"), new User("app-master", "root",
                PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Secret-Pass-7"), "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private OperationGuard guard;
    @Autowired
    private PlatformUserAuthorityRules platformRules;
    @Autowired
    private SiteUserAuthorityRules siteRules;
    @Autowired
    private AppUserStore appUsers;
    @Autowired
    private SiteUserStore siteUsers;
    @Autowired
    private TenantMasterStore masters;
    @Autowired
    private RoleStore roles;
    @Autowired
    private AuthorizationAdminService admin;
    @Autowired
    private AppActivityLog activity;
    @Autowired
    private SiteLogService siteLog;
    @Autowired
    private SiteSuperadminOperations superadmins;

    private Caller root;
    private Caller siteAdmin;

    @BeforeEach
    void users() {
        root = Caller.person(new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow()), null);
        appUsers.save(user("op", Realm.APPLICATION, Roles.SYSTEM_OPERATOR));
        siteUsers.save("acme", user("ed", Realm.TENANT, Roles.OPERATOR));
        User boss = user("boss", Realm.TENANT, Roles.ADMIN);
        siteUsers.save("acme", boss);
        siteAdmin = Caller.person(new RunwayUserDetails(boss), "acme");
        masters.save(new User("sup", "sup", "old-hash", "sup", "sup@example.test", true, true, Realm.TENANT,
                Set.of(Roles.SUPERADMIN), List.of("acme")));
    }

    private static User user(String id, Realm realm, String role) {
        return new User(id, id, "old-hash", id, id + "@example.test", true, false, realm, Set.of(role), List.of());
    }

    /** An encoder that makes another change at the moment it hashes, and accepts any current password. */
    private static PasswordEncoder during(Runnable otherChange) {
        return new PasswordEncoder() {
            @Override
            public String encode(CharSequence raw) {
                otherChange.run();
                return "hash-of-" + raw;
            }

            @Override
            public boolean matches(CharSequence raw, String encoded) {
                return true;
            }
        };
    }

    private AppUserOperations platform(Runnable otherChange) {
        return new AppUserOperations(guard, platformRules, appUsers, roles, admin, during(otherChange), activity,
                org.mockito.Mockito.mock(mx.quest.runway.ops.users.SecondFactors.class), org.mockito.Mockito.mock(mx.quest.runway.ops.users.ProviderLinks.class));
    }

    private SiteUserOperations site(Runnable otherChange) {
        return new SiteUserOperations(guard, siteRules, siteUsers, masters, roles, admin, during(otherChange), siteLog,
                org.mockito.Mockito.mock(mx.quest.runway.ops.users.SecondFactors.class), org.mockito.Mockito.mock(mx.quest.runway.ops.users.ProviderLinks.class));
    }

    @Test
    void aPasswordResetNeitherResumesNorBringsBackAPlatformUser() {
        platform(() -> appUsers.update("op", user -> user.withEnabled(false)))
                .resetPassword(root, "op", "new", Mode.APPLY);
        User stored = appUsers.findByPrincipalId("op").orElseThrow();
        assertThat(stored.enabled()).as("the suspension stands").isFalse();
        assertThat(stored.passwordHash()).isEqualTo("hash-of-new");

        assertThatThrownBy(() -> platform(() -> appUsers.delete("op")).resetPassword(root, "op", "again", Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "user.not-found");
        assertThat(appUsers.findByPrincipalId("op")).as("a deleted user stays deleted").isEmpty();
    }

    @Test
    void aPasswordResetNeitherResumesNorBringsBackASiteUser() {
        site(() -> siteUsers.update("acme", "ed", user -> user.withEnabled(false)))
                .resetPassword(siteAdmin, "acme", "ed", "new", Mode.APPLY);
        assertThat(siteUsers.findByPrincipalId("acme", "ed").orElseThrow().enabled()).isFalse();

        assertThatThrownBy(() -> site(() -> siteUsers.delete("acme", "ed"))
                .resetPassword(siteAdmin, "acme", "ed", "again", Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "user.not-found");
        assertThat(siteUsers.findByPrincipalId("acme", "ed")).isEmpty();
    }

    @Test
    void changesOfDifferentFieldsAllStay() {
        AppUserOperations operations = platform(() -> { });
        operations.edit(root, "op", Patch.of("New name"), Patch.keep(), Patch.keep(), Mode.APPLY);
        operations.setEnabled(root, "op", false, Mode.APPLY);
        operations.edit(root, "op", Patch.keep(), Patch.of("new@example.test"), Patch.keep(), Mode.APPLY);
        User stored = appUsers.findByPrincipalId("op").orElseThrow();
        assertThat(stored.displayName()).isEqualTo("New name");
        assertThat(stored.enabled()).isFalse();
        assertThat(stored.recoveryEmail()).isEqualTo("new@example.test");
    }

    @Test
    void aSuperadminsOtherSitesAndSuspensionAreKept() {
        superadmins.setEnabled(root, "sup", false, Mode.APPLY);
        superadmins.edit(root, "sup", Patch.of("Sup"), Patch.keep(), Mode.APPLY);
        superadmins.resetPassword(root, "sup", "Brand-new-1", Mode.APPLY);
        User stored = masters.findByPrincipalId("sup").orElseThrow();
        assertThat(stored.enabled()).isFalse();
        assertThat(stored.sites()).containsExactly("acme");
        assertThat(stored.displayName()).isEqualTo("Sup");
    }

    /** Of two calls that each take away one of a site's last two superadmins, at one moment, one is refused. */
    @Test
    void aSiteNeverLosesItsLastTwoSuperadminsAtOnce() throws Exception {
        for (int round = 0; round < 15; round++) {
            for (String id : List.of("sup", "sup2")) {
                masters.save(new User(id, id, "old-hash", id, "", true, true, Realm.TENANT, Set.of(Roles.SUPERADMIN),
                        List.of("acme", "other")));
            }
            var start = new java.util.concurrent.CyclicBarrier(2);
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var unassign = pool.submit(() -> {
                    start.await();
                    return refused(() -> superadmins.unassign(root, "sup", "acme", Mode.APPLY));
                });
                var delete = pool.submit(() -> {
                    start.await();
                    return refused(() -> superadmins.delete(root, "sup2", Mode.APPLY));
                });
                assertThat(unassign.get() ^ delete.get()).as("exactly one is refused").isTrue();
            }
            assertThat(masters.assignedTo("acme")).as("round " + round).isNotEmpty();
        }
    }

    private static boolean refused(Runnable call) {
        try {
            call.run();
            return false;
        } catch (OperationException sole) {
            return "superadmin.sole".equals(sole.code());
        }
    }

    @Test
    void changingOnesOwnPasswordDoesNotUndoASuspensionNorADeletion() {
        User self = appUsers.findByPrincipalId("op").orElseThrow();
        RedirectAttributesModelMap flash = new RedirectAttributesModelMap();
        change(self, () -> appUsers.update("op", user -> user.withEnabled(false)), flash);
        User stored = appUsers.findByPrincipalId("op").orElseThrow();
        assertThat(stored.enabled()).isFalse();
        assertThat(stored.passwordHash()).as("a suspended account's own change is not kept").isEqualTo("old-hash");
        assertThat(flash.getFlashAttributes()).containsKey("error").doesNotContainKey("flash");

        appUsers.update("op", user -> user.withEnabled(true));
        change(self, () -> appUsers.update("op", user -> user.withPasswordHash("set-by-an-administrator")), flash);
        assertThat(appUsers.findByPrincipalId("op").orElseThrow().passwordHash()).isEqualTo("set-by-an-administrator");

        appUsers.update("op", user -> user.withPasswordHash("old-hash"));
        change(self, () -> appUsers.delete("op"), flash);
        assertThat(appUsers.findByPrincipalId("op")).isEmpty();
    }

    @Test
    void savingOnesOwnNameKeepsAnAddressAnAdministratorJustChanged() {
        User self = appUsers.findByPrincipalId("op").orElseThrow();
        appUsers.update("op", user -> user.withProfile(user.displayName(), "corrected@example.test"));
        RedirectAttributesModelMap flash = new RedirectAttributesModelMap();
        // The form still shows the address it was rendered with, so it is not a change of the address.
        AccountSupport.changeProfile(self, "My name", self.recoveryEmail(), null, checks(() -> { }), own(), flash,
                request());
        User stored = appUsers.findByPrincipalId("op").orElseThrow();
        assertThat(stored.displayName()).isEqualTo("My name");
        assertThat(stored.recoveryEmail()).isEqualTo("corrected@example.test");
        assertThat(flash.getFlashAttributes()).containsKey("flash");
    }

    private void change(User self, Runnable otherChange, RedirectAttributesModelMap flash) {
        AccountSupport.changePassword(self, "current", "mine", "mine", checks(otherChange), own(), flash, request());
    }

    private Function<UnaryOperator<User>, Optional<User>> own() {
        return change -> appUsers.update("op", change);
    }

    private static AccountSupport.Checks checks(Runnable otherChange) {
        return new AccountSupport.Checks(during(otherChange), new PermissiveLoginAttemptGate(),
                new StaticMessageSource(), "/__app/account", "/app/login", new WrongPasswordCounter(), ip -> { });
    }

    private static MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(new MockHttpSession());
        return request;
    }
}
