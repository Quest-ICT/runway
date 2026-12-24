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
        assertThat(SuperadminPasswordReset.string(Map.of("server", Map.of("port", 9090)), "server", "port"))
                .contains("9090");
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
}
