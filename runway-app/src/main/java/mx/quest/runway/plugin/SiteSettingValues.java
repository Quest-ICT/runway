package mx.quest.runway.plugin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import mx.quest.runway.crypto.SecretCipher;

/**
 * How a change is applied to settings stored inside a site (a plugin's per-site settings, a widget instance's): one
 * rule set for both, and for a dry run and a save alike.
 *
 * <p>Only differences are stored: a blank value, or a {@code null} one, removes the key, so the declared default
 * applies; a boolean equal to its default is removed too. A secret is encrypted, and a blank one keeps what is
 * stored. Keys the schema does not declare, and values the change leaves alone ({@link SettingSubmission#keeps}), are
 * carried through as they are. A stored secret is kept only while every setting it is
 * {@linkplain PluginSettingDef#secretBoundTo() bound to} keeps its value ({@link SecretBindings}): someone who may
 * change the settings but never knew the secret cannot have it sent to a server of theirs.
 */
public final class SiteSettingValues {

    private SiteSettingValues() {
    }

    /**
     * What a change makes of the stored settings.
     *
     * @param values  the settings to store
     * @param dropped the keys of the stored secrets left out of them because a setting they are bound to changed and
     *                no new value was entered
     */
    public record Applied(Map<String, Object> values, List<String> dropped) {
    }

    /**
     * {@code stored} with {@code submission} applied, checked in full; {@code stored} is not modified.
     *
     * @throws SettingValidationException naming the first key whose new value is refused
     */
    public static Applied applied(List<PluginSettingDef> schema, SettingSubmission submission,
                                  Map<String, Object> stored, SecretCipher cipher) {
        Map<String, Object> next = new LinkedHashMap<>(stored);
        for (PluginSettingDef def : schema) {
            if (!submission.keeps(def, stored.get(def.key()))) {
                applyOne(def, submission, next, cipher);
            }
        }
        List<String> dropped = SecretBindings.toDrop(schema, submission.values(), stored::get, next::get);
        dropped.forEach(next::remove);
        return new Applied(next, dropped);
    }

    private static void applyOne(PluginSettingDef def, SettingSubmission submission, Map<String, Object> into,
                                 SecretCipher cipher) {
        SettingType type = SettingType.of(def.type());
        String raw = submission.value(def.key());
        boolean blank = raw == null || raw.isBlank();
        if (type == SettingType.SECRET) {
            if (!blank) {
                into.put(def.key(), encrypted(def, raw, cipher));
            } // blank: keep whatever is stored
            return;
        }
        if (type == SettingType.BOOLEAN && (submission.form() || !blank)) {
            // An unticked box posts nothing, so a form's blank boolean is false; a named blank one is the default.
            boolean value = "true".equalsIgnoreCase(raw) || "on".equalsIgnoreCase(raw) || "1".equals(raw);
            boolean dflt = def.defaultValue() != null && "true".equalsIgnoreCase(String.valueOf(def.defaultValue()));
            if (value == dflt) {
                into.remove(def.key()); // equals the default: omit it, so the default applies
            } else {
                into.put(def.key(), value); // a default-true boolean turned off is written explicitly
            }
            return;
        }
        if (blank) {
            into.remove(def.key());
            return;
        }
        into.put(def.key(), type.coerce(def, raw)); // throws SettingValidationException on a bad value
    }

    /**
     * A new secret, encrypted for storing.
     *
     * @throws SettingValidationException when the server has no secret key to encrypt it with
     */
    static String encrypted(PluginSettingDef def, String raw, SecretCipher cipher) {
        if (!cipher.isAvailable()) {
            throw new SettingValidationException(def.key(),
                    "cannot store a secret: no encryption key is configured (runway.security.secret-key)");
        }
        return cipher.encrypt(raw);
    }
}
