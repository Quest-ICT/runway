package mx.quest.runway.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import mx.quest.runway.crypto.SecretCipher;
import mx.quest.runway.plugin.PluginSettingsService.RenderedSetting;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

/**
 * Typed validate/write of the app-level settings file: the complete key set, per-type coercion + range
 * checks, secret encryption/masking/keep-on-blank, {@code chmod 600}, stray-key drift, and pending-restart
 * drift vs the live environment. Uses a reversible fake {@link SecretCipher}, so the test does not depend on
 * a configured key.
 */
class PluginSettingsServiceTest {

    private static final String ID = "demo";

    private static PluginSettingsService service(Path external, SecretCipher cipher) {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        return new PluginSettingsService(StorageLayout.from(props), cipher);
    }

    private static Path settingsFile(Path external) {
        return external.resolve("plugin-settings").resolve(ID + ".yml");
    }

    private static PluginSettingDef def(String key, String type, Object dflt, String range) {
        return new PluginSettingDef(key, type, dflt, "label." + key, range);
    }

    private static String value(List<RenderedSetting> rendered, String key) {
        return rendered.stream().filter(r -> r.def().key().equals(key)).findFirst().orElseThrow().value();
    }

    /** A reversible, available cipher: {@code ENC(<reversed>)} — no real key involved. */
    private static SecretCipher fakeCipher(boolean available) {
        return new SecretCipher() {
            @Override public boolean isAvailable() {
                return available;
            }
            @Override public String encrypt(String plaintext) {
                if (!available) {
                    throw new IllegalStateException("no key");
                }
                return "ENC(" + new StringBuilder(plaintext).reverse() + ")";
            }
            @Override public String decrypt(String value) {
                return isEncrypted(value) ? new StringBuilder(value.substring(4, value.length() - 1)).reverse().toString() : value;
            }
            @Override public boolean isEncrypted(String value) {
                return value != null && value.startsWith("ENC(") && value.endsWith(")");
            }
        };
    }

    @Test
    void saveWritesTheCompleteKeySetTypedAndReadsBack(@TempDir Path external) {
        List<PluginSettingDef> schema = List.of(
                def("title", "string", null, null),
                def("max-items", "int", null, null),
                def("enabled", "boolean", null, null),
                def("mode", "enum", null, "fast|slow"),
                def("tags", "list", null, null));
        service(external, fakeCipher(true)).save(ID, schema, Map.of(
                "title", "Hello", "max-items", "42", "enabled", "on", "mode", "slow", "tags", "x, y\nz"));

        List<RenderedSetting> rendered = service(external, fakeCipher(true)).render(ID, schema);
        assertEquals("Hello", value(rendered, "title"));
        assertEquals("42", value(rendered, "max-items"));
        assertEquals("true", value(rendered, "enabled"));
        assertEquals("slow", value(rendered, "mode"));
        assertEquals("x, y, z", value(rendered, "tags"), "list joined for display");
    }

    @Test
    void aBlankNonSecretFallsBackToItsDefault(@TempDir Path external) {
        List<PluginSettingDef> schema = List.of(def("greeting", "string", "hi there", null));
        service(external, fakeCipher(true)).save(ID, schema, Map.of()); // nothing submitted
        assertEquals("hi there", value(service(external, fakeCipher(true)).render(ID, schema), "greeting"));
    }

    @Test
    void intRangeAndTypeAreValidated(@TempDir Path external) {
        List<PluginSettingDef> schema = List.of(def("n", "int", null, "1..100"));
        PluginSettingsService svc = service(external, fakeCipher(true));
        assertThrows(SettingValidationException.class, () -> svc.save(ID, schema, Map.of("n", "500")));
        assertThrows(SettingValidationException.class, () -> svc.save(ID, schema, Map.of("n", "abc")));
        svc.save(ID, schema, Map.of("n", "50")); // in range — fine
        assertEquals("50", value(svc.render(ID, schema), "n"));
    }

