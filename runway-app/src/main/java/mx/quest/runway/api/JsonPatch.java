package mx.quest.runway.api;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import mx.quest.runway.ops.Patch;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

/**
 * A partial-change body read field by field: an absent field
 * keeps its value, JSON {@code null} is a value of its own, and a field the operation does not take is refused, so a
 * misspelt field never passes silently as "keep".
 */
public final class JsonPatch {

    private final JsonNode body;

    private JsonPatch(JsonNode body) {
        this.body = body;
    }

    /**
     * @param body    the request body
     * @param allowed the fields the operation takes
     * @throws ApiException {@code 400 request.malformed-body} for a body that is not an object,
     *                      {@code 400 request.unknown-field} for a field not in {@code allowed}
     */
    public static JsonPatch of(JsonNode body, String... allowed) {
        if (body == null || !body.isObject()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "request.malformed-body",
                    "The request body must be a JSON object.");
        }
        Set<String> known = Set.of(allowed);
        for (String name : body.propertyNames()) {
            if (!known.contains(name)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "request.unknown-field", "This call does not take '"
                        + name + "'. It takes " + String.join(", ", allowed) + ".", name, Map.of());
            }
        }
        return new JsonPatch(body);
    }

    /** {@link #of(JsonNode, String...)} over a bound body. */
    public static JsonPatch of(PatchBody body, String... allowed) {
        return of(body == null ? null : body.node(), allowed);
    }

    /** A string field: absent keeps, {@code null} or a string sets. */
    public Patch<String> text(String name) {
        if (!body.has(name)) {
            return Patch.keep();
        }
        JsonNode node = body.get(name);
        if (node.isNull()) {
            return Patch.of(null);
        }
        if (!node.isString()) {
            throw invalid(name, "a string");
        }
        return Patch.of(node.asString());
    }

    /** A list of strings: absent keeps, {@code null} or an array of strings sets. */
    public Patch<List<String>> texts(String name) {
        if (!body.has(name)) {
            return Patch.keep();
        }
        JsonNode node = body.get(name);
        if (node.isNull()) {
            return Patch.of(null);
        }
        if (!node.isArray()) {
            throw invalid(name, "an array of strings");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isString()) {
                throw invalid(name, "an array of strings");
            }
            out.add(item.asString());
        }
        return Patch.of(List.copyOf(out));
    }

    /** A whole number: absent keeps, {@code null} or an integer sets. */
    public Patch<Long> number(String name) {
        if (!body.has(name)) {
            return Patch.keep();
        }
        JsonNode node = body.get(name);
        if (node.isNull()) {
            return Patch.of(null);
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw invalid(name, "a whole number");
        }
        return Patch.of(node.asLong());
    }

    /** A number that may have a fraction: absent keeps, {@code null} or a number sets. */
    public Patch<Double> decimal(String name) {
        if (!body.has(name)) {
            return Patch.keep();
        }
        JsonNode node = body.get(name);
        if (node.isNull()) {
            return Patch.of(null);
        }
        if (!node.isNumber()) {
            throw invalid(name, "a number");
        }
        return Patch.of(node.asDouble());
    }

    /** A true/false field: absent keeps, {@code null} or a boolean sets. */
    public Patch<Boolean> bool(String name) {
        if (!body.has(name)) {
            return Patch.keep();
        }
        JsonNode node = body.get(name);
        if (node.isNull()) {
            return Patch.of(null);
        }
        if (!node.isBoolean()) {
            throw invalid(name, "true or false");
        }
        return Patch.of(node.asBoolean());
    }

    /**
     * A nested object read the same way: absent keeps, {@code null} sets {@code null}, an object sets a patch over
     * its own fields, refused like the outer body when it names a field not in {@code allowed}.
     */
    public Patch<JsonPatch> object(String name, String... allowed) {
        if (!body.has(name)) {
            return Patch.keep();
        }
        JsonNode node = body.get(name);
        if (node.isNull()) {
            return Patch.of(null);
        }
        if (!node.isObject()) {
            throw invalid(name, "an object");
        }
        Set<String> known = Set.of(allowed);
        for (String field : node.propertyNames()) {
            if (!known.contains(field)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "request.unknown-field", "'" + name + "' does not take '"
                        + field + "'. It takes " + String.join(", ", allowed) + ".", name + "." + field, Map.of());
            }
        }
        return Patch.of(new JsonPatch(node));
    }

    /**
     * A settings change: a JSON object of setting keys to values, each as the text a settings form submits (a number
     * or boolean as written, an array comma-joined, {@code null} kept as {@code null}).
     *
     * @throws ApiException {@code 400 request.malformed-body} for a body that is not an object,
     *                      {@code 400 request.invalid-field} for a value that is an object or an array of objects
     */
    public static java.util.Map<String, String> settingValues(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "request.malformed-body",
                    "The request body must be a JSON object of setting keys to values.");
        }
        java.util.Map<String, String> values = new java.util.LinkedHashMap<>();
        for (String key : body.propertyNames()) {
            JsonNode value = body.get(key);
            if (value == null || value.isNull()) {
                values.put(key, null);
            } else if (value.isArray()) {
                List<String> items = new ArrayList<>();
                for (JsonNode item : value) {
                    if (!item.isValueNode() || item.isNull()) {
                        throw settingInvalid(key);
                    }
                    items.add(item.asString());
                }
                values.put(key, String.join(",", items));
            } else if (value.isValueNode()) {
                values.put(key, value.asString());
            } else {
                throw settingInvalid(key);
            }
        }
        return values;
    }

    /** {@link #settingValues(JsonNode)} over a bound body. */
    public static java.util.Map<String, String> settingValues(PatchBody body) {
        return settingValues(body == null ? null : body.node());
    }

    private static ApiException settingInvalid(String key) {
        return new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-field", "'" + key + "' must be a string, "
                + "number, boolean, an array of those, or null.", key, Map.of());
    }

    /** The field names the body sets, in order. */
    public List<String> names() {
        return List.copyOf(body.propertyNames());
    }

    private static ApiException invalid(String name, String expected) {
        return new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-field", "'" + name + "' must be " + expected
                + " or null.", name, Map.of());
    }
}
