package mx.quest.runway.ops.plugins;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.plugin.PluginSettingDef;
import mx.quest.runway.plugin.PluginSettingsService.RenderedSetting;
import mx.quest.runway.plugin.SettingType;
import mx.quest.runway.plugin.SettingValidationException;
import org.springframework.context.MessageSource;

/**
 * What the plugin-settings, site-plugin-settings and widget operations share: a settings form described for the API
 * (never a secret's value), and a partial change turned into the complete submission the settings services expect
 * (every key of the schema; a key left out keeps its value, a secret left out keeps the stored one).
 */
public final class SettingsForms {

    private SettingsForms() {
    }

    /** One setting of a form. */
    @Schema(name = "PluginSettingView")
    public record SettingView(
            @Schema(description = "The setting's key.") String key,
            @Schema(description = "`string`, `int`, `long`, `boolean`, `enum`, `list`, `secret`, …") String type,
            @Schema(description = "Its label on the console, in English when the plugin ships English text, else "
                    + "its message key.") String label,
            @Schema(description = "Its help text, in English when available, else `null`.") String help,
            @Schema(description = "The declared default, as text; `null` for a secret.") String defaultValue,
            @Schema(description = "The allowed range or values, or `null`.") String range,
            @Schema(description = "The value now, as text; `null` for a secret.") String value,
            @Schema(description = "For a secret, whether one is stored; `null` otherwise. A secret is never "
                    + "returned.") Boolean secretSet,
            @Schema(description = "Whether the console shows it under Advanced.") boolean advanced) {
    }

    static List<SettingView> views(List<RenderedSetting> rendered, MessageSource messages) {
        List<SettingView> out = new ArrayList<>();
        for (RenderedSetting setting : rendered) {
            PluginSettingDef def = setting.def();
            boolean secret = SettingType.of(def.type()) == SettingType.SECRET;
            out.add(new SettingView(def.key(), def.type(), english(messages, def.label(), def.key()),
                    english(messages, def.help(), null), secret ? null : text(def.defaultValue()), def.range(),
                    secret ? null : setting.value(), secret ? setting.secretSet() : null,
                    Boolean.TRUE.equals(def.advanced())));
        }
        return out;
    }

    /**
     * The complete submission for a change: each key of {@code schema} from {@code changes} when named ({@code null}
     * meaning the default, or for a secret "keep"), else its current value (a secret blank, which keeps it). Each
     * named non-secret value is checked against its type and range first, so a dry run refuses what a save would.
     *
     * @throws OperationException {@code settings.unknown-key} (404) for a key the schema does not declare,
     *                            {@code settings.invalid} (400) naming the key for a value of the wrong type or range
     */
    static Map<String, String> submission(List<PluginSettingDef> schema, List<RenderedSetting> current,
                                          Map<String, String> changes) {
        Map<String, PluginSettingDef> declared = new LinkedHashMap<>();
        schema.forEach(def -> declared.put(def.key(), def));
        for (String key : changes.keySet()) {
            if (!declared.containsKey(key)) {
                throw new OperationException(Kind.NOT_FOUND, "settings.unknown-key", "'" + key + "' is not one of "
                        + "this form's settings. Its read lists them: " + String.join(", ", declared.keySet()) + ".",
                        key, Map.of());
            }
        }
        Map<String, String> submitted = new LinkedHashMap<>();
        for (RenderedSetting setting : current) {
            PluginSettingDef def = setting.def();
            boolean secret = SettingType.of(def.type()) == SettingType.SECRET;
            if (changes.containsKey(def.key())) {
                String value = changes.get(def.key());
                if (!secret && value != null && !value.isBlank()) {
                    check(def, value.trim());
                }
                submitted.put(def.key(), value == null ? "" : value);
            } else {
                submitted.put(def.key(), secret ? "" : setting.value() == null ? "" : setting.value());
            }
        }
        return submitted;
    }

    private static void check(PluginSettingDef def, String value) {
        try {
            SettingType.of(def.type()).coerce(def, value);
        } catch (SettingValidationException invalid) {
            throw refusal(invalid);
        } catch (RuntimeException invalid) {
            throw new OperationException(Kind.INVALID, "settings.invalid", "'" + def.key() + "': "
                    + invalid.getMessage(), def.key(), Map.of());
        }
    }

    /** A settings service's refusal as an operation's, keeping it (and its console message code) as the cause. */
    static OperationException refusal(SettingValidationException invalid) {
        OperationException refused = new OperationException(Kind.INVALID, "settings.invalid",
                "'" + invalid.key() + "': " + invalid.getMessage(), invalid.key(), Map.of());
        refused.initCause(invalid);
        return refused;
    }

    private static String english(MessageSource messages, String code, String fallback) {
        if (code == null) {
            return fallback;
        }
        return messages.getMessage(code, null, fallback, Locale.ENGLISH); // no English text: the fallback, or null
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