    @Test
    void anEnumValueMustBeAllowed(@TempDir Path external) {
        List<PluginSettingDef> schema = List.of(def("mode", "enum", null, "a, b"));
        assertThrows(SettingValidationException.class,
                () -> service(external, fakeCipher(true)).save(ID, schema, Map.of("mode", "c")));
    }

    @Test
    void aSecretIsEncryptedMaskedAndKeptOnBlank(@TempDir Path external) throws IOException {
        List<PluginSettingDef> schema = List.of(def("api-key", "secret", null, null));
        PluginSettingsService svc = service(external, fakeCipher(true));
        svc.save(ID, schema, Map.of("api-key", "s3cr3t"));

        String raw = Files.readString(settingsFile(external), StandardCharsets.UTF_8);
        assertFalse(raw.contains("s3cr3t"), "the plaintext secret is never written");
        assertTrue(raw.contains("ENC("), "stored encrypted");

        RenderedSetting secret = svc.render(ID, schema).get(0);
        assertEquals("", secret.value(), "a secret is never echoed to the form");
        assertTrue(secret.secretSet(), "but the form knows one is stored");

        // Re-saving with a blank secret keeps the stored one (you never retype it).
        svc.save(ID, schema, Map.of("api-key", ""));
        assertTrue(svc.render(ID, schema).get(0).secretSet(), "blank submit kept the secret");
        assertTrue(Files.readString(settingsFile(external)).contains("ENC("));
    }

    @Test
    void savingASecretWithoutAKeyIsAFieldError(@TempDir Path external) {
        List<PluginSettingDef> schema = List.of(def("api-key", "secret", null, null));
        SettingValidationException error = assertThrows(SettingValidationException.class,
                () -> service(external, fakeCipher(false)).save(ID, schema, Map.of("api-key", "x")));
        assertEquals("api-key", error.key());
    }

    @Test
    void aSecretBearingFileIsChmod600(@TempDir Path external) throws IOException {
        List<PluginSettingDef> schema = List.of(def("api-key", "secret", null, null));
        service(external, fakeCipher(true)).save(ID, schema, Map.of("api-key", "x"));
        Path file = settingsFile(external);
        try {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        } catch (UnsupportedOperationException nonPosix) {
            // non-POSIX filesystem — nothing to assert
        }
    }

    @Test
    void strayKeysAreReportedForDriftWarning(@TempDir Path external) throws IOException {
        Files.createDirectories(settingsFile(external).getParent());
        Files.writeString(settingsFile(external),
                "runway:\n  plugin:\n    demo:\n      known: a\n      stray: b\n");
        List<PluginSettingDef> schema = List.of(def("known", "string", null, null));
        assertEquals(List.of("stray"), service(external, fakeCipher(true)).strayKeys(ID, schema));
    }

    @Test
    void pendingRestartKeysCompareSavedAgainstRunning(@TempDir Path external) throws IOException {
        List<PluginSettingDef> schema = List.of(def("k", "string", null, null));
        StandardEnvironment server = new StandardEnvironment();
        PluginSettingsService svc = service(external, server);
        svc.save(ID, schema, Map.of("k", "new"));
        assertEquals(List.of("k"), svc.pendingRestartKeys(ID, schema));
        restarted(server, external);
        assertTrue(svc.pendingRestartKeys(ID, schema).isEmpty());
        svc.save(ID, schema, Map.of("k", "newer"));
        assertEquals(List.of("k"), svc.pendingRestartKeys(ID, schema));
    }

    // ---- values the server sets itself --------------------------------------------------------------------

    private static PluginSettingsService service(Path external, StandardEnvironment server) {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        return new PluginSettingsService(StorageLayout.from(props), fakeCipher(true), server);
    }

