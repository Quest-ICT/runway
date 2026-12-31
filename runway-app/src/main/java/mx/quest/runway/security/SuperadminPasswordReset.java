package mx.quest.runway.security;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.Yaml;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.TwoFactorStore;

/**
 * Sets the pinned application superadmin's password from the server's own command line, for when it is lost: in the
 * console and the admin API only that account changes its own password and recovery address, so a lost password with
 * no recovery address (or no working mail) has no other way back.
 *
 * <p>Run from the installation folder, as the user the service runs as, with Runway stopped on every node:
 * {@code java -jar bin/runway-app-<version>-exec.jar --reset-superadmin-password}. It reads the configuration the
 * server reads ({@code external/application.yml}), reads the new password twice from the terminal without echo (or
 * one line from standard input when there is no terminal), hashes it with the strength the server uses (the platform
 * settings' choice, else {@code runway.security.password-strength}), and writes it into {@code app-users.yml} in the
 * data folder ({@code runway.storage.external}, or {@code --runway.storage.external=<path>}). Nothing else of the
 * account changes. It starts no server and loads no plugin.
 *
 * <p>It refuses, changing nothing, when:
 * <ul>
 *   <li>the platform has no pinned superadmin yet ({@code runway.security.app-master-id} is absent: the setup wizard
 *       still runs);</li>
 *   <li>Runway answers on its port or on the admin API's listener, or the port cannot be read: a running server keeps
 *       the old record in memory and could write it back over the new one ({@code --force} skips this check once the
 *       operator has stopped every node);</li>
 *   <li>the running user does not own {@code app-users.yml}: the file is replaced, and a copy owned by another user
 *       (root, say) would be one the service cannot read;</li>
 *   <li>the configured password strength is not one.</li>
 * </ul>
 * A line {@code appuser.password-reset} with actor {@code cli} is added to the platform activity log (unless the log is
 * off), without the pruning the server does: this tool does not know the retention and never deletes history.
 */
public final class SuperadminPasswordReset {

    /** The command-line switch that selects this tool instead of the server. */
    public static final String SWITCH = "--reset-superadmin-password";

    /** The switch that removes the superadmin's second factor instead, and leaves the password alone. */
    public static final String TWO_FACTOR_SWITCH = "--reset-superadmin-two-factor";

    private static final String FORCE = "--force";
    private static final String EXTERNAL = "--runway.storage.external=";

    private SuperadminPasswordReset() {
    }

    /** Whether the command line asks for this tool. */
    public static boolean requested(String[] args) {
        return args != null && (Arrays.asList(args).contains(SWITCH) || Arrays.asList(args).contains(TWO_FACTOR_SWITCH));
    }

