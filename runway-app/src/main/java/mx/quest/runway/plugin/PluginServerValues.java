package mx.quest.runway.plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import mx.quest.runway.platform.HostSettings;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationProperty;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * What the running server has for a plugin's app-level settings besides the console's file as it is saved now:
 *
 * <ul>
 *   <li>{@link #above}: values that win over the file (an environment variable, a command-line argument);</li>
 *   <li>{@link #atStart}: the file's own values as this process loaded them;</li>
 *   <li>{@link #below}: values the file wins over ({@code external/application.yml}), which apply while the file
 *       holds none.</li>
 * </ul>
 *
 * The file's sources sit right after the environment variables ({@code PluginContextInitializer}), and that place is the
 * boundary also when no file was loaded.
 */
final class PluginServerValues {

    /** A value the server sets, as text (a list joined with {@code ", "}), and where, as told to the operator. */
    record Value(String text, String origin) {
    }

    private static final String FILE_SOURCES = "plugin-settings:";
    /** How many items of an indexed list are read. A real one has a handful. */
    private static final int MAX_LIST_ITEMS = 256;

    private enum Place { ABOVE, FILE, BELOW }

    private final ConfigurableEnvironment environment;

    /** @param environment the running environment, or {@code null}: the server then sets nothing */
    PluginServerValues(ConfigurableEnvironment environment) {
        this.environment = environment;
    }

    Optional<Value> above(String pluginId, PluginSettingDef def) {
        return find(pluginId, def, Place.ABOVE);
    }

    Optional<Value> atStart(String pluginId, PluginSettingDef def) {
        return find(pluginId, def, Place.FILE);
    }

    Optional<Value> below(String pluginId, PluginSettingDef def) {
        return find(pluginId, def, Place.BELOW);
    }

    private Optional<Value> find(String pluginId, PluginSettingDef def, Place wanted) {
        if (environment == null) {
            return Optional.empty();
        }
        String key = "runway.plugin." + pluginId + "." + def.key();
        Place place = Place.ABOVE;
        for (PropertySource<?> source : environment.getPropertySources()) {
            boolean file = source.getName().startsWith(FILE_SOURCES);
            if (file) {
                place = Place.BELOW; // what follows ranks below the files
            }
            if ((file ? Place.FILE : place) == wanted) {
                String text = value(source, key, def);
                if (text != null) {
                    return Optional.of(new Value(text, HostSettings.describe(source)));
                }
            }
            if (source.getName().equals(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
                place = Place.BELOW;
            }
        }
        return Optional.empty();
    }

    private String value(PropertySource<?> source, String key, PluginSettingDef def) {
        ConfigurationPropertySource adapted = ConfigurationPropertySource.from(source);
        if (adapted == null) {
            return null;
        }
        SettingType type = SettingType.of(def.type());
        if (type == SettingType.LIST) { // a YAML list has indexed keys only: key[0], key[1], …
            List<String> items = new ArrayList<>();
            for (int i = 0; i < MAX_LIST_ITEMS; i++) {
                String item = text(adapted.getConfigurationProperty(
                        ConfigurationPropertyName.adapt(key + "[" + i + "]", '.')));
                if (item == null) {
                    break;
                }
                items.add(item);
            }
            if (!items.isEmpty()) {
                return String.join(", ", items);
            }
        }
        String text = text(adapted.getConfigurationProperty(ConfigurationPropertyName.adapt(key, '.')));
        // Spring binds "on" or "yes" to true: shown as the form's own choice of words.
        return text != null && type == SettingType.BOOLEAN ? String.valueOf(type.coerce(def, text)) : text;
    }

    private String text(ConfigurationProperty property) {
        return property == null || property.getValue() == null ? null
                : environment.resolvePlaceholders(String.valueOf(property.getValue()));
    }
}