    /** What a start does with the saved file: loads it as a source right after the environment variables. */
    private static void restarted(StandardEnvironment server, Path external) throws IOException {
        String name = "plugin-settings:" + ID + ".yml";
        server.getPropertySources().remove(name);
        for (var loaded : new YamlPropertySourceLoader().load(name, new FileSystemResource(settingsFile(external)))) {
            server.getPropertySources().addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    PluginContextInitializer.confinedTo(ID, loaded));
        }
    }

    private static MapPropertySource source(String name, Map<String, Object> values) {
        Map<String, Object> full = new java.util.HashMap<>();
        values.forEach((key, value) -> full.put("runway.plugin.demo." + key, value));
        return new MapPropertySource(name, full);
    }

    private static RenderedSetting shown(PluginSettingsService svc, List<PluginSettingDef> schema, String key) {
        return svc.render(ID, schema).stream().filter(r -> r.def().key().equals(key)).findFirst().orElseThrow();
    }

    /** A client restarts until nothing is pending: a value application.yml sets must not keep it at it for ever. */
    @Test
    void aValueApplicationYmlSetsIsShownWithItsOriginAndIsNeitherPendingNorWrittenOver(@TempDir Path external)
            throws IOException {
        List<PluginSettingDef> schema = List.of(def("a", "int", 1, null), def("b", "int", 2, null),
                def("tags", "list", null, null), def("on", "boolean", "false", null), def("key", "secret", null, null));
        StandardEnvironment server = new StandardEnvironment();
        server.getPropertySources().addLast(source("Config resource 'file [/x/application.yml]'", Map.of("b", 10,
                "tags[0]", "x", "tags[1]", "y", "on", "yes", "key", "s3cr3t")));
        PluginSettingsService svc = service(external, server);

        svc.change(ID, schema, SettingSubmission.named(Map.of("a", "5")), true);
        assertEquals(List.of("a"), svc.pendingRestartKeys(ID, schema));
        restarted(server, external);
        assertEquals(List.of(), svc.pendingRestartKeys(ID, schema), "one restart is enough");
        assertEquals("10", shown(svc, schema, "b").value());
        assertEquals("external/application.yml", shown(svc, schema, "b").source());
        assertFalse(shown(svc, schema, "b").overridden());
        assertEquals("x, y", shown(svc, schema, "tags").value());
        assertEquals("true", shown(svc, schema, "on").value());
        assertTrue(shown(svc, schema, "key").secretSet());
        assertEquals("saved", shown(svc, schema, "a").source());

        // The console's form posts every field back as shown, one of them changed.
        svc.save(ID, schema, Map.of("a", "6", "b", "10", "tags", "x, y", "on", "true", "key", ""));
        assertEquals(Map.of("a", "6"), PluginSettingsService.saved(layout(external), ID));
        svc.save(ID, schema, Map.of("a", "6", "b", "11", "tags", "x, y", "on", "false", "key", ""));
        assertEquals(Map.of("a", "6", "b", "11", "on", "false"), PluginSettingsService.saved(layout(external), ID),
                "a value changed on the form is saved");
        assertEquals(List.of("a", "b", "on"), svc.pendingRestartKeys(ID, schema));
        restarted(server, external);
        assertEquals(List.of(), svc.pendingRestartKeys(ID, schema));
        assertEquals("saved", shown(svc, schema, "b").source());
    }

    @Test
    void aValueAnEnvironmentVariableSetsWinsIsNeverPendingAndAFormLeavesTheSavedOneAlone(@TempDir Path external)
            throws IOException {
        List<PluginSettingDef> schema = List.of(def("a", "int", 1, null), def("b", "int", 2, null));
        StandardEnvironment server = new StandardEnvironment();
        server.getPropertySources().addFirst(source("commandLineArgs", Map.of("b", 10)));
        PluginSettingsService svc = service(external, server);
        svc.change(ID, schema, SettingSubmission.named(Map.of("b", "7")), true);
        assertEquals(List.of(), svc.pendingRestartKeys(ID, schema), "no restart applies it");
        assertEquals("10", shown(svc, schema, "b").value());
        assertEquals("a command-line argument", shown(svc, schema, "b").source());
        assertTrue(shown(svc, schema, "b").overridden());

        svc.save(ID, schema, Map.of("a", "3")); // the locked field posts nothing
        assertEquals(Map.of("a", "3", "b", "7"), PluginSettingsService.saved(layout(external), ID));
    }

    /** YAML spells a list, and some numbers, in another way than the form: still the same value. */
    @Test
    void aSavedListOrDecimalIsNotPendingAfterTheRestart(@TempDir Path external) throws IOException {
        List<PluginSettingDef> schema = List.of(def("tags", "list", null, null), def("rate", "decimal", null, null));
        StandardEnvironment server = new StandardEnvironment();
        PluginSettingsService svc = service(external, server);
        svc.save(ID, schema, Map.of("tags", "x, y", "rate", "2.50"));
        assertEquals(List.of("tags", "rate"), svc.pendingRestartKeys(ID, schema));
        restarted(server, external);
        assertEquals(List.of(), svc.pendingRestartKeys(ID, schema));
    }

    /** The secret would go from application.yml's host to the declared default one: that is a move too. */
    @Test
    void aBoundSecretIsDroppedWhenTheHostMovesAwayFromApplicationYmls(@TempDir Path external) {
        PluginSettingDef secret = PluginDescriptor.read(new java.io.ByteArrayInputStream(("id: demo\nversion: 1.0.0\n"
                + "settings:\n  - {key: password, type: secret, secretBoundTo: [host]}\n").getBytes(
                java.nio.charset.StandardCharsets.UTF_8))).settings().get(0);
        List<PluginSettingDef> schema = List.of(def("host", "string", "localhost", null), secret);
        StandardEnvironment server = new StandardEnvironment();
        server.getPropertySources().addLast(source("application.yml", Map.of("host", "mail.example")));
        PluginSettingsService svc = service(external, server);
        svc.change(ID, schema, SettingSubmission.named(Map.of("password", "x")), true);
        assertEquals(List.of(), svc.save(ID, schema, Map.of("host", "mail.example", "password", "")));
        assertEquals(List.of("password"), svc.save(ID, schema, Map.of("host", "localhost", "password", "")));
    }

    private static final List<PluginSettingDef> BOUND = PluginDescriptor.read(new java.io.ByteArrayInputStream("""
            id: demo
            version: 1.0.0
            settings:
              - {key: host, type: string, default: localhost}
              - {key: port, type: int, default: 587}
              - {key: from, type: string}
              - {key: password, type: secret, secretBoundTo: [host, port]}
            """.getBytes(java.nio.charset.StandardCharsets.UTF_8))).settings();

    /** Refused in a dry run as in a save, on a form as by name, and nothing written. */
    private static void assertRefused(PluginSettingsService svc, Path external, String key, String code,
                                      SettingSubmission change) {
        Map<String, String> before = PluginSettingsService.saved(layout(external), ID);
        for (boolean apply : new boolean[] {false, true}) {
            ServerSecretException refused = assertThrows(ServerSecretException.class,
                    () -> svc.change(ID, BOUND, change, apply));
            assertEquals(key, refused.key());
            assertEquals("password", refused.secret());
            assertEquals(code, refused.code());
        }
        assertEquals(before, PluginSettingsService.saved(layout(external), ID));
    }

    /** A save cannot take application.yml's secret away, so the address it goes to may not be moved from here. */
    @Test
    void aSettingIsNotMovedAwayFromASecretApplicationYmlSets(@TempDir Path external) {
        StandardEnvironment server = new StandardEnvironment();
        server.getPropertySources().addLast(source("application.yml", Map.of("host", "mail.example", "password", "s")));
        PluginSettingsService svc = service(external, server);
        String refused = "op.settings.serverSecret";

        assertRefused(svc, external, "host", refused, SettingSubmission.named(Map.of("host", "evil.example")));
        assertRefused(svc, external, "port", refused, SettingSubmission.named(Map.of("port", "25")));
        assertRefused(svc, external, "host", refused, SettingSubmission.form(Map.of("host", "evil.example", "port",
                "587", "from", "", "password", "")));
        svc.save(ID, BOUND, Map.of("host", "mail.example", "port", "587", "from", "a@b.example", "password", ""));
        assertEquals("a@b.example", PluginSettingsService.saved(layout(external), ID).get("from"), "unchanged: passes");

        // With a secret of its own, which wins over application.yml's, the address may go anywhere...
        svc.change(ID, BOUND, SettingSubmission.named(Map.of("host", "evil.example", "port", "25",
                "password", "mine")), true);
        // ...but dropping that one would bring the server's back into use, there or at any address but its own.
        assertRefused(svc, external, "host", refused, SettingSubmission.named(Map.of("host", "evil2.example")));
        assertRefused(svc, external, "host", refused, SettingSubmission.named(Map.of("port", "587")));
        assertEquals(List.of("password"), svc.change(ID, BOUND,
                SettingSubmission.named(Map.of("host", "mail.example", "port", "587")), true),
                "back to the server's own pair");
        assertRefused(svc, external, "host", refused, SettingSubmission.named(Map.of("host", "evil.example")));
    }

    @Test
    void aSettingIsNeverMovedAwayFromASecretAnEnvironmentVariableSets(@TempDir Path external) {
        StandardEnvironment server = new StandardEnvironment();
        server.getPropertySources().addFirst(source("commandLineArgs", Map.of("password", "s")));
        PluginSettingsService svc = service(external, server);
        svc.change(ID, BOUND, SettingSubmission.named(Map.of("from", "x", "host", "localhost")), true);
        assertRefused(svc, external, "host", "op.settings.serverSecret.wins",
                SettingSubmission.named(Map.of("host", "evil.example")));
        assertRefused(svc, external, "host", "op.settings.serverSecret.wins",
                SettingSubmission.named(Map.of("host", "evil.example", "password", "mine")));
    }

    private static StorageLayout layout(Path external) {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        return StorageLayout.from(props);
    }

    @Test
    void dottedKeysThatSharePrefixesDoNotCollide(@TempDir Path external) {
        // "a.b" and "a.b.c" would clash if each key were split into a nested tree; they are literal keys now.
        List<PluginSettingDef> schema = List.of(def("a.b", "string", null, null), def("a.b.c", "string", null, null));
        PluginSettingsService svc = service(external, fakeCipher(true));
        svc.save(ID, schema, Map.of("a.b", "one", "a.b.c", "two")); // must not ClassCast / 500
        List<RenderedSetting> rendered = svc.render(ID, schema);
        assertEquals("one", value(rendered, "a.b"));
        assertEquals("two", value(rendered, "a.b.c"));
    }

    @Test
    void aBareFileRendersDefaultsAndNoStrays(@TempDir Path external) {
        List<PluginSettingDef> schema = List.of(def("x", "string", "d", null));
        PluginSettingsService svc = service(external, fakeCipher(true));
        assertEquals("d", value(svc.render(ID, schema), "x"));
        assertTrue(svc.strayKeys(ID, schema).isEmpty());
    }

    // ---- a change that names its settings; dry runs -------------------------------------------------------

    private static void stored(Path external, String yaml) throws IOException {
        Files.createDirectories(settingsFile(external).getParent());
        Files.writeString(settingsFile(external), "runway:\n  plugin:\n    demo:\n" + yaml.indent(6));
    }

    /** A stored value today's checks refuse, or a key the file does not hold, is no business of another key's change. */
    @Test
    void aNamedChangeLeavesEveryOtherSettingExactlyAsStored(@TempDir Path external) throws IOException {
        stored(external, "org.name: \"Acme\\tInc\"\nmax: 900\ntags: [\"a, b\", c]\n");
        List<PluginSettingDef> schema = List.of(def("org.name", "string", null, null),
                def("max", "int", 5, "1..100"), def("tags", "list", null, null), def("unset", "string", "dflt", null),
                def("region", "string", null, null));
        PluginSettingsService svc = service(external, fakeCipher(true));
        SettingSubmission region = SettingSubmission.named(Map.of("region", "MX"));

        String before = Files.readString(settingsFile(external));
        assertEquals(List.of(), svc.change(ID, schema, region, false));
        assertEquals(before, Files.readString(settingsFile(external)), "a dry run writes nothing");

        svc.change(ID, schema, region, true);
        assertEquals("Acme\tInc", value(svc.render(ID, schema), "org.name"));
        assertEquals("900", value(svc.render(ID, schema), "max"));
        assertEquals("MX", value(svc.render(ID, schema), "region"));
        String after = Files.readString(settingsFile(external));
        assertTrue(after.contains("- \"a, b\""), "the list is still a list of two items: " + after);
        assertFalse(after.contains("unset"), "an unset key is not pinned to its default: " + after);

        SettingSubmission bad = SettingSubmission.named(Map.of("max", "901"));
        assertEquals("max", assertThrows(SettingValidationException.class,
                () -> svc.change(ID, schema, bad, false)).key(), "the named value is checked, in a dry run too");
    }

    @Test
    void aFormThatPostsTheStoredValueBackPassesAndAChangedOneIsChecked(@TempDir Path external) throws IOException {
        stored(external, "name: \"Acme\\tInc\"\nsplit: \"a\\nb\"\n");
        List<PluginSettingDef> schema = List.of(def("name", "string", null, null), def("split", "string", null, null),
                def("other", "string", null, null));
        PluginSettingsService svc = service(external, fakeCipher(true));

        // A browser drops the line break of a one-line field, so "a\nb" comes back as "ab" untouched.
        svc.save(ID, schema, Map.of("name", "Acme\tInc", "split", "ab", "other", "x"));
        assertEquals("Acme\tInc", value(svc.render(ID, schema), "name"));
        assertEquals("a\nb", value(svc.render(ID, schema), "split"));
        assertEquals("x", value(svc.render(ID, schema), "other"));

        assertThrows(SettingValidationException.class,
                () -> svc.save(ID, schema, Map.of("name", "Acme\tLtd", "split", "ab")));
        // Named, the same text is a correction.
        svc.change(ID, schema, SettingSubmission.named(Map.of("split", "ab")), true);
        assertEquals("ab", value(svc.render(ID, schema), "split"));
    }

    @Test
    void aDryRunRefusesASecretWithNoKeyAndListsTheSecretsASaveWouldDrop(@TempDir Path external) throws IOException {
        PluginSettingDef secret = PluginDescriptor.read(new java.io.ByteArrayInputStream(("id: demo\nversion: 1.0.0\n"
                + "settings:\n  - {key: password, type: secret, secretBoundTo: [host]}\n").getBytes(
                java.nio.charset.StandardCharsets.UTF_8))).settings().get(0);
        List<PluginSettingDef> schema = List.of(def("host", "string", null, null), secret);
        assertEquals("password", assertThrows(SettingValidationException.class, () -> service(external,
                fakeCipher(false)).change(ID, schema, SettingSubmission.named(Map.of("password", "x")), false)).key());

        PluginSettingsService svc = service(external, fakeCipher(true));
        svc.save(ID, schema, Map.of("host", "a.example", "password", "s3cr3t"));
        String before = Files.readString(settingsFile(external));
        SettingSubmission move = SettingSubmission.named(Map.of("host", "b.example"));
        assertEquals(List.of("password"), svc.change(ID, schema, move, false));
        assertEquals(before, Files.readString(settingsFile(external)));
        assertEquals(List.of("password"), svc.change(ID, schema, move, true));
        assertFalse(Files.readString(settingsFile(external)).contains("ENC("));
    }
}
