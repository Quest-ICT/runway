package mx.quest.runway.plugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import mx.quest.runway.crypto.SecretCipher;
import mx.quest.runway.storage.AtomicFiles;
import mx.quest.runway.storage.OwnerOnlyFiles;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.Yaml;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.stereotype.Service;

/**
 * Reads, validates and writes the <b>app-level</b> plugin settings file
 * ({@code external/plugin-settings/<id>.yml}) generically from a plugin's declared {@code settings:} schema —
 * the plugin never sees the form. The file is loaded as a property source <b>above</b> the config at boot
 * (see {@code PluginContextInitializer}) and bound by the plugin's own {@code @ConfigurationProperties}; every
 * key sits under the {@code runway.plugin.<id>} prefix, so the schema key is the prefix <em>tail</em>.
 *
 * <p>Locked behaviours: values are typed-and-validated per {@link PluginSettingDef#type()} before anything is
 * written; <b>secret</b> values are stored encrypted ({@code ENC(...)} via {@link SecretCipher}) and the file
 * is {@code chmod 600} whenever it holds one; a blank <b>secret</b> field on resubmit <b>keeps</b> the existing
 * secret (you never have to retype it); and changes apply on the <b>next restart</b> (this writes the file, it
 * does not touch the live {@code Environment}) — {@link #pendingRestartKeys} surfaces that drift.
 */
@Service
public class PluginSettingsService {

    private static final Logger log = LoggerFactory.getLogger(PluginSettingsService.class);

    private final StorageLayout layout;
    private final SecretCipher cipher;
    private final PluginServerValues server;

    /** The form for a server that sets nothing itself (unit tests). */
    public PluginSettingsService(StorageLayout layout, SecretCipher cipher) {
        this(layout, cipher, null);
    }

    @Autowired
    public PluginSettingsService(StorageLayout layout, SecretCipher cipher, ConfigurableEnvironment environment) {
        this.layout = layout;
        this.cipher = cipher;
        this.server = new PluginServerValues(environment);
    }

    // ---- read for the form ------------------------------------------------------------------------------

    /**
     * The value of every schema setting and where it comes from, for rendering the form: the one in force once a
     * pending save applies. First what the server sets above the file (an environment variable), then the file, then
     * what the server sets below it ({@code application.yml}), then the declared default. A <b>secret</b> is never
     * echoed — {@link RenderedSetting#value()} is blank and {@link RenderedSetting#secretSet()} says whether there is
     * one (so the form shows "leave blank to keep").
     */
    public List<RenderedSetting> render(String pluginId, List<PluginSettingDef> schema) {
        Map<String, String> stored = readSubtree(pluginId);
        List<RenderedSetting> out = new ArrayList<>(schema.size());
        for (PluginSettingDef def : schema) {
            var above = server.above(pluginId, def);
            String value = above.map(PluginServerValues.Value::text).orElse(stored.get(def.key()));
            String source = above.map(PluginServerValues.Value::origin)
                    .orElse(value != null ? RenderedSetting.SAVED : RenderedSetting.DEFAULT);
            if (value == null) {
                var below = server.below(pluginId, def);
                value = below.map(PluginServerValues.Value::text).orElse(null);
                source = below.map(PluginServerValues.Value::origin).orElse(source);
            }
            if (SettingType.of(def.type()) == SettingType.SECRET) {
                out.add(new RenderedSetting(def, "", value != null && !value.isBlank(), source, above.isPresent()));
            } else {
                String shown = value != null ? value : asString(def.defaultValue());
                out.add(new RenderedSetting(def, shown == null ? "" : shown, false, source, above.isPresent()));
            }
        }
        return out;
    }

    // ---- save -------------------------------------------------------------------------------------------

    /**
     * Validates and writes every schema key (the complete key set, so the file masks any stray same-prefix
     * key), coercing each submitted value by type. A blank/absent non-secret falls back to its default; a
     * blank secret keeps the stored one. The file is written atomically and {@code chmod 600} if it holds any
     * secret. Throws {@link SettingValidationException} (a field error, never a 500) on a bad value, after
     * which nothing is written.
     *
     * <p>A blank secret is kept only while every setting it is {@linkplain PluginSettingDef#secretBoundTo() bound
     * to} keeps its value; when one changes, the stored secret is left out of the write ({@link SecretBindings}).
     *
     * @return the keys of the stored secrets this save removed because a bound setting changed (empty when none)
     */
    public List<String> save(String pluginId, List<PluginSettingDef> schema, Map<String, String> submitted) {
        return change(pluginId, schema, SettingSubmission.form(submitted), true);
    }

