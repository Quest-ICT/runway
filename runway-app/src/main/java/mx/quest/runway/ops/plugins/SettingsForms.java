package mx.quest.runway.ops.plugins;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.plugin.PluginSettingDef;
import mx.quest.runway.plugin.PluginSettingsService.RenderedSetting;
import mx.quest.runway.plugin.ServerSecretException;
import mx.quest.runway.plugin.SettingSubmission;
import mx.quest.runway.plugin.SettingType;
import mx.quest.runway.plugin.SettingValidationException;
import org.springframework.context.MessageSource;

/**
 * What the plugin-settings, site-plugin-settings and widget operations share: a settings form described for the API
 * (never a secret's value), a partial change checked for keys the form does not have, and a settings service's
 * refusal as an operation's.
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
            @Schema(description = "Its help text, in English when available, else `null`.",
                    nullable = true) String help,
            @Schema(description = "The declared default, as text; `null` for a secret.",
                    nullable = true) String defaultValue,
            @Schema(description = "The allowed range or values, or `null`.", nullable = true) String range,
            @Schema(description = "The value now, as text; `null` for a secret. For a plugin's platform settings: the "
                    + "one in force, or in force after the next restart while the key is in `pendingRestart`.",
                    nullable = true)
            String value,
            @Schema(description = "For a secret, whether one is set; `null` otherwise. A secret is never "
                    + "returned.", nullable = true) Boolean secretSet,
            @Schema(description = "Whether the console shows it under Advanced.") boolean advanced,
            @Schema(description = "Where the value comes from: `saved` (here), `default`, or, for one the server "
                    + "itself sets, where, such as `external/application.yml`.") String source,
            @Schema(description = "Whether the server sets it where that wins over a saved value (an environment "
                    + "variable, a command-line argument): what is saved here then has no effect.")
            boolean overridden) {
    }

    static List<SettingView> views(List<RenderedSetting> rendered, MessageSource messages) {
        List<SettingView> out = new ArrayList<>();
        for (RenderedSetting setting : rendered) {
            PluginSettingDef def = setting.def();
            boolean secret = SettingType.of(def.type()) == SettingType.SECRET;
            out.add(new SettingView(def.key(), def.type(), english(messages, def.label(), def.key()),
                    english(messages, def.help(), null), secret ? null : text(def.defaultValue()), def.range(),
                    secret ? null : setting.value(), secret ? setting.secretSet() : null,
                    Boolean.TRUE.equals(def.advanced()), setting.source(), setting.overridden()));
        }
        return out;
    }

    /**
     * The change of the settings {@code changes} names ({@code null}: the default, or for a secret "keep"). The
     * settings services check and apply it, a dry run and a save alike; what it does not name stays as it is.
     *
     * @throws OperationException {@code settings.unknown-key} (404) for a key the schema does not declare
     */
    static SettingSubmission named(List<PluginSettingDef> schema, Map<String, String> changes) {
        List<String> declared = schema.stream().map(PluginSettingDef::key).toList();
        for (String key : changes.keySet()) {
            if (!declared.contains(key)) {
                throw new OperationException(Kind.NOT_FOUND, "settings.unknown-key", "'" + key + "' is not one of "
                        + "this form's settings. Its read lists them: " + String.join(", ", declared) + ".", key,
                        Map.of());
            }
        }
        return SettingSubmission.named(changes);
    }

    /** A settings service's refusal as an operation's, keeping it (and its console message code) as the cause. */
    static OperationException refusal(SettingValidationException invalid) {
        OperationException refused = invalid instanceof ServerSecretException server
                ? new OperationException(Kind.CONFLICT, "settings.secret-on-server", "'" + invalid.key() + "': "
                        + invalid.getMessage() + ".", invalid.key(), Map.of("secret", server.secret()))
                : new OperationException(Kind.INVALID, "settings.invalid",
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
