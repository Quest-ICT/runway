package mx.quest.runway.plugin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a settings save was asked to change, and which stored values it leaves alone. Shared by every settings engine
 * (a plugin's app-level and per-site settings, a widget instance's, the kernel's), so they agree on it.
 *
 * <p>There are two kinds:
 * <ul>
 *   <li>{@linkplain #named named changes} (the admin API): only the keys it holds change; every other stored value
 *       stays exactly as it is;</li>
 *   <li>a {@linkplain #form whole form} (the console): it posts every field, so a field whose value is still the
 *       stored one counts as untouched, and a key it leaves out is blank.</li>
 * </ul>
 *
 * <p>An untouched value is <b>neither checked nor rewritten</b>. A stored value can be one a later release's checks
 * refuse; it stays in force, and must not stop a change of another setting.
 */
public final class SettingSubmission {

    private final Map<String, String> values;
    private final boolean form;

    private SettingSubmission(Map<String, String> values, boolean form) {
        this.values = values == null ? Map.of() : new LinkedHashMap<>(values);
        this.form = form;
    }

    /** Every field of a form as submitted; {@code null} is an empty form. */
    public static SettingSubmission form(Map<String, String> values) {
        return new SettingSubmission(values, true);
    }

    /** Only the settings to change; a {@code null} or blank value is the default (for a secret: keep it). */
    public static SettingSubmission named(Map<String, String> values) {
        return new SettingSubmission(values, false);
    }

    /** Whether this is a whole form. */
    public boolean form() {
        return form;
    }

    /** The submitted value of {@code key}, or {@code null}. */
    public String value(String key) {
        return values.get(key);
    }

    /** The submitted values by key. */
    Map<String, String> values() {
        return values;
    }

    /**
     * Whether {@code def}'s stored value stays as it is: a named change that does not name the key, or a submitted
     * value that is the stored one. A blank submitted value is never "the stored one": it asks for the default. For a
     * secret this says only whether the key was named; a blank secret keeps the stored one by its own rule.
     *
     * @param stored the stored value ({@code null}: none), as text or as the YAML file holds it
     */
    public boolean keeps(PluginSettingDef def, Object stored) {
        if (!form && !values.containsKey(def.key())) {
            return true;
        }
        SettingType type = SettingType.of(def.type());
        String submitted = values.get(def.key());
        if (stored == null || type == SettingType.SECRET || submitted == null || submitted.isBlank()) {
            return false;
        }
        String before = text(stored);
        // A named value is what the caller wrote. A form's went through a browser, which rewrites line breaks, so a
        // stored value that holds one comes back changed though nobody touched it.
        return form ? Objects.equals(asPosted(type, before), asPosted(type, submitted))
                : type == SettingType.TEXT ? before.equals(submitted) : before.trim().equals(submitted.trim());
    }

    /** {@code value} without the differences a browser makes to it between showing and posting a field. */
    private static Object asPosted(SettingType type, String value) {
        return switch (type) {
            case TEXT -> value.replace("\r\n", "\n").replace('\r', '\n');
            case LIST -> SettingType.items(value);
            default -> value.replace("\r", "").replace("\n", "").trim();
        };
    }

    /** A stored value as the forms show it: a list joined with {@code ", "}. */
    static String text(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof List<?> list) {
            return String.join(", ", list.stream().map(String::valueOf).toList());
        }
        return String.valueOf(value);
    }
}