    /**
     * Applies {@code submission} as {@link #save} describes and, when {@code apply}, writes it. For a change that
     * names its settings, every declared key it leaves out stays exactly as the file has it: a stored value is
     * neither checked nor rewritten, and a key the file does not hold stays out of it (so a value set in
     * {@code application.yml} keeps applying). A form shows that value, so a field that posts it back is untouched too;
     * and it leaves alone a setting whose value the server sets above the file, which it shows locked. With
     * {@code apply} false every check runs and nothing is written.
     *
     * @return the keys of the stored secrets the change removes, or would remove, because a bound setting changes
     * @throws SettingValidationException naming the first refused value; nothing is written then
     * @throws ServerSecretException      when the server itself sets a secret bound to a setting that would change
     */
    public List<String> change(String pluginId, List<PluginSettingDef> schema, SettingSubmission submission,
                               boolean apply) {
        Map<String, Object> existing = savedValues(layout, pluginId);
        Map<String, Object> resolved = new LinkedHashMap<>();
        boolean anySecret = false;

        for (PluginSettingDef def : schema) {
            SettingType type = SettingType.of(def.type());
            String raw = submission.value(def.key());
            Object stored = existing.get(def.key());
            if (submission.form() && server.above(pluginId, def).isPresent()) {
                if (stored != null) {
                    resolved.put(def.key(), stored);
                    anySecret |= type == SettingType.SECRET;
                }
                continue;
            }
            if (type == SettingType.SECRET) {
                // A blank field keeps what is stored (possibly nothing).
                Object value = raw != null && !raw.isBlank() ? SiteSettingValues.encrypted(def, raw, cipher) : stored;
                if (value != null) {
                    resolved.put(def.key(), value);
                    anySecret = true;
                }
                continue;
            }
            // On a form, what is shown while nothing is stored: application.yml's value, never the declared default.
            Object shown = stored != null || !submission.form() ? stored : below(pluginId, def);
            if (submission.keeps(def, shown)) {
                if (stored != null) {
                    resolved.put(def.key(), stored);
                }
                continue;
            }
            // App-level blank policy: a blank/absent value falls back to the declared default.
            String resolvedValue = (raw == null || raw.isBlank()) ? asString(def.defaultValue()) : raw;
            Object value = type.coerce(def, resolvedValue); // throws SettingValidationException on a bad value
            if (value != null) {
                resolved.put(def.key(), value);
            }
        }
        Map<String, Object> belowFile = new LinkedHashMap<>(); // what binds where the file holds nothing
        schema.stream().filter(def -> SettingType.of(def.type()) != SettingType.SECRET)
                .forEach(def -> belowFile.put(def.key(), below(pluginId, def)));
        Function<String, Object> before = key -> existing.containsKey(key) ? existing.get(key) : belowFile.get(key);
        Function<String, Object> after = key -> resolved.containsKey(key) ? resolved.get(key) : belowFile.get(key);
        List<String> dropped = SecretBindings.toDrop(schema, submission.values(), before, after);
        dropped.forEach(resolved::remove);
        requireServerSecretsStay(pluginId, schema, existing.keySet(), resolved.keySet(), before, after);
        if (!apply) {
            return dropped;
        }
        writeFile(pluginId, resolved, anySecret); // owner-only even if a dropped secret was the only one: harmless
        if (!dropped.isEmpty()) {
            log.info("plugin '{}': removed the stored app-level secret(s) {} — a setting they are bound to changed "
                    + "and no new value was entered", pluginId, dropped);
        }
        log.info("saved app-level settings for plugin '{}' ({} keys; applies on restart)", pluginId, resolved.size());
        return dropped;
    }

    /**
     * The {@link SecretBindings} rule for a secret the server itself sets, which a save cannot drop: a change that would
     * have it used with other values of the settings it is bound to is refused. It is used when none is saved, or
     * always when it is set above the file. Allowed are the values it is used with already, and those the server sets
     * beside it (or the defaults, where it sets none), so a saved address can go back to the server's.
     *
     * @throws ServerSecretException naming the bound setting
     */
    private void requireServerSecretsStay(String pluginId, List<PluginSettingDef> schema, Set<String> savedBefore,
                                          Set<String> savedAfter, Function<String, Object> before,
                                          Function<String, Object> after) {
        for (PluginSettingDef secret : schema) {
            if (SettingType.of(secret.type()) != SettingType.SECRET || secret.secretBindings().isEmpty()) {
                continue;
            }
            var above = server.above(pluginId, secret).filter(value -> !value.text().isBlank());
            var set = above.or(() -> server.below(pluginId, secret).filter(value -> !value.text().isBlank()));
            if (set.isEmpty() || (above.isEmpty() && savedAfter.contains(secret.key()))) {
                continue; // none, or the saved one is used
            }
            boolean usedBefore = above.isPresent() || !savedBefore.contains(secret.key());
            for (PluginSettingDef bound : schema) {
                if (!secret.secretBindings().contains(bound.key()) || bound.key().equals(secret.key())) {
                    continue;
                }
                Object value = after.apply(bound.key());
                String beside = server.above(pluginId, bound).map(PluginServerValues.Value::text)
                        .orElse(below(pluginId, bound));
                if (!(usedBefore && SecretBindings.sameEffect(bound, before.apply(bound.key()), value))
                        && !SecretBindings.sameEffect(bound, beside, value)) {
                    throw new ServerSecretException(bound.key(), secret.key(), set.get().origin(), above.isEmpty());
                }
            }
        }
    }

