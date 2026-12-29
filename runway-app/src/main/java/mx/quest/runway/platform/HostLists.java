package mx.quest.runway.platform;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import mx.quest.runway.platform.PlatformSettings.EmbedHost;
import mx.quest.runway.platform.PlatformSettings.ScriptHost;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;

/**
 * Reads the host blocks of {@code platform.yml} ({@code embedHosts}, {@code scriptHosts}, {@code siteScriptHosts})
 * whatever shape a person gave them. One entry written wrongly must not make the whole file unreadable: the server
 * would not start, and no site would answer, over one host of one site.
 *
 * <p>A single word where a list belongs is a list of one. What cannot be an entry at all becomes one without an id whose
 * label is the text found, so that the next save of the file still holds it; {@link ThirdPartyHosts} leaves such an
 * entry out and says so in the log.
 */
final class HostLists {

    private HostLists() {
    }

    /** {@code embedHosts}. */
    static final class Embeds extends ValueDeserializer<List<EmbedHost>> {
        @Override
        public List<EmbedHost> deserialize(JsonParser parser, DeserializationContext context) {
            return entries(context.readTree(parser)).stream().map(entry -> entry.isObject()
                    ? new EmbedHost(text(entry.get("id")), text(entry.get("label")), text(entry.get("source")),
                            texts(entry.get("directives")))
                    : new EmbedHost(null, text(entry), null, null)).toList();
        }
    }

    /** {@code scriptHosts}. */
    static final class Scripts extends ValueDeserializer<List<ScriptHost>> {
        @Override
        public List<ScriptHost> deserialize(JsonParser parser, DeserializationContext context) {
            return entries(context.readTree(parser)).stream().map(entry -> entry.isObject()
                    ? new ScriptHost(text(entry.get("id")), text(entry.get("label")), text(entry.get("source")),
                            texts(entry.get("alsoDirectives")))
                    : new ScriptHost(null, text(entry), null, null)).toList();
        }
    }

    /** {@code siteScriptHosts}; a block that is not a map of sites is kept under the empty id, which no site has. */
    static final class Assignments extends ValueDeserializer<Map<String, List<String>>> {
        @Override
        public Map<String, List<String>> deserialize(JsonParser parser, DeserializationContext context) {
            JsonNode node = context.readTree(parser);
            Map<String, List<String>> assigned = new LinkedHashMap<>();
            if (!node.isObject()) {
                assigned.put("", texts(node));
                return assigned;
            }
            for (String site : node.propertyNames()) {
                assigned.put(site, texts(node.get(site)));
            }
            return assigned;
        }
    }

    private static List<JsonNode> entries(JsonNode node) {
        if (!node.isArray()) {
            return List.of(node);
        }
        List<JsonNode> entries = new ArrayList<>();
        for (JsonNode entry : node) {
            if (!entry.isNull()) {
                entries.add(entry);
            }
        }
        return entries;
    }

    private static List<String> texts(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        return entries(node).stream().map(HostLists::text).toList();
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return node.isValueNode() ? node.asString() : node.toString();
    }
}
