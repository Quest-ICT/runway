package mx.quest.protection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import mx.quest.runway.crypto.SecretCipher;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.security.ProtectionScope;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Per-scope resolution and the per-site round-trip: app scope comes from {@link ProtectionProperties}; per-site
 * scope round-trips through {@code sites/<id>/plugins/protection.yml} with the captcha secret <b>encrypted at
 * rest</b> and decrypted back on read; and every fault path degrades to {@link ProtectionSettings#defaults()}.
 */
class ProtectionConfigStoreTest {

    /** A reversible test cipher: encrypt wraps base64 in {@code ENC(...)}, decrypt unwraps it. */
    private static SecretCipher fakeCipher() {
        return new SecretCipher() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public String encrypt(String plaintext) {
                return "ENC(" + Base64.getEncoder().encodeToString(plaintext.getBytes()) + ")";
            }

            @Override
            public String decrypt(String value) {
                if (!isEncrypted(value)) {
                    return value;
                }
                String b64 = value.substring("ENC(".length(), value.length() - 1);
                return new String(Base64.getDecoder().decode(b64));
            }

            @Override
            public boolean isEncrypted(String value) {
                return value != null && value.startsWith("ENC(") && value.endsWith(")");
            }
        };
    }

    private static StorageLayout layout(Path root) {
        StorageProperties props = new StorageProperties();
        props.setExternal(root.resolve("external"));
        props.setSites(root.resolve("external").resolve("sites"));
        return StorageLayout.from(props);
    }

    private static ProtectionProperties appProps() {
        ProtectionProperties p = new ProtectionProperties();
        p.getLogin().setHoneypotEnabled(false);
        p.getLogin().setMaxAttempts(7);
        p.getLogin().setWindowSeconds(111);
        p.getLogin().setLockoutSeconds(222);
        p.getLogin().getCaptcha().setEnabled(true);
        p.getLogin().getCaptcha().setSiteKey("app-site-key");
        p.getLogin().getCaptcha().setSecretKey("app-plaintext-secret"); // app-level: bound as plaintext here
        return p;
    }

    @Test
    void appScopeComesFromTheProperties(@TempDir Path root) {
        ProtectionConfigStore store = new ProtectionConfigStore(appProps(), layout(root), new YamlStore(), fakeCipher());
        ProtectionSettings s = store.resolve(ProtectionScope.application());
        assertFalse(s.honeypotEnabled(), "app honeypot flag from properties");
        assertEquals(7, s.maxAttempts());
        assertEquals(111, s.windowSeconds());
        assertEquals(222, s.lockoutSeconds());
        assertTrue(s.captcha().enabled());
        assertEquals("app-plaintext-secret", s.captcha().secretKey(), "app secret decrypts (plaintext passes through)");
    }

    @Test
    void everyPathUsesTheSameLockoutDefaults(@TempDir Path root) throws IOException {
        ProtectionSettings fresh = new ProtectionConfigStore(new ProtectionProperties(), layout(root), new YamlStore(),
                fakeCipher()).resolve(ProtectionScope.application());
        ProtectionSettings expected = ProtectionSettings.defaults();
        assertEquals(List.of(5, 300, 900), List.of(fresh.maxAttempts(), fresh.windowSeconds(), fresh.lockoutSeconds()),
                "a fresh install");
        assertEquals(List.of(5, 300, 900),
                List.of(expected.maxAttempts(), expected.windowSeconds(), expected.lockoutSeconds()), "defaults()");

        StorageLayout layout = layout(root.resolve("saved"));
        Files.createDirectories(layout.pluginSettings());
        Files.writeString(layout.pluginSettings().resolve("protection-app.yml"), "honeypotEnabled: true\n");
        ProtectionSettings omitted = new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(),
                fakeCipher()).resolve(ProtectionScope.application());
        assertEquals(List.of(5, 300, 900),
                List.of(omitted.maxAttempts(), omitted.windowSeconds(), omitted.lockoutSeconds()),
                "a saved file that omits the lockout keys");
        assertEquals(5, new ProtectionSettings(true, 0, -1, 0, null).maxAttempts(), "a non-positive value");
    }

    @Test
    void loginPropertiesShadowedByTheSavedPanelFileAreReportedAtStartup(@TempDir Path root) throws IOException {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ProtectionConfigStore.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            StorageLayout layout = layout(root);
            Files.createDirectories(layout.pluginSettings());
            Files.writeString(layout.pluginSettings().resolve("protection-app.yml"), "maxAttempts: 9\n");

            new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), fakeCipher());
            assertTrue(appender.list.stream().noneMatch(e -> e.getFormattedMessage().contains("login.*")),
                    "properties at their defaults: nothing to say");

            ProtectionSettings applied = new ProtectionConfigStore(appProps(), layout, new YamlStore(), fakeCipher())
                    .resolve(ProtectionScope.application());
            assertEquals(9, applied.maxAttempts(), "the saved panel file applies");
            assertTrue(appender.list.stream().anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                            && e.getFormattedMessage().contains("runway.plugin.protection.login.* is set")),
                    "a set property that does not apply is reported");
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void perSiteRoundTripsWithTheCaptchaSecretEncryptedAtRest(@TempDir Path root) throws IOException {
        SecretCipher cipher = fakeCipher();
        StorageLayout layout = layout(root);
        ProtectionConfigStore store = new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), cipher);

        ProtectionSettings toSave = new ProtectionSettings(true, 4, 60, 120,
                new ProtectionSettings.Captcha(true, "recaptcha-v3", "site-key-123", "super-secret-value", 0.7));
        store.savePerSite("acme", toSave);

        // On disk the secret is ENC(...), never the plaintext — and the app-scope lockout keys are NOT written per-site.
        Path file = layout.sitePluginConfigFile("acme", "protection");
        String onDisk = Files.readString(file);
        assertTrue(onDisk.contains("ENC("), "the captcha secret is stored encrypted");
        assertFalse(onDisk.contains("super-secret-value"), "the plaintext secret is never written to disk");
        assertFalse(onDisk.contains("maxAttempts") || onDisk.contains("lockoutSeconds"),
                "the per-site file carries no lockout keys (lockout is app-scope)");

        // Read back: honeypot + captcha round-trip and the secret is decrypted. The lockout is app-scope, so per-site
        // it reads back at defaults (never the saved 4/60/120 — those are not stored per-site).
        ProtectionSettings read = store.resolve(ProtectionScope.forSite("acme"));
        assertTrue(read.honeypotEnabled());
        assertTrue(read.captcha().enabled());
        assertEquals("recaptcha-v3", read.captcha().provider());
        assertEquals("site-key-123", read.captcha().siteKey());
        assertEquals("super-secret-value", read.captcha().secretKey(), "the secret decrypts back to plaintext");
        assertEquals(0.7, read.captcha().scoreThreshold());
    }

    @Test
    void anAbsentPerSiteFileYieldsDefaults(@TempDir Path root) {
        ProtectionConfigStore store =
                new ProtectionConfigStore(new ProtectionProperties(), layout(root), new YamlStore(), fakeCipher());
        ProtectionSettings s = store.resolve(ProtectionScope.forSite("no-such-site"));
        assertEquals(ProtectionSettings.defaults(), s, "absent file → defaults (fail-safe)");
    }

    @Test
    void aSiteLessTenantScopeYieldsDefaults(@TempDir Path root) {
        ProtectionConfigStore store =
                new ProtectionConfigStore(new ProtectionProperties(), layout(root), new YamlStore(), fakeCipher());
        // forSite(null) is a site-less tenant scope (unresolvable site) → defaults, never another site's config.
        assertEquals(ProtectionSettings.defaults(), store.resolve(ProtectionScope.forSite(null)));
    }

    @Test
    void aCorruptPerSiteFileDegradesToDefaults(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        Path file = layout.sitePluginConfigFile("broken", "protection");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "this: [is: not: valid: yaml: {{{");
        ProtectionConfigStore store =
                new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), fakeCipher());
        assertEquals(ProtectionSettings.defaults(), store.resolve(ProtectionScope.forSite("broken")),
                "a hand-corrupted file must not 500 the login — degrade to defaults");
    }

    @Test
    void savingASecretWithoutAnAvailableCipherFailsLoudly(@TempDir Path root) {
        SecretCipher unavailable = new SecretCipher() {
            @Override public boolean isAvailable() { return false; }
            @Override public String encrypt(String plaintext) { throw new IllegalStateException("no key"); }
            @Override public String decrypt(String value) { return value; }
            @Override public boolean isEncrypted(String value) { return value != null && value.startsWith("ENC("); }
        };
        ProtectionConfigStore store =
                new ProtectionConfigStore(new ProtectionProperties(), layout(root), new YamlStore(), unavailable);
        ProtectionSettings withSecret = new ProtectionSettings(true, 4, 60, 120,
                new ProtectionSettings.Captcha(true, "recaptcha-v2", "site", "a-secret", 0.5));
        // A secret must never be persisted in the clear: no key → the save fails rather than writing plaintext.
        assertThrows(IllegalStateException.class, () -> store.savePerSite("acme", withSecret));
    }

    @Test
    void aBlankSecretIsStoredBlankNotEncrypted(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        ProtectionConfigStore store =
                new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), fakeCipher());
        ProtectionSettings noSecret = new ProtectionSettings(true, 4, 60, 120,
                new ProtectionSettings.Captcha(false, "recaptcha-v2", "", "", 0.5));
        store.savePerSite("acme", noSecret);
        String onDisk = Files.readString(layout.sitePluginConfigFile("acme", "protection"));
        assertFalse(onDisk.contains("ENC("), "a blank secret is stored blank, not encrypted");
    }

    // --- operator rescue: disable a site's login CAPTCHA from the app console -------------------------

    @Test
    void disableSiteCaptchaTurnsItOffAndPreservesTheStoredKeys(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        ProtectionConfigStore store =
                new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), fakeCipher());
        store.savePerSite("acme", new ProtectionSettings(true, 4, 60, 120,
                new ProtectionSettings.Captcha(true, "recaptcha-v2", "site-key-abc", "top-secret", 0.5)));
        assertTrue(store.siteCaptchaEnabled("acme"), "captcha starts enabled");

        assertTrue(store.disableSiteCaptcha("acme"), "a change was written");

        assertFalse(store.siteCaptchaEnabled("acme"), "captcha is now off");
        ProtectionSettings read = store.resolve(ProtectionScope.forSite("acme"));
        assertFalse(read.captcha().enabled());
        assertEquals("recaptcha-v2", read.captcha().provider(), "the provider is preserved");
        assertEquals("site-key-abc", read.captcha().siteKey(), "the site key is preserved");
        assertEquals("top-secret", read.captcha().secretKey(), "the secret is preserved (decrypts back), not wiped");
        String onDisk = Files.readString(layout.sitePluginConfigFile("acme", "protection"));
        assertTrue(onDisk.contains("ENC("), "the secret stays encrypted on disk");
        assertFalse(onDisk.contains("top-secret"), "the plaintext secret is never written");
    }

    @Test
    void disableSiteCaptchaWorksWithoutAnEncryptionKey(@TempDir Path root) throws IOException {
        // The rescue must not require a cipher: the ENC(...) secret is carried through untouched. Seed a file that
        // has an encrypted secret, then disable with an UNAVAILABLE cipher and confirm it still succeeds.
        StorageLayout layout = layout(root);
        new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), fakeCipher())
                .savePerSite("acme", new ProtectionSettings(true, 0, 0, 0,
                        new ProtectionSettings.Captcha(true, "recaptcha-v2", "k", "s", 0.5)));
        SecretCipher unavailable = new SecretCipher() {
            @Override public boolean isAvailable() { return false; }
            @Override public String encrypt(String plaintext) { throw new IllegalStateException("no key"); }
            @Override public String decrypt(String value) { return value; }
            @Override public boolean isEncrypted(String value) { return value != null && value.startsWith("ENC("); }
        };
        ProtectionConfigStore noKey =
                new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), unavailable);
        assertTrue(noKey.disableSiteCaptcha("acme"), "the rescue succeeds even with no encryption key configured");
        assertFalse(noKey.siteCaptchaEnabled("acme"), "captcha is off");
    }

    @Test
    void disableSiteCaptchaIsANoOpWhenAbsentOrAlreadyOff(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        ProtectionConfigStore store =
                new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), fakeCipher());
        assertFalse(store.disableSiteCaptcha("no-such-site"), "nothing to disable when no config exists");
        store.savePerSite("acme", new ProtectionSettings(true, 0, 0, 0,
                new ProtectionSettings.Captcha(false, "recaptcha-v2", "k", "", 0.5)));
        assertFalse(store.siteCaptchaEnabled("acme"), "captcha is already off");
        assertFalse(store.disableSiteCaptcha("acme"), "no change when captcha is already off");
    }

    // --- a stored secret this server cannot decrypt ---------------------------------------------------

    /** The kernel's own cipher; {@code null} is a server without a key. */
    private static SecretCipher kernelCipher(String key) {
        mx.quest.runway.security.RunwaySecurityProperties security =
                new mx.quest.runway.security.RunwaySecurityProperties();
        security.setSecretKey(key);
        return new mx.quest.runway.crypto.AesGcmSecretCipher(security);
    }

    private static final String KEY = "protection-store-test-key-0123456789abcdef";

    private static ProtectionConfigStore store(StorageLayout layout, SecretCipher cipher) {
        return new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), cipher);
    }

    private static ProtectionOperations operations(ProtectionConfigStore store) {
        return new ProtectionOperations(mock(OperationGuard.class), store, mock(IpBlocklist.class),
                mock(TokenBucketRateLimiter.class), mock(mx.quest.runway.log.AppActivityLog.class),
                mock(mx.quest.runway.log.SiteLogService.class));
    }

    private static final mx.quest.runway.ops.Caller OPERATOR = caller(Realm.APPLICATION, null);
    private static final mx.quest.runway.ops.Caller SITE_MANAGER = caller(Realm.TENANT, "acme");

    private static mx.quest.runway.ops.Caller caller(Realm realm, String siteId) {
        return mx.quest.runway.ops.Caller.person(new mx.quest.runway.security.RunwayUserDetails(
                new mx.quest.runway.security.User("p1", "p", "", "P", "", true, false, realm, java.util.Set.of(),
                        List.of())), siteId);
    }

    private static ProtectionOperations.Change change(Patch<Boolean> honeypot, Patch<Boolean> captchaOn,
                                                      Patch<String> secret) {
        return new ProtectionOperations.Change(honeypot, Patch.keep(), Patch.keep(), Patch.keep(), captchaOn,
                Patch.keep(), Patch.keep(), secret, Patch.keep());
    }

    private static String secretLine(Path file) throws IOException {
        return Files.readAllLines(file).stream().filter(l -> l.contains("secretKey")).findFirst().orElseThrow();
    }

    /**
     * On a server without the key, or with another one, the CAPTCHA counts as not configured, so nobody is asked
     * what cannot be checked; every other change is saved, the CAPTCHA switched off included; the stored secret stays
     * exactly as it is; and with the right key back it works again. For the platform and for a site.
     */
    @Test
    void aSecretThatCannotBeDecryptedIsInactiveAndIsKeptByEveryOtherChange(@TempDir Path root) throws IOException {
        for (String otherKey : new String[] {null, "another-key-entirely-0123456789abcdefgh"}) {
            String what = otherKey == null ? "no key" : "another key";
            StorageLayout layout = layout(root.resolve(what));
            ProtectionSettings on = new ProtectionSettings(true, 5, 300, 900,
                    new ProtectionSettings.Captcha(true, "recaptcha-v2", "site-key", "the-secret", 0.5));
            store(layout, kernelCipher(KEY)).saveApp(on);
            store(layout, kernelCipher(KEY)).savePerSite("acme", on);
            Path appFile = layout.pluginSettings().resolve(ProtectionConfigStore.APP_CONFIG_FILE);
            Path siteFile = layout.sitePluginConfigFile("acme", "protection");
            String appSecret = secretLine(appFile);
            String siteSecret = secretLine(siteFile);
            assertTrue(appSecret.contains("ENC(") && siteSecret.contains("ENC("));

            ProtectionConfigStore store = store(layout, kernelCipher(otherKey));
            assertFalse(store.appSettings().captcha().active(), what + ": the operator sign-in asks nothing");
            assertEquals("", store.appSettings().captcha().secretKey(), what);
            assertFalse(store.perSiteSettings("acme").captcha().active(), what + ": nor does the site's");
            ProtectionOperations operations = operations(store);
            assertFalse(operations.app(OPERATOR).captcha().secretSet(), what);

            operations.updateApp(OPERATOR, change(Patch.of(false), Patch.keep(), Patch.keep()), Mode.APPLY);
            operations.updateApp(OPERATOR, change(Patch.keep(), Patch.of(false), Patch.of("")), Mode.APPLY);
            operations.updateSite(SITE_MANAGER, "acme", change(Patch.of(false), Patch.of(false), Patch.of(null)),
                    Mode.APPLY);
            assertFalse(store.appSettings().honeypotEnabled(), what);
            assertFalse(store.appSettings().captcha().enabled(), what + ": the CAPTCHA can be switched off");
            assertFalse(store.siteCaptchaEnabled("acme"), what);
            assertEquals(appSecret, secretLine(appFile), what + ": the platform's stored secret is untouched");
            assertEquals(siteSecret, secretLine(siteFile), what + ": and the site's");

            ProtectionConfigStore restored = store(layout, kernelCipher(KEY));
            assertEquals("the-secret", restored.appSettings().captcha().secretKey(), what);
            assertEquals("the-secret", restored.perSiteSettings("acme").captcha().secretKey(), what);
        }
    }

    @Test
    void aNewSecretStillNeedsAKeyAndReplacesOneThatCannotBeDecrypted(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        store(layout, kernelCipher(KEY)).saveApp(new ProtectionSettings(true, 5, 300, 900,
                new ProtectionSettings.Captcha(true, "recaptcha-v2", "site-key", "old", 0.5)));
        ProtectionOperations.Change newSecret = change(Patch.keep(), Patch.keep(), Patch.of("new"));
        ProtectionOperations keyless = operations(store(layout, kernelCipher(null)));
        assertEquals("settings.no-secret-key", assertThrows(OperationException.class,
                () -> keyless.updateApp(OPERATOR, newSecret, Mode.APPLY)).code());

        String other = "another-key-entirely-0123456789abcdefgh";
        ProtectionConfigStore changed = store(layout, kernelCipher(other));
        operations(changed).updateApp(OPERATOR, newSecret, Mode.APPLY);
        assertTrue(changed.appSettings().captcha().active());
        assertEquals("new", store(layout, kernelCipher(other)).appSettings().captcha().secretKey());
    }

    /** A decryptable secret is not re-encrypted by an unrelated change, and one written in the clear is encrypted. */
    @Test
    void anUnrelatedChangeWritesTheStoredSecretBackAsItIs(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        Path file = layout.pluginSettings().resolve(ProtectionConfigStore.APP_CONFIG_FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "captcha: { enabled: true, siteKey: k, secretKey: by-hand }\n");
        ProtectionConfigStore store = store(layout, kernelCipher(KEY));
        assertTrue(store.appSettings().captcha().active());
        store.updateApp(s -> s);
        String encrypted = secretLine(file);
        assertTrue(encrypted.contains("ENC("), encrypted);
        store.updateApp(s -> s);
        assertEquals(encrypted, secretLine(file), "a fresh encryption would differ");
        assertEquals("by-hand", store.appSettings().captcha().secretKey());
    }

    // --- lockout values that no change would accept ---------------------------------------------------

    @Test
    void aStoredLockoutAboveItsRangeIsBroughtDownAndOneBelowKeepsWorking(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        Path file = layout.pluginSettings().resolve(ProtectionConfigStore.APP_CONFIG_FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "maxAttempts: 2147483647\nwindowSeconds: 2147483647\nlockoutSeconds: 2147483647\n");
        ProtectionConfigStore store = store(layout, fakeCipher());
        assertEquals(List.of(100, 86_400, 86_400), lockout(store.appSettings()));
        operations(store).updateApp(OPERATOR, change(Patch.of(false), Patch.keep(), Patch.keep()), Mode.APPLY);
        assertTrue(Files.readString(file).contains("maxAttempts: 100"), "and saved so by the next change");

        Files.writeString(file, "maxAttempts: 1\nwindowSeconds: 5\n");
        ProtectionConfigStore strict = store(layout, fakeCipher());
        assertEquals(List.of(1, 5, 900), lockout(strict.appSettings()));
        // A console save names every field, so the value in force must pass; another one below the range must not.
        ProtectionOperations operations = operations(strict);
        ProtectionOperations.Change same = new ProtectionOperations.Change(Patch.of(false), Patch.of(1), Patch.of(5),
                Patch.of(900), Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep());
        assertEquals(1, operations.updateApp(OPERATOR, same, Mode.APPLY).maxAttempts());
        ProtectionOperations.Change two = new ProtectionOperations.Change(Patch.keep(), Patch.of(2), Patch.keep(),
                Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep());
        assertEquals("protection.invalid-lockout", assertThrows(OperationException.class,
                () -> operations.updateApp(OPERATOR, two, Mode.APPLY)).code());

        ProtectionProperties properties = new ProtectionProperties();
        properties.getLogin().setLockoutSeconds(Long.MAX_VALUE);
        assertEquals(86_400, new ProtectionConfigStore(properties, layout(root.resolve("fresh")), new YamlStore(),
                fakeCipher()).appSettings().lockoutSeconds(), "from the properties too");
    }

    private static List<Integer> lockout(ProtectionSettings s) {
        return List.of(s.maxAttempts(), s.windowSeconds(), s.lockoutSeconds());
    }

    // --- two nodes over one folder --------------------------------------------------------------------

    @Test
    void aChangeOnOneNodeKeepsAnotherNodesAndReachesItWithinSeconds(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        long[] nanos = {0};
        ProtectionConfigStore a = new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(),
                fakeCipher(), () -> nanos[0]);
        ProtectionConfigStore b = new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(),
                fakeCipher(), () -> nanos[0]);
        a.updateApp(s -> new ProtectionSettings(s.honeypotEnabled(), s.maxAttempts(), s.windowSeconds(),
                s.lockoutSeconds(), new ProtectionSettings.Captcha(true, "recaptcha-v2", "k", "s", 0.5)));
        assertFalse(b.appSettings().captcha().enabled(), "b has not looked yet");
        operations(b).updateApp(OPERATOR, change(Patch.of(false), Patch.keep(), Patch.keep()), Mode.APPLY);

        ProtectionSettings stored = store(layout, fakeCipher()).appSettings();
        assertTrue(stored.captcha().active(), "a's change is still in the file");
        assertFalse(stored.honeypotEnabled(), "with b's");
        assertTrue(b.appSettings().captcha().active(), "b took it over as the base of its own");
        assertTrue(a.appSettings().honeypotEnabled(), "a has not looked yet");
        nanos[0] += FileWatch.INTERVAL_SECONDS * 1_000_000_000L;
        assertFalse(a.appSettings().honeypotEnabled());

        Files.writeString(layout.pluginSettings().resolve(ProtectionConfigStore.APP_CONFIG_FILE), "captcha: [[[");
        nanos[0] += FileWatch.INTERVAL_SECONDS * 1_000_000_000L;
        assertTrue(a.appSettings().captcha().active(), "a broken file changes nothing");
        Files.delete(layout.pluginSettings().resolve(ProtectionConfigStore.APP_CONFIG_FILE));
        nanos[0] += FileWatch.INTERVAL_SECONDS * 1_000_000_000L;
        assertTrue(a.appSettings().captcha().active(), "nor does a missing one");
    }

    // --- a file that is malformed, and one that cannot be read ----------------------------------------

    private static List<Path> setAside(Path file) throws IOException {
        try (var files = Files.list(file.getParent())) {
            return files.filter(f -> YamlStore.isSetAside(f.getFileName().toString())).toList();
        }
    }

    /**
     * A malformed file, the platform's or a site's, is repaired by the next save, which only an administrator
     * without access to the server's files can do; what it held, a secret included, is kept beside it, and the log
     * says so without showing the content.
     */
    @Test
    void aSaveRepairsAMalformedFileAndKeepsWhatItHeld(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        Path appFile = layout.pluginSettings().resolve(ProtectionConfigStore.APP_CONFIG_FILE);
        Path siteFile = layout.sitePluginConfigFile("acme", "protection");
        String malformed = "honeypotEnabled: true\ncaptcha:\n  secretKey: \"rescue-me\n";
        for (Path file : List.of(appFile, siteFile)) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, malformed);
        }
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ProtectionConfigStore.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> log =
                new ch.qos.logback.core.read.ListAppender<>();
        log.start();
        logger.addAppender(log);
        try {
            ProtectionConfigStore store = store(layout, kernelCipher(KEY));
            ProtectionOperations operations = operations(store);
            operations.updateApp(OPERATOR, change(Patch.of(false), Patch.keep(), Patch.keep()), Mode.APPLY);
            operations.updateSite(SITE_MANAGER, "acme", change(Patch.of(false), Patch.keep(), Patch.keep()),
                    Mode.APPLY);
        } finally {
            logger.detachAppender(log);
        }
        ProtectionConfigStore restarted = store(layout, kernelCipher(KEY));
        assertFalse(restarted.appSettings().honeypotEnabled());
        assertFalse(restarted.perSiteSettings("acme").honeypotEnabled());
        for (Path file : List.of(appFile, siteFile)) {
            assertEquals(1, setAside(file).size(), file.toString());
            Path kept = setAside(file).get(0);
            assertEquals(malformed, Files.readString(kept));
            assertTrue(log.list.stream().anyMatch(e -> e.getFormattedMessage().contains(file.toString())
                    && e.getFormattedMessage().contains(kept.getFileName().toString())), "the log says where");
        }
        assertTrue(log.list.stream().noneMatch(e -> e.getFormattedMessage().contains("rescue-me")),
                () -> "the log must not show a secret: " + log.list);
    }

    /** A file that cannot be read is refused, not replaced, with its name in the log; and it is tried again. */
    @Test
    void aSaveIsRefusedOverAFileThatCannotBeRead(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        ProtectionSettings saved = new ProtectionSettings(false, 7, 300, 900,
                new ProtectionSettings.Captcha(true, "recaptcha-v2", "k", "the-secret", 0.5));
        store(layout, fakeCipher()).saveApp(saved);
        store(layout, fakeCipher()).savePerSite("acme", saved);
        Path appFile = layout.pluginSettings().resolve(ProtectionConfigStore.APP_CONFIG_FILE);
        Path siteFile = layout.sitePluginConfigFile("acme", "protection");
        List<String> before = List.of(Files.readString(appFile), Files.readString(siteFile));

        boolean[] fails = {true};
        long[] nanos = {0};
        YamlStore yaml = org.mockito.Mockito.spy(new YamlStore());
        org.mockito.Mockito.doAnswer(call -> {
            if (fails[0]) {
                throw new java.nio.file.AccessDeniedException(call.getArgument(0).toString());
            }
            return call.callRealMethod();
        }).when(yaml).read(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ProtectionConfigStore.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> log =
                new ch.qos.logback.core.read.ListAppender<>();
        log.start();
        logger.addAppender(log);
        ProtectionConfigStore store;
        try {
            store = new ProtectionConfigStore(new ProtectionProperties(), layout, yaml, fakeCipher(), () -> nanos[0]);
            ProtectionOperations operations = operations(store);
            ProtectionOperations.Change off = change(Patch.of(true), Patch.keep(), Patch.keep());
            assertEquals("protection.save-failed", assertThrows(OperationException.class,
                    () -> operations.updateApp(OPERATOR, off, Mode.APPLY)).code());
            assertEquals("protection.save-failed", assertThrows(OperationException.class,
                    () -> operations.updateSite(SITE_MANAGER, "acme", off, Mode.APPLY)).code());
        } finally {
            logger.detachAppender(log);
        }
        for (Path file : List.of(appFile, siteFile)) {
            assertTrue(log.list.stream().anyMatch(e -> e.getFormattedMessage().startsWith("could not save")
                    && e.getFormattedMessage().contains(file.toString())
                    && e.getFormattedMessage().contains("AccessDenied")), "the log says why: " + file);
            assertTrue(setAside(file).isEmpty());
        }
        assertEquals(before, List.of(Files.readString(appFile), Files.readString(siteFile)));

        assertEquals(5, store.appSettings().maxAttempts(), "started without the file");
        ProtectionConfigStore untouched = new ProtectionConfigStore(new ProtectionProperties(), layout, yaml,
                fakeCipher(), () -> nanos[0]);
        fails[0] = false;
        nanos[0] += FileWatch.INTERVAL_SECONDS * 1_000_000_000L;
        assertEquals(7, store.appSettings().maxAttempts(), "read once it can be, though it did not change");
        assertEquals(7, untouched.appSettings().maxAttempts(), "also where nobody tried to save");
        fails[0] = true;
        Files.setLastModifiedTime(appFile, java.nio.file.attribute.FileTime.fromMillis(1));
        nanos[0] += FileWatch.INTERVAL_SECONDS * 1_000_000_000L;
        assertEquals(7, store.appSettings().maxAttempts());
        Files.writeString(appFile, "maxAttempts: 9\n");
        Files.setLastModifiedTime(appFile, java.nio.file.attribute.FileTime.fromMillis(2));
        nanos[0] += FileWatch.INTERVAL_SECONDS * 1_000_000_000L;
        assertEquals(7, store.appSettings().maxAttempts(), "still unreadable");
        fails[0] = false;
        nanos[0] += FileWatch.INTERVAL_SECONDS * 1_000_000_000L;
        assertEquals(9, store.appSettings().maxAttempts(), "and again while running");
    }

    /** What a hand-written file leaves out has its documented default: the honeypot on, the score 0.5. */
    @Test
    void aFieldAFileLeavesOutHasItsDefault(@TempDir Path root) throws IOException {
        StorageLayout layout = layout(root);
        Path appFile = layout.pluginSettings().resolve(ProtectionConfigStore.APP_CONFIG_FILE);
        Path siteFile = layout.sitePluginConfigFile("acme", "protection");
        for (Path file : List.of(appFile, siteFile)) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, "captcha:\n  siteKey: k\n");
        }
        ProtectionConfigStore store = store(layout, fakeCipher());
        ProtectionSettings expected = new ProtectionSettings(true, 5, 300, 900,
                new ProtectionSettings.Captcha(false, "recaptcha-v2", "k", "", 0.5));
        assertEquals(expected, store.appSettings());
        assertEquals(expected, store.perSiteSettings("acme"));
    }
}