    private String below(String pluginId, PluginSettingDef def) {
        return server.below(pluginId, def).map(PluginServerValues.Value::text).orElse(null);
    }

    // ---- drift ------------------------------------------------------------------------------------------

    /** Keys present in the file under this plugin's prefix that the schema does not declare (a drift warning). */
    public List<String> strayKeys(String pluginId, List<PluginSettingDef> schema) {
        Set<String> declared = new java.util.HashSet<>();
        schema.forEach(def -> declared.add(def.key()));
        List<String> strays = new ArrayList<>();
        for (String key : new TreeSet<>(readSubtree(pluginId).keySet())) {
            if (!declared.contains(key)) {
                strays.add(key);
            }
        }
        return List.copyOf(strays);
    }

    /**
     * The schema keys that a restart gives another value: what the file holds now, or where it holds nothing what the
     * server sets below it, against the same as of this start. A key the server sets above the file is never one, since
     * no restart applies what is saved for it. Secrets are compared by their stored {@code ENC(...)} form, never
     * decrypted.
     */
    public List<String> pendingRestartKeys(String pluginId, List<PluginSettingDef> schema) {
        Map<String, String> stored = readSubtree(pluginId);
        List<String> pending = new ArrayList<>();
        for (PluginSettingDef def : schema) {
            if (server.above(pluginId, def).isPresent()) {
                continue;
            }
            String saved = stored.get(def.key());
            String running = server.atStart(pluginId, def).map(PluginServerValues.Value::text).orElse(null);
            if (saved == null && running == null) {
                continue;
            }
            String below = below(pluginId, def);
            if (!sameValue(def, saved != null ? saved : below, running != null ? running : below)) {
                pending.add(def.key());
            }
        }
        return List.copyOf(pending);
    }

    /** Whether two texts are the same value of {@code def}: YAML may spell a number or a list in two ways. */
    private static boolean sameValue(PluginSettingDef def, String a, String b) {
        boolean noA = a == null || a.isBlank();
        boolean noB = b == null || b.isBlank();
        if (noA || noB || a.equals(b)) {
            return noA ? noB : !noB;
        }
        SettingType type = SettingType.of(def.type());
        return switch (type) {
            case LIST -> SettingType.items(a).equals(SettingType.items(b));
            case BOOLEAN -> type.coerce(def, a).equals(type.coerce(def, b));
            case INT, DECIMAL -> sameNumber(a, b);
            default -> false;
        };
    }

    private static boolean sameNumber(String a, String b) {
        try {
            return new BigDecimal(a.trim()).compareTo(new BigDecimal(b.trim())) == 0;
        } catch (NumberFormatException notNumbers) {
            return false;
        }
    }

    // ---- file I/O (nested YAML under runway.plugin.<id>) ------------------------------------------------

    /** Flat map of {@code <settingKey> → stored string value} read from the file (empty if absent/unreadable). */
    private Map<String, String> readSubtree(String pluginId) {
        return saved(layout, pluginId);
    }

    /**
     * One plugin's app-level settings as saved in {@code external/plugin-settings/<id>.yml}, flat
     * {@code <settingKey> → stored string value}: empty when the file is absent. Secrets stay in their stored form.
     * What {@code PluginSettings.savedApp} reads, so it and the form never disagree on what is saved.
     *
     * @throws UncheckedIOException when the file exists but cannot be read
     * @throws RuntimeException      the YAML parser's own exception when the file is not valid YAML
     */
    public static Map<String, String> saved(StorageLayout layout, String pluginId) {
        Map<String, String> text = new LinkedHashMap<>();
        savedValues(layout, pluginId).forEach((key, value) -> text.put(key, asString(value)));
        return text;
    }