    /** Runs the tool on the real terminal and returns the process exit code (0 when the password was set). */
    public static int run(String[] args) {
        Options options = Options.of(args);
        if (Arrays.asList(args).contains(TWO_FACTOR_SWITCH)) {
            if (Arrays.asList(args).contains(SWITCH)) {
                System.err.println("Run " + SWITCH + " and " + TWO_FACTOR_SWITCH + " one after the other. Nothing was "
                        + "changed.");
                return 2;
            }
            return removeTwoFactor(Path.of("external", "application.yml"), options.external(), options.force(),
                    SuperadminPasswordReset::answers, System.out, System.err);
        }
        char[] password;
        try {
            password = readPassword(System.console(), System.in, System.err);
        } catch (IOException e) {
            System.err.println("Could not read the new password: " + e.getMessage());
            return 2;
        }
        if (password == null) {
            return 2;
        }
        try {
            // The configuration the server reads (spring.config.import of external/application.yml, from the
            // installation folder), whatever data folder it names.
            return reset(Path.of("external", "application.yml"), options.external(), password, options.force(),
                    SuperadminPasswordReset::answers, System.out, System.err);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /**
     * What the command line says besides {@link #SWITCH}.
     *
     * @param external the data folder it names, or {@code null} for the configured one
     * @param force    skip the check for a running server
     */
    record Options(Path external, boolean force) {

        static Options of(String[] args) {
            Path external = null;
            boolean force = false;
            for (String arg : args) {
                if (arg.startsWith(EXTERNAL)) {
                    external = Path.of(arg.substring(EXTERNAL.length()));
                } else if (arg.equals(FORCE)) {
                    force = true;
                }
            }
            return new Options(external, force);
        }
    }

    /** Whether something accepts connections on this address and port. */
    @FunctionalInterface
    interface PortProbe {
        boolean listening(String host, int port);
    }

    /**
     * Sets the password; the testable core of {@link #run}.
     *
     * @return 0 when set; 1 when refused (the reason is on {@code err}); 2 for an unusable input
     */
    static int reset(Path configFile, Path externalOverride, char[] password, boolean force, PortProbe probe,
                     PrintStream out, PrintStream err) {
        if (password.length == 0 || new String(password).isBlank()) {
            err.println("The new password must not be blank. Nothing was changed.");
            return 2;
        }
        Superadmin found = find(configFile, externalOverride, force, probe, err);
        if (found == null) {
            return 1;
        }
        PasswordStrength strength;
        try {
            strength = strength(found.config(), found.external().resolve("platform.yml"));
        } catch (IllegalArgumentException bad) {
            err.println(bad.getMessage() + " Nothing was changed.");
            return 1;
        }
        String hash = PasswordEncoders.argon2id(strength).encode(new String(password));
        new UserStore(new YamlStore()).update(found.external().resolve(USERS), found.user().principalId(),
                stored -> stored.withPasswordHash(hash));
        journal(found, "appuser.password-reset", "The password is set", err);
        out.println("The password of '" + found.user().username() + "' is set. Start Runway and sign in with it.");
        try {
            if (hasTwoFactor(found)) {
                out.println("Two-factor sign-in is still on for it; to remove that too, run this with " + TWO_FACTOR_SWITCH
                        + ".");
            }
        } catch (java.io.UncheckedIOException e) {
            err.println(e.getMessage() + ": " + e.getCause().getMessage() + ". Until that file is repaired, or put back "
                    + "from a copy, every sign-in of an account kept in it is refused.");
        }
        return 0;
    }

    /**
     * Removes the superadmin's second factor, for when the phone and the recovery codes are lost: nobody else can do it.
     * The password stays as it is.
     *
     * @return 0 when removed, or when there was none; 1 when refused (the reason is on {@code err})
     */
    static int removeTwoFactor(Path configFile, Path externalOverride, boolean force, PortProbe probe, PrintStream out,
                               PrintStream err) {
        Superadmin found = find(configFile, externalOverride, force, probe, err);
        if (found == null) {
            return 1;
        }
        String username = found.user().username();
        try {
            if (!hasTwoFactor(found)) {
                out.println("'" + username + "' has no two-factor sign-in. Nothing was changed.");
                return 0;
            }
            twoFactorOf(found).update(AccountRef.platform(found.user().principalId()), stored -> null);
        } catch (java.io.UncheckedIOException e) {
            err.println(e.getMessage() + ": " + e.getCause().getMessage() + ". Nothing was changed.");
            return 1;
        }
        journal(found, "appuser.two-factor-removed", "Two-factor sign-in is removed", err);
        out.println("Two-factor sign-in is removed from '" + username + "'. Start Runway, sign in with the password, and "
                + "turn it on again on the Account screen.");
        return 0;
    }

    private static boolean hasTwoFactor(Superadmin found) {
        return twoFactorOf(found).find(AccountRef.platform(found.user().principalId())).isPresent();
    }

    private static TwoFactorStore twoFactorOf(Superadmin found) {
        StorageProperties storage = new StorageProperties();
        storage.setExternal(found.external());
        return new TwoFactorStore(StorageLayout.from(storage), new YamlStore());
    }

    private static void journal(Superadmin found, String action, String done, PrintStream err) {
        if ("false".equalsIgnoreCase(string(found.config(), "runway", "app-activity", "enabled").orElse("true").strip())) {
            return;
        }
        try {
            mx.quest.runway.log.AppActivityLog.appendOffline(found.external(), "cli", action,
                    found.user().username() + " (from the command line)");
        } catch (IOException e) {
            err.println(done + ", but the activity log line could not be written: " + e.getMessage());
        }
    }

    private static final String USERS = "app-users.yml";

    /** The pinned superadmin, the data folder it is in and the server's configuration. */
    private record Superadmin(User user, Path external, Map<String, Object> config) {
    }

    /** Finds the pinned superadmin once it is safe to change their files; {@code null} when not, said on {@code err}. */
    private static Superadmin find(Path configFile, Path externalOverride, boolean force, PortProbe probe,
                                   PrintStream err) {
        Map<String, Object> config;
        try {
            config = readConfig(configFile);
        } catch (IOException | RuntimeException e) {
            err.println("Could not read " + configFile + ": " + e.getMessage() + ". Run this from the installation "
                    + "folder (the one that holds external/), as the server runs. Nothing was changed.");
            return null;
        }
        // The data folder as the server finds it: the configured one, unless the command line names another.
        Path external = externalOverride != null ? externalOverride
                : string(config, "runway", "storage", "external").map(Path::of).orElse(Path.of("external"));
        String pin = string(config, "runway", "security", "app-master-id").orElse("");
        if (pin.isBlank()) {
            err.println("This platform has no application superadmin yet: finish the setup wizard instead. Nothing "
                    + "was changed.");
            return null;
        }
        if (!force) {
            String refusal = running(config, probe);
            if (refusal != null) {
                err.println(refusal + " Nothing was changed.");
                return null;
            }
        }
        Path file = external.resolve("app-users.yml");
        try {
            UserPrincipal owner = Files.getOwner(file);
            String me = System.getProperty("user.name");
            if (!owner.getName().equals(me)) {
                err.println(file + " belongs to '" + owner.getName() + "', and this runs as '" + me + "'. Run it as "
                        + "that user (for example: sudo -u " + owner.getName() + " java -jar …), so the service can "
                        + "still read the file. Nothing was changed.");
                return null;
            }
        } catch (IOException e) {
            err.println("Could not read " + file + ": " + e.getMessage() + ". Nothing was changed.");
            return null;
        }
        UserStore store = new UserStore(new YamlStore());
        Optional<User> master = store.findByPrincipalId(file, pin);
        if (master.isEmpty()) {
            err.println(file + " holds no user with the pinned id '" + pin + "'. Nothing was changed.");
            return null;
        }
        return new Superadmin(master.get(), external, config);
    }

    /**
     * Why the server seems to run, or {@code null}: something answers on its port (at {@code server.address}, or
     * loopback) or on the admin API's listener ({@code runway.api.listen}). A port this cannot read (a placeholder
     * such as {@code ${PORT}}) is a refusal too: then only the operator knows, and {@code --force} says so. It checks
     * this node only: stop every node of a cluster first.
     */
    static String running(Map<String, Object> config, PortProbe probe) {
        String portText = string(config, "server", "port").orElse("8080").strip();
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException unreadable) {
            return "Cannot tell which port Runway uses (server.port is '" + portText + "'). Stop Runway on every node, "
                    + "then run this again with --force.";
        }
        String address = string(config, "server", "address").map(String::strip).filter(a -> !a.isEmpty())
                .filter(a -> !a.equals("0.0.0.0") && !a.equals("::")).orElse("127.0.0.1");
        if (probe.listening(address, port)) {
            return "Runway answers on " + address + ":" + port + ". Stop it first (for example: systemctl stop runway; "
                    + "on a cluster, every node): a running server keeps the old password in memory and could write "
                    + "it back.";
        }
        String api = string(config, "runway", "api", "listen").orElse("127.0.0.1:8091").strip();
        int colon = api.lastIndexOf(':');
        if (!api.equalsIgnoreCase("off") && colon > 0) {
            try {
                String host = api.substring(0, colon).replace("[", "").replace("]", "");
                int apiPort = Integer.parseInt(api.substring(colon + 1));
                if (probe.listening(host, apiPort)) {
                    return "Runway's admin API answers on " + api + ". Stop Runway first (for example: systemctl "
                            + "stop runway; on a cluster, every node).";
                }
            } catch (NumberFormatException unreadable) {
                return "Cannot tell where the admin API listens (runway.api.listen is '" + api + "'). Stop Runway on "
                        + "every node, then run this again with --force.";
            }
        }
        return null;
    }

    /**
     * The password strength the server would use: the platform settings' choice ({@code passwordStrength} in
     * {@code platform.yml}) when valid, else {@code runway.security.password-strength}, else {@code STANDARD}.
     *
     * @throws IllegalArgumentException when the configured default is not a strength (the server would not start)
     */
    static PasswordStrength strength(Map<String, Object> config, Path platformFile) {
        if (Files.isRegularFile(platformFile)) {
            try {
                Optional<String> chosen = string(readConfig(platformFile), "passwordStrength");
                if (chosen.isPresent()) {
                    return PasswordStrength.valueOf(chosen.get().strip().toUpperCase(Locale.ROOT));
                }
            } catch (IOException | RuntimeException ignored) {
                // the server ignores a bad platform.yml value too, and uses the configured default
            }
        }
        String configured = string(config, "runway", "security", "password-strength").orElse("STANDARD").strip();
        try {
            return PasswordStrength.valueOf(configured.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException bad) {
            throw new IllegalArgumentException("runway.security.password-strength is '" + configured + "', which is "
                    + "not a password strength (STANDARD or HIGH).");
        }
    }

    /**
     * Reads the new password: twice without echo on a terminal, or one line from {@code in} without one (a script).
     * The second way says so on {@code err}, since a person may be typing there: their input shows and is asked once.
     *
     * @return the password, or {@code null} when the two entries differ (reported on {@code err})
     */
    static char[] readPassword(Console console, InputStream in, PrintStream err) throws IOException {
        if (console != null) {
            char[] first = console.readPassword("New password for the application superadmin: ");
            char[] second = console.readPassword("Again: ");
            if (first == null || second == null || !Arrays.equals(first, second)) {
                err.println("The two entries differ. Nothing was changed.");
                return null;
            }
            Arrays.fill(second, '\0');
            return first;
        }
        err.println("Reading the new password from standard input: one line, shown as it is typed. To enter it hidden, "
                + "run this in a terminal without redirecting its input or output.");
        String line = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).readLine();
        return line == null ? new char[0] : line.toCharArray();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readConfig(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            Map<String, Object> map = Yaml.read(in, Map.class);
            return map == null ? Map.of() : map;
        }
    }

    /** A nested value, written either nested ({@code runway: security: …}) or as one dotted key. */
    @SuppressWarnings("unchecked")
    static Optional<String> string(Map<String, Object> config, String... path) {
        Object dotted = config.get(String.join(".", path));
        if (dotted != null) {
            return Optional.of(dotted.toString());
        }
        Object node = config;
        for (String key : path) {
            if (!(node instanceof Map<?, ?> map)) {
                return Optional.empty();
            }
            node = ((Map<String, Object>) map).get(key);
        }
        return node == null || node instanceof Map ? Optional.empty() : Optional.of(node.toString());
    }

    private static boolean answers(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 500);
            return true;
        } catch (IOException notListening) {
            return false;
        }
    }
}
