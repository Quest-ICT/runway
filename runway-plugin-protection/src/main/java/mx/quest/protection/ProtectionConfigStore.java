package mx.quest.protection;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import mx.quest.runway.crypto.SecretCipher;
import mx.quest.runway.security.ProtectionScope;
import mx.quest.runway.storage.MalformedYamlException;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves and persists a {@link ProtectionScope}'s {@link ProtectionSettings} — the plugin's per-scope config
 * engine backing the {@link LoginFormPolicyGuard} and the {@link SlidingWindowLoginGate} lockout, and the
 * dedicated app-level and per-site protection screens.
 *
 * <p>Two scopes, two backing stores:
 * <ul>
 *   <li><b>Application</b> — held in a live in-memory snapshot ({@link #app}), <b>seeded at construction</b>
 *       from the plugin's own file {@code external/plugin-settings/protection-app.yml} if present (a previous save
 *       is authoritative), else from the app-level {@link ProtectionProperties}
 *       ({@code runway.plugin.protection.login.*}, so a fresh install honors the operator's config file /
 *       plugin-settings). {@link #saveApp} replaces the snapshot <b>and</b> persists the file, so a change applies
 *       <b>immediately</b>: the login gate and form guard read {@link #appSettings()} fresh on every check — no
 *       restart. Another node's save is taken over within seconds ({@link FileWatch}). The captcha secret is stored
 *       {@code ENC(...)} in that file.</li>
 *   <li><b>Per-site</b> — the tenant-owned file {@code sites/<id>/plugins/protection.yml}, so this
 *       plugin-GENERATED tenant data travels in the site's backup (the self-containment rule). Read via
 *       {@link YamlStore}; written by {@link #savePerSite}, which <b>encrypts the captcha secret</b>
 *       ({@code ENC(...)}) with {@link SecretCipher} before it touches disk.</li>
 * </ul>
 *
 * <p><b>One writer at a time.</b> Every write of a scope runs under that scope's lock (one for the application,
 * one per site), and {@link #updateApp} and {@link #updatePerSite} read, change and write inside it, so two partial
 * changes made at the same moment both survive instead of the second silently undoing the first. The base of every
 * change is the stored file, so a node never writes an old copy over another node's change.
 *
 * <p><b>Fail-safe.</b> A missing file, an unresolvable site, a decryption/IO/parse fault — any of these degrades
 * to {@link ProtectionSettings#defaults()} and logs, never throwing out of {@link #resolve}: a store fault must
 * never lock every user out or 500 a login. The stored captcha secret is decrypted into the returned settings so
 * the {@link LoginFormPolicyGuard} receives plaintext at verification time and the secret never leaves the server. A
 * secret that cannot be decrypted (no encryption key, or another one) reads as blank, so its CAPTCHA counts as not
 * configured and is not asked; the stored form is kept, and works again once the right key is back.
 */
public class ProtectionConfigStore {

    private static final Logger log = LoggerFactory.getLogger(ProtectionConfigStore.class);

    /** The plugin-owned app-scope config filename, alongside the per-plugin settings (survives upgrade/uninstall). */
    static final String APP_CONFIG_FILE = "protection-app.yml";

    private final ProtectionProperties appProperties;
    private final StorageLayout layout;
    private final YamlStore yaml;
    private final SecretCipher cipher;

    /**
     * The live app-scope settings and their secret as stored. Seeded at construction (file if present, else
     * properties) and swapped atomically by {@link #updateApp} and by a changed file, so {@link #appSettings()} —
     * called fresh by the gate/guard on every check — reflects a save with no restart.
     */
    private volatile AppState app;

    /** Held by every change of {@link #app}. */
    private final ReentrantLock appLock = new ReentrantLock();
    private final FileWatch appWatch;
    /** The version of the file {@link #app} was read from; {@code null} to read it at the next look. */
    private FileWatch.Stamp appStamp;
    /** Set while the file cannot be read, so the log says so once. */
    private boolean appUnreadable;

    /**
     * @param settings     the settings in the form the verifier consumes (plaintext secret, blank when the stored
     *                     one cannot be decrypted)
     * @param storedSecret the secret as it is in the file, normally {@code ENC(...)}
     */
    private record AppState(ProtectionSettings settings, String storedSecret) {
    }

    /** One lock per site, held by every write of that site's file. */
    private final ConcurrentHashMap<String, Object> siteLocks = new ConcurrentHashMap<>();

    public ProtectionConfigStore(ProtectionProperties appProperties, StorageLayout layout, YamlStore yaml,
                                 SecretCipher cipher) {
        this(appProperties, layout, yaml, cipher, System::nanoTime);
    }

    /** As above, with the monotonic clock of the look at the file, for tests. */
    ProtectionConfigStore(ProtectionProperties appProperties, StorageLayout layout, YamlStore yaml,
                          SecretCipher cipher, LongSupplier nanoTime) {
        this.appProperties = appProperties;
        this.layout = layout;
        this.yaml = yaml;
        this.cipher = cipher;
        this.appWatch = new FileWatch(nanoTime);
        this.app = seedAppSettings();
    }

    /**
     * The effective settings governing {@code scope}: the live app snapshot for an {@code APPLICATION} scope,
     * the per-site file for a resolved {@code TENANT} scope, else {@link ProtectionSettings#defaults()}. Never
     * throws — every fault degrades to defaults (fail-safe).
     */
    public ProtectionSettings resolve(ProtectionScope scope) {
        if (scope == null) {
            return ProtectionSettings.defaults();
        }
        return switch (scope.realm()) {
            case APPLICATION -> appSettings();
            case TENANT -> scope.resolvedSiteId().map(this::perSiteSettings).orElseGet(ProtectionSettings::defaults);
        };
    }

    /**
     * The live app-realm settings (the current in-memory snapshot, with the captcha secret as plaintext). Read
     * fresh by the login gate / form guard on every check, and by the app screen to pre-fill its form — so a
     * {@link #saveApp} takes effect on the very next login attempt without a restart. Every few seconds it also looks
     * whether another node saved the file, and takes its settings over. Never {@code null}.
     */
    public ProtectionSettings appSettings() {
        if (appWatch.due() && appLock.tryLock()) {
            try {
                readBackApp(false);
            } catch (IOException e) {
                if (!appUnreadable) { // said once, though every look tries again
                    log.warn("could not read app protection config {} — keeping the settings in force: {}",
                            APP_CONFIG_FILE, e.toString());
                }
                appUnreadable = true;
            } finally {
                appLock.unlock();
            }
        }
        return app.settings();
    }

    /**
     * Replaces the app-scope settings and persists them to {@code external/plugin-settings/protection-app.yml}. The
     * in-memory snapshot is swapped so the change applies immediately. The captcha secret is stored as
     * {@link #updateApp} says.
     *
     * @throws IOException           if the file cannot be written
     * @throws IllegalStateException if a new captcha secret is submitted but no encryption key is configured
     */
    public void saveApp(ProtectionSettings settings) throws IOException {
        updateApp(before -> settings);
    }

    /**
     * Changes the app-scope settings atomically: {@code change} receives the settings as stored now (another node's
     * save included) and returns the new ones, which are saved and put in force, all under the app scope's lock. A
     * refusal thrown by {@code change} leaves everything as it was.
     *
     * <p><b>The secret.</b> A new captcha secret is encrypted, which needs an encryption key. When {@code change}
     * leaves the secret as it received it, the stored form is written back untouched: an unrelated change needs no
     * key, and never loses a secret this server cannot decrypt at the moment.
     *
     * <p><b>A malformed file</b> is repaired: the change starts from the settings in force and replaces the file, a
     * copy of which is kept beside it ({@link YamlStore#setAside}). A file that cannot be read at all is never
     * written over: the change is refused.
     *
     * @return the settings before and after the change
     * @throws IOException           if the file cannot be read or written
     * @throws IllegalStateException if a new captcha secret is submitted but no encryption key is configured
     */
    public Update updateApp(UnaryOperator<ProtectionSettings> change) throws IOException {
        Path file = appConfigFile();
        appLock.lock();
        try {
            boolean malformed = readBackApp(true);
            AppState state = app;
            ProtectionSettings before = state.settings();
            ProtectionSettings after = change.apply(before);
            String secret = secretToStore(before.captcha(), after.captcha(), state.storedSecret());
            keepMalformed(file, malformed);
            yaml.write(file, new StoredProtection(after.honeypotEnabled(), after.maxAttempts(),
                    after.windowSeconds(), after.lockoutSeconds(), toStoredCaptcha(after.captcha(), secret)));
            app = new AppState(after, secret);
            appStamp = null; // read back at the next look, so another node's save right after this one is not missed
            log.info("saved app protection config ({} captcha secret)", secret.isBlank() ? "no" : "with a");
            return new Update(before, after);
        } catch (IOException failed) {
            log.warn("could not save the platform's protection settings to {}: {}", file, failed.toString());
            throw failed;
        } finally {
            appLock.unlock();
        }
    }

    /** Before a save replaces a malformed file: keeps a copy, and says where it is. */
    private void keepMalformed(Path file, boolean malformed) throws IOException {
        if (malformed) {
            log.warn("{} is malformed and is replaced by this save; what it held is kept in {}", file,
                    yaml.setAside(file).getFileName());
        }
    }

    /**
     * Changes a site's settings atomically, as {@link #updateApp} does for the app scope, under that site's lock.
     *
     * @return the settings before and after the change
     * @throws IOException           if the file cannot be read or written
     * @throws IllegalStateException if a new captcha secret is submitted but no encryption key is configured
     */
    public Update updatePerSite(String siteId, UnaryOperator<ProtectionSettings> change) throws IOException {
        Path file = layout.sitePluginConfigFile(siteId, "protection"); // traversal-safe
        try {
            synchronized (siteLock(siteId)) {
                StoredSiteProtection stored = null;
                boolean malformed = false;
                try {
                    stored = yaml.read(file, StoredSiteProtection.class).orElse(null);
                } catch (MalformedYamlException e) {
                    malformed = true; // the site runs on the defaults, so the change starts from them
                    log.warn("could not read per-site protection config {}: {}", file, e.getMessage());
                }
                ProtectionSettings before = stored == null ? ProtectionSettings.defaults()
                        : stored.toSettings(this::decryptQuietly);
                String storedSecret = stored == null || stored.getCaptcha() == null ? ""
                        : stored.getCaptcha().getSecretKey();
                ProtectionSettings after = change.apply(before);
                String secret = secretToStore(before.captcha(), after.captcha(), storedSecret);
                // Honeypot and captcha only: the per-IP lockout is an application-scope platform floor
                // (SlidingWindowLoginGate reads the app settings), so a per-site value would never take effect.
                keepMalformed(file, malformed);
                yaml.write(file, new StoredSiteProtection(after.honeypotEnabled(),
                        toStoredCaptcha(after.captcha(), secret)));
                log.info("saved per-site protection config for site '{}' ({} captcha secret)", siteId,
                        secret.isBlank() ? "no" : "with a");
                return new Update(before, after);
            }
        } catch (IOException failed) {
            log.warn("could not save the protection settings of site '{}' to {}: {}", siteId, file, failed.toString());
            throw failed;
        }
    }

    /**
     * An applied change.
     *
     * @param before the settings in force before it
     * @param after  the settings it saved
     */
    public record Update(ProtectionSettings before, ProtectionSettings after) {
    }

    /**
     * The per-site settings from {@code sites/<id>/plugins/protection.yml}, or {@link ProtectionSettings#defaults()}
     * when the file is absent or unreadable. The stored captcha secret ({@code ENC(...)}) is decrypted into the
     * returned record.
     */
    public ProtectionSettings perSiteSettings(String siteId) {
        StoredSiteProtection stored = readPerSite(siteId).orElse(null);
        if (stored == null) {
            return ProtectionSettings.defaults();
        }
        return stored.toSettings(this::decryptQuietly);
    }

    /**
     * Writes {@code settings} for a site, its captcha secret stored as {@link #updateApp} says.
     *
     * @throws IOException           if the file cannot be read or written
     * @throws IllegalStateException if a new captcha secret is submitted but no encryption key is configured
     */
    public void savePerSite(String siteId, ProtectionSettings settings) throws IOException {
        updatePerSite(siteId, before -> settings);
    }

    /**
     * Whether a site's login CAPTCHA is switched on — the stored enable flag (the keys may still be invalid). Reads
     * the raw stored file, so it needs no encryption key. Drives the app Sites screen's rescue affordance.
     */
    public boolean siteCaptchaEnabled(String siteId) {
        return readPerSite(siteId).map(s -> s.getCaptcha() != null && s.getCaptcha().isEnabled()).orElse(false);
    }

    /**
     * Force a site's login CAPTCHA off — an application-operator rescue for a tenant locked out of its console by a
     * broken CAPTCHA. Preserves the stored provider and keys (the secret is carried through in its {@code ENC(...)}
     * form, so no encryption key is required) and every other setting (the honeypot); a no-op when the site has no
     * protection config or its CAPTCHA is already off. Applies without a restart (the per-site config is read fresh
     * on the next login).
     *
     * @return {@code true} if a change was written, {@code false} if there was nothing to disable
     * @throws IOException if the file cannot be rewritten
     */
    public boolean disableSiteCaptcha(String siteId) throws IOException {
        synchronized (siteLock(siteId)) {
            StoredSiteProtection stored = readPerSite(siteId).orElse(null);
            if (stored == null || stored.getCaptcha() == null || !stored.getCaptcha().isEnabled()) {
                return false;
            }
            StoredProtection.StoredCaptcha c = stored.getCaptcha();
            // Rebuild with enabled=false, carrying the ENC(...) secret through untouched — no decrypt/encrypt
            // round-trip, so a rescue works even when no encryption key is configured.
            stored.setCaptcha(new StoredProtection.StoredCaptcha(false, c.getProvider(), c.getSiteKey(),
                    c.getSecretKey(), c.getScoreThreshold()));
            yaml.write(layout.sitePluginConfigFile(siteId, "protection"), stored); // traversal-safe
            log.info("app operator disabled login CAPTCHA for site '{}' (keys preserved)", siteId);
            return true;
        }
    }

    /** The lock of a site's file; a {@code null} id shares one lock (its save is refused by the layout anyway). */
    private Object siteLock(String siteId) {
        return siteLocks.computeIfAbsent(siteId == null ? "" : siteId, id -> new Object());
    }

    /** Whether the captcha secret can be stored (an encryption key is configured); false ⇒ the screen must warn. */
    public boolean secretStorable() {
        return cipher.isAvailable();
    }

    /**
     * The secret to write: the stored form as it is when the change left the secret alone, else the new one
     * encrypted (blank stays blank; a new secret without an available cipher fails loudly so it is never persisted
     * in the clear). A secret someone wrote into the file unencrypted is encrypted here once a key is configured.
     */
    private String secretToStore(ProtectionSettings.Captcha before, ProtectionSettings.Captcha after, String stored) {
        String was = before.secretKey() == null ? "" : before.secretKey();
        String now = after.secretKey() == null ? "" : after.secretKey();
        if (now.equals(was)) {
            String kept = stored == null ? "" : stored;
            return kept.isBlank() || cipher.isEncrypted(kept) || !cipher.isAvailable() ? kept : cipher.encrypt(kept);
        }
        if (now.isBlank()) {
            return "";
        }
        if (!cipher.isAvailable()) {
            throw new IllegalStateException("cannot store a captcha secret: no encryption key is configured "
                    + "(runway.security.secret-key)");
        }
        return cipher.encrypt(now);
    }

    private static StoredProtection.StoredCaptcha toStoredCaptcha(ProtectionSettings.Captcha c, String storedSecret) {
        return new StoredProtection.StoredCaptcha(c.enabled(), c.provider(), c.siteKey(), storedSecret,
                c.scoreThreshold());
    }

    /**
     * The startup seed for the app snapshot: the saved app-config file if present (a prior {@link #saveApp} is
     * authoritative), else the settings derived from {@link ProtectionProperties}. Never throws — a broken file
     * or a derivation fault degrades to the properties/defaults, so the plugin always boots with a working floor.
     */
    private AppState seedAppSettings() {
        appStamp = FileWatch.Stamp.of(appConfigFile());
        try {
            Optional<StoredProtection> saved = yaml.read(appConfigFile(), StoredProtection.class);
            if (saved.isPresent()) {
                warnIfLoginPropertiesAreIgnored();
                return state(saved.get());
            }
        } catch (MalformedYamlException e) {
            log.warn("could not read app protection config {} — seeding from properties: {}",
                    APP_CONFIG_FILE, e.getMessage());
        } catch (IOException | RuntimeException e) {
            appStamp = null; // it may become readable without changing: try again at the next look
            log.warn("could not read app protection config {} — seeding from properties until it can be read: {}",
                    APP_CONFIG_FILE, e.toString());
        }
        return new AppState(capped(appSettingsFromProperties()), appProperties.getLogin().getCaptcha().getSecretKey());
    }

    /**
     * Takes the stored file over when it changed since it was last read, or whenever {@code always}. An absent or
     * malformed file changes nothing: the settings in force stay. Called under {@link #appLock}.
     *
     * @return whether the file was read and is malformed
     * @throws IOException when the file exists but cannot be read, so that a change never writes over what it did
     *                     not see. The next look tries again: a file may become readable without changing
     */
    private boolean readBackApp(boolean always) throws IOException {
        FileWatch.Stamp current = FileWatch.Stamp.of(appConfigFile());
        if (current == null || (!always && current.equals(appStamp))) {
            return false;
        }
        appStamp = null;
        boolean malformed = false;
        try {
            yaml.read(appConfigFile(), StoredProtection.class).ifPresent(stored -> app = state(stored));
        } catch (MalformedYamlException e) {
            malformed = true;
            log.warn("could not read app protection config {} — keeping the settings in force: {}",
                    APP_CONFIG_FILE, e.getMessage());
        }
        appStamp = current;
        appUnreadable = false;
        return malformed;
    }

    private AppState state(StoredProtection stored) {
        return new AppState(capped(stored.toSettings(this::decryptQuietly)),
                stored.getCaptcha() == null ? "" : stored.getCaptcha().getSecretKey());
    }

    private static ProtectionSettings capped(ProtectionSettings settings) {
        ProtectionSettings capped = settings.capped();
        if (!capped.equals(settings)) {
            log.warn("the login lockout's stored values ({} attempts, {} s window, {} s lockout) are too high; "
                            + "using {}, {} s and {} s", settings.maxAttempts(), settings.windowSeconds(),
                    settings.lockoutSeconds(), capped.maxAttempts(), capped.windowSeconds(),
                    capped.lockoutSeconds());
        }
        return capped;
    }

    /**
     * The {@code runway.plugin.protection.login.*} properties only seed a fresh install: once the login-protection
     * panel has saved {@code protection-app.yml}, that file is what applies. Says so at startup when they are set
     * to anything but their defaults, so a value typed into {@code application.yml} is never silently ignored.
     */
    private void warnIfLoginPropertiesAreIgnored() {
        try {
            if (!appSettingsFromProperties(appProperties).equals(appSettingsFromProperties(new ProtectionProperties()))) {
                log.warn("runway.plugin.protection.login.* is set, but {} (saved from the console's login-protection "
                        + "panel) applies: those properties only seed a fresh install. Change the values on the "
                        + "panel, or remove the properties.", APP_CONFIG_FILE);
            }
        } catch (RuntimeException e) {
            log.debug("could not compare the login properties with their defaults: {}", e.toString());
        }
    }

    /** The app-scope settings derived from the bound {@link ProtectionProperties} (its captcha secret decrypted). */
    private ProtectionSettings appSettingsFromProperties() {
        return appSettingsFromProperties(appProperties);
    }

    private ProtectionSettings appSettingsFromProperties(ProtectionProperties properties) {
        try {
            ProtectionProperties.Login login = properties.getLogin();
            ProtectionProperties.Captcha c = login.getCaptcha();
            // The app-level secret binds as its stored (possibly ENC(...)) string; decrypt it to the plaintext the
            // CaptchaVerifier uses. Decryption is null/plaintext-tolerant, so a hand-written plaintext key still works.
            String secret = decryptQuietly(c.getSecretKey());
            ProtectionSettings.Captcha captcha = new ProtectionSettings.Captcha(
                    c.isEnabled(), c.getProvider(), c.getSiteKey(), secret, c.getScoreThreshold());
            return new ProtectionSettings(login.isHoneypotEnabled(), login.getMaxAttempts(),
                    Math.clamp(login.getWindowSeconds(), Integer.MIN_VALUE, Integer.MAX_VALUE),
                    Math.clamp(login.getLockoutSeconds(), Integer.MIN_VALUE, Integer.MAX_VALUE), captcha);
        } catch (RuntimeException e) {
            log.warn("could not derive app protection settings from properties — using defaults: {}", e.toString());
            return ProtectionSettings.defaults();
        }
    }

    /** The plugin-owned app-scope config file, under the UI-owned settings dir (outside the install dir). */
    private Path appConfigFile() {
        return layout.pluginSettings().resolve(APP_CONFIG_FILE);
    }

    private Optional<StoredSiteProtection> readPerSite(String siteId) {
        Path file;
        try {
            file = layout.sitePluginConfigFile(siteId, "protection"); // traversal-safe; throws on an unsafe id
        } catch (RuntimeException unsafeId) {
            log.warn("unsafe site id for protection config, using defaults: {}", unsafeId.toString());
            return Optional.empty();
        }
        try {
            return yaml.read(file, StoredSiteProtection.class);
        } catch (IOException | RuntimeException e) {
            // A hand-corrupted file must not 500 every login for the site — degrade to defaults and warn.
            log.warn("could not read per-site protection config {} — using defaults: {}", file, e.toString());
            return Optional.empty();
        }
    }

    /**
     * The plaintext of a stored secret: decrypted when it is {@code ENC(...)}, as it is when someone wrote it
     * unencrypted, and blank when it cannot be decrypted. Without a key the cipher hands an encrypted value back
     * unchanged, which must never pass for the secret itself.
     */
    private String decryptQuietly(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        if (!cipher.isEncrypted(value)) {
            return value;
        }
        String problem = "no encryption key is configured (runway.security.secret-key)";
        try {
            String plain = cipher.decrypt(value);
            if (plain != null && !cipher.isEncrypted(plain)) {
                return plain;
            }
        } catch (RuntimeException e) {
            problem = e.toString();
        }
        log.warn("could not decrypt a stored protection secret — treating captcha as unconfigured: {}", problem);
        return "";
    }
}