    /** {@link #saved} with each value as the YAML file holds it (a number, a list), so it can be written back as is. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> savedValues(StorageLayout layout, String pluginId) {
        Path file = layout.pluginSettingsFile(pluginId); // traversal-safe
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        Map<String, Object> root;
        try (InputStream in = Files.newInputStream(file)) {
            root = Yaml.read(in, Map.class);
        } catch (IOException e) {
            throw new UncheckedIOException("reading " + file, e);
        }
        if (root == null) {
            return Map.of();
        }
        // The plugin id is a SINGLE map key under runway.plugin (never split on dots); the setting key below it
        // may itself be dotted and nests normally.
        Object subtree = navigate(root, List.of("runway", "plugin", pluginId));
        Map<String, Object> flat = new LinkedHashMap<>();
        if (subtree instanceof Map<?, ?> map) {
            flatten("", (Map<String, Object>) map, flat);
        }
        return flat;
    }

    private void writeFile(String pluginId, Map<String, Object> settings, boolean secretBearing) {
        Path file = layout.pluginSettingsFile(pluginId);
        // Nest only the runway.plugin.<id> prefix; the setting keys are written as LITERAL map keys (a dotted
        // key like "rate-limit.capacity" stays one key), so two keys where one is a prefix of the other never
        // collide in the tree (which would ClassCast/500 or silently drop a sibling). Spring's relaxed binding
        // still resolves the flattened property name either way.
        Map<String, Object> root = new LinkedHashMap<>();
        putNested(root, List.of("runway", "plugin", pluginId), new LinkedHashMap<>(settings));
        try {
            mkdirs(file.getParent());
            AtomicFiles.write(file, out -> Yaml.write(out, root));
            if (secretBearing) {
                restrictToOwner(file);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("writing " + file, e);
        }
    }

    /**
     * Restricts a secret-bearing settings file to its owner, <b>fail-secure</b>: if neither POSIX permissions nor
     * an ACL can protect it, the just-written file is deleted and the save fails — a secret is never left on disk
     * with default (possibly world-readable) permissions.
     */
    private static void restrictToOwner(Path file) throws IOException {
        try {
            OwnerOnlyFiles.restrictToOwner(file);
        } catch (IOException cannotProtect) {
            Files.deleteIfExists(file);
            throw new IOException("refusing to persist a secret-bearing settings file without owner-only "
                    + "permissions: " + file, cannotProtect);
        }
    }

    @SuppressWarnings("unchecked")
    private static Object navigate(Map<String, Object> root, List<String> path) {
        Object node = root;
        for (String segment : path) {
            if (!(node instanceof Map<?, ?> map)) {
                return null;
            }
            node = ((Map<String, Object>) map).get(segment);
        }
        return node;
    }

    @SuppressWarnings("unchecked")
    private static void flatten(String prefix, Map<String, Object> node, Map<String, Object> out) {
        for (Map.Entry<String, Object> entry : node.entrySet()) {
            String key = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> child) {
                flatten(key, (Map<String, Object>) child, out);
            } else if (value != null) {
                out.put(key, value);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void putNested(Map<String, Object> root, List<String> path, Object value) {
        Map<String, Object> node = root;
        for (int i = 0; i < path.size() - 1; i++) {
            node = (Map<String, Object>) node.computeIfAbsent(path.get(i), k -> new LinkedHashMap<String, Object>());
        }
        node.put(path.get(path.size() - 1), value);
    }

    private static String asString(Object value) {
        return SettingSubmission.text(value);
    }

    private static void mkdirs(Path dir) throws IOException {
        Files.createDirectories(dir);
    }

    /**
     * One setting rendered for the form.
     *
     * @param def        its definition
     * @param value      its value (blank for a secret)
     * @param secretSet  whether a secret has a value
     * @param source     where the value comes from: {@link #SAVED}, {@link #DEFAULT}, or, for one the server sets
     *                   itself, where ({@code external/application.yml}, …); {@code null} when not told
     * @param overridden whether the server's value wins over a saved one
     */
    public record RenderedSetting(PluginSettingDef def, String value, boolean secretSet, String source,
                                  boolean overridden) {

        /** The {@link #source} of a value saved on this form. */
        public static final String SAVED = "saved";
        /** The {@link #source} of the declared default. */
        public static final String DEFAULT = "default";

        /** A setting whose source is not told. */
        public RenderedSetting(PluginSettingDef def, String value, boolean secretSet) {
            this(def, value, secretSet, null, false);
        }

        /** Where the server itself sets the value, or {@code null} when it does not. */
        public String onServer() {
            return SAVED.equals(source) || DEFAULT.equals(source) ? null : source;
        }
    }
}
