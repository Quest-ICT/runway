package mx.quest.runway.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link SuperadminPasswordReset}: the server-side way back for a lost superadmin password. It sets only the pinned
 * account's hash, and refuses, changing nothing, while Runway answers on its port, before the setup wizard has run,
 * for a blank password, or when the pinned id is not in the file.
 */
class SuperadminPasswordResetTest {

    private static final String OLD = "$argon2id$v=19$m=19456,t=2,p=1$b2xk$b2xk";

    @TempDir
    Path external;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final UserStore users = new UserStore(new YamlStore());

    @BeforeEach
    void provisioned() throws IOException {
        Files.writeString(external.resolve("application.yml"),
                "runway:\n  security:\n    app-master-id: \"app-master\"\nserver:\n  port: 18080\n");
        users.save(file(), new User("app-master", "root", OLD, "Root", "", true, true, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        users.save(file(), new User("app-admin", "admin", OLD, "Admin", "", true, false, Realm.APPLICATION,
                Set.of(Roles.SYSTEM_ADMIN), List.of()));
    }

    @Test
    void setsOnlyThePinnedAccountsPasswordAndLogsIt() throws IOException {
        assertThat(reset("Brand-new-1", false, (host, port) -> false)).isEqualTo(0);
        UserStore fresh = new UserStore(new YamlStore());
        User master = fresh.findByPrincipalId(file(), "app-master").orElseThrow();
        assertThat(PasswordEncoders.argon2id(PasswordStrength.STANDARD).matches("Brand-new-1", master.passwordHash()))
                .isTrue();
        assertThat(master.master()).isTrue();
        assertThat(master.roles()).containsExactly(Roles.SYSTEM_SUPERADMIN);
        assertThat(fresh.findByPrincipalId(file(), "app-admin").orElseThrow().passwordHash()).isEqualTo(OLD);
        assertThat(text(out)).contains("'root'");
        try (var files = Files.list(external.resolve("activity"))) {
            String log = Files.readString(files.findFirst().orElseThrow());
            assertThat(log).contains("\tcli\tappuser.password-reset\troot (from the command line)");
        }
    }

    @Test
    void aRunningServerIsRefusedUnlessForced() {
        assertThat(reset("Brand-new-1", false, (host, port) -> port == 18080)).isEqualTo(1);
        assertThat(text(err)).contains("127.0.0.1:18080", "Stop it first", "every node", "Nothing was changed");
        assertThat(hash()).isEqualTo(OLD);
        assertThat(reset("Brand-new-1", true, (host, port) -> true)).as("--force skips the probe").isEqualTo(0);
        assertThat(hash()).isNotEqualTo(OLD);
    }

    @Test
    void refusesBeforeTheWizardABlankPasswordAndAMissingPinnedUser() throws IOException {
        assertThat(reset("   ", false, (host, port) -> false)).isEqualTo(2);
        Files.writeString(external.resolve("application.yml"), "runway:\n  security:\n    app-master-id: \"\"\n");
        assertThat(reset("Brand-new-1", false, (host, port) -> false)).isEqualTo(1);
        assertThat(text(err)).contains("setup wizard");
        Files.writeString(external.resolve("application.yml"), "runway.security.app-master-id: ghost\n");
        assertThat(reset("Brand-new-1", false, (host, port) -> false)).isEqualTo(1);
        assertThat(text(err)).contains("no user with the pinned id 'ghost'");
        assertThat(hash()).isEqualTo(OLD);
    }

    @Test
    void theStrengthIsTheServersAndHistoryIsNeverPruned() throws IOException {
        Files.writeString(external.resolve("platform.yml"), "passwordStrength: \"HIGH\"\n");
        Path activity = Files.createDirectories(external.resolve("activity"));
        Path old = activity.resolve("activity-2016-01-01.log");
        Files.writeString(old, "kept\n");
        assertThat(reset("Brand-new-1", false, (host, port) -> false)).isEqualTo(0);
        assertThat(hash()).as("the platform's HIGH profile").contains("m=32768");
        assertThat(old).as("a tool that does not know the retention deletes nothing").exists();

        Files.writeString(external.resolve("application.yml"), "runway:\n  security:\n    app-master-id: app-master\n"
                + "    password-strength: huge\n  app-activity:\n    enabled: false\n");
        Files.delete(external.resolve("platform.yml"));
        assertThat(reset("Brand-new-2", false, (host, port) -> false)).isEqualTo(1);
        assertThat(text(err)).contains("'huge'", "not a password strength");
    }

    @Test
    void anUnreadablePortOrALiveApiListenerIsARefusal() throws IOException {
        Files.writeString(external.resolve("application.yml"), "runway:\n  security:\n    app-master-id: app-master\n"
                + "server:\n  port: ${PORT:8080}\n");
        assertThat(reset("Brand-new-1", false, (host, port) -> false)).isEqualTo(1);
        assertThat(text(err)).contains("Cannot tell which port", "--force");
        Files.writeString(external.resolve("application.yml"), "runway:\n  security:\n    app-master-id: app-master\n"
                + "  api:\n    listen: \"127.0.0.1:18091\"\nserver:\n  port: 18080\n  address: 10.1.2.3\n");
        java.util.List<String> probed = new java.util.ArrayList<>();
        assertThat(reset("Brand-new-1", false, (host, port) -> {
            probed.add(host + ":" + port);
            return port == 18091;
        })).isEqualTo(1);
        assertThat(probed).containsExactly("10.1.2.3:18080", "127.0.0.1:18091");
        assertThat(text(err)).contains("admin API answers on 127.0.0.1:18091");
        assertThat(hash()).isEqualTo(OLD);
    }

    @Test
    void theSwitchSelectsTheToolAndStdinGivesThePasswordWithoutATerminal() throws IOException {
        assertThat(SuperadminPasswordReset.requested(new String[] {"--reset-superadmin-password"})).isTrue();
        assertThat(SuperadminPasswordReset.requested(new String[] {"--server.port=1"})).isFalse();
        char[] read = SuperadminPasswordReset.readPassword(null,
                new ByteArrayInputStream("Piped-pw-1\nignored\n".getBytes(StandardCharsets.UTF_8)),
                new PrintStream(err));
        assertThat(new String(read)).isEqualTo("Piped-pw-1");
        assertThat(err.toString(StandardCharsets.UTF_8)).as("a person typing there is told that it shows")
                .contains("standard input", "shown as it is typed").doesNotContain("Piped-pw-1");
        assertThat(SuperadminPasswordReset.string(Map.of("server", Map.of("port", 9090)), "server", "port"))
                .contains("9090");
    }

    @Test
    void theCommandLineNamesTheDataFolderAndForce() {
        var plain = SuperadminPasswordReset.Options.of(new String[] {"--reset-superadmin-password"});
        assertThat(plain.external()).as("the configured folder").isNull();
        assertThat(plain.force()).isFalse();
        var full = SuperadminPasswordReset.Options.of(new String[] {"--reset-superadmin-password", "--force",
                "--runway.storage.external=/opt/runway-data/external"});
        assertThat(full.external()).isEqualTo(Path.of("/opt/runway-data/external"));
        assertThat(full.force()).isTrue();
    }

    /** The configuration may sit in the installation folder and the data elsewhere, as an installed service has it. */
    @Test
    void theDataFolderComesFromTheConfigurationAndADisabledLogStaysEmpty(@TempDir Path install) throws IOException {
        Path config = install.resolve("application.yml");
        Files.writeString(config, "runway:\n  security:\n    app-master-id: app-master\n  storage:\n    external: \""
                + external + "\"\n  app-activity:\n    enabled: false\n");
        int code = SuperadminPasswordReset.reset(config, null, "Brand-new-1".toCharArray(), false,
                (host, port) -> false, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertThat(code).as(text(err)).isEqualTo(0);
        assertThat(hash()).isNotEqualTo(OLD);
        assertThat(external.resolve("activity")).as("the log is off").doesNotExist();
        assertThat(install.resolve("app-users.yml")).doesNotExist();
    }

    private int reset(String password, boolean force, SuperadminPasswordReset.PortProbe probe) {
        return SuperadminPasswordReset.reset(external.resolve("application.yml"), external, password.toCharArray(),
                force, probe,
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String hash() {
        return new UserStore(new YamlStore()).findByPrincipalId(file(), "app-master").orElseThrow().passwordHash();
    }

    private Path file() {
        return external.resolve("app-users.yml");
    }

    private static String text(ByteArrayOutputStream stream) {
        return stream.toString(StandardCharsets.UTF_8);
    }

    @Test
    void theSecondFactorIsRemovedOnItsOwnAndAPasswordResetLeavesItOn() throws IOException {
        var props = new mx.quest.runway.storage.StorageProperties();
        props.setExternal(external);
        var store = new mx.quest.runway.twofactor.TwoFactorStore(mx.quest.runway.storage.StorageLayout.from(props),
                new YamlStore());
        String pin = users.list(external.resolve("app-users.yml")).stream().filter(User::master).findFirst().orElseThrow()
                .principalId();
        for (String id : List.of(pin, "someone-else")) {
            store.update(mx.quest.runway.twofactor.AccountRef.platform(id), none -> new mx.quest.runway.twofactor
                    .Enrolment(id, "e", "ENC(x)", List.of(), 1, 1, 0, 0, List.of()));
        }
        String before = Files.readString(external.resolve("app-users.yml"));
        assertThat(removeTwoFactor((host, port) -> port == 18080)).as("a running server").isEqualTo(1);
        assertThat(store.list(null)).hasSize(2);
        assertThat(reset("Brand-new-1", false, (host, port) -> false)).isEqualTo(0);
        assertThat(out.toString()).contains("--reset-superadmin-two-factor");
        assertThat(store.list(null)).hasSize(2);
        String afterReset = Files.readString(external.resolve("app-users.yml"));
        assertThat(afterReset).isNotEqualTo(before);
        assertThat(removeTwoFactor((host, port) -> false)).isEqualTo(0);
        assertThat(store.list(null)).extracting(e -> e.principalId()).containsExactly("someone-else");
        assertThat(Files.readString(external.resolve("app-users.yml"))).isEqualTo(afterReset);
        assertThat(removeTwoFactor((host, port) -> false)).as("nothing left to remove").isEqualTo(0);
        assertThat(SuperadminPasswordReset.requested(new String[] {"--reset-superadmin-two-factor"})).isTrue();

        Files.writeString(external.resolve("two-factor.yml"), "accounts: [{");
        assertThat(reset("Brand-new-2", false, (host, port) -> false)).as("the password is set all the same").isEqualTo(0);
        assertThat(err.toString()).contains("Until that file is repaired");
        assertThat(removeTwoFactor((host, port) -> false)).isEqualTo(1);
    }

    private int removeTwoFactor(SuperadminPasswordReset.PortProbe probe) {
        return SuperadminPasswordReset.removeTwoFactor(external.resolve("application.yml"), external, false, probe,
                new PrintStream(out), new PrintStream(err));
    }
}
