package mx.quest.runway.api;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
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
    /** The fields {@link #notNull} named, so a refusal of a wrong type does not offer {@code null}. */
    private final Set<String> notNull = new java.util.HashSet<>();

    /** What names this body in the outer one, with its dot ({@code "smtp."}); empty for the outer body. */
    private final String path;

    private JsonPatch(JsonNode body) {
        this(body, "");
    }

    private JsonPatch(JsonNode body, String path) {
        this.body = body;
        this.path = path;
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
                throw new ApiException(HttpStatus.BAD_REQUEST, "request.unknown-field",
                        unknownField(name, List.of(allowed)), name, Map.of());
            }
        }
        return new JsonPatch(body);
    }

    /** The sentence for a field a call does not take. */
    static String unknownField(String name, Collection<?> allowed) {
        return "This call does not take '" + name + "'. It takes "
                + allowed.stream().map(String::valueOf).collect(Collectors.joining(", ")) + ".";
    }

    /** {@link #of(JsonNode, String...)} over a bound body. */
    public static JsonPatch of(PatchBody body, String... allowed) {
        return of(body == null ? null : body.node(), allowed);
    }

    /**
     * Refuses {@code null} for {@code names}: fields where it has no meaning of its own. A client that writes every field
     * it knows sends {@code null} for those it did not set; taking that as a value would switch something off, or empty
     * it, unasked. A field whose {@code null} does mean something is left out here and says so in its description.
     *
     * @return this body
     * @throws ApiException {@code 400 request.invalid-field} naming the field
     */
    public JsonPatch notNull(String... names) {
        return notNull("Leave the field out to keep what is there.", names);
    }

    /**
     * {@link #notNull} for a call whose body replaces what was set: there a field left out is not kept, so the refusal
     * must not advise it.
     */
    public JsonPatch notNullReplacing(String... names) {
        return notNull("Send the value it should have: this call replaces what was set, and a field left out is not kept.",
                names);
    }

    private JsonPatch notNull(String advice, String... names) {
        for (String name : names) {
            notNull.add(name);
            if (body.has(name) && body.get(name).isNull()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-field", "'" + path + name
                        + "' cannot be null. " + advice, path + name, Map.of());
            }
        }
        return this;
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

    /**
     * An object of names to strings: absent keeps, {@code null} or an object sets. A name's value may be {@code null},
     * whose meaning (remove that name) is the operation's.
     */
    public Patch<java.util.Map<String, String>> textMap(String name) {
        if (!body.has(name)) {
            return Patch.keep();
        }
        JsonNode node = body.get(name);
        if (node.isNull()) {
            return Patch.of(null);
        }
        if (!node.isObject()) {
            throw invalid(name, "an object of strings");
        }
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        for (String key : node.propertyNames()) {
            JsonNode value = node.get(key);
            if (!value.isNull() && !value.isString()) {
                throw invalid(name + "." + key, "a string");
            }
            out.put(key, value.isNull() ? null : value.asString());
        }
        return Patch.of(java.util.Collections.unmodifiableMap(out));
    }

    /** An object of names to such objects ({@link #textMap}), none of them {@code null}: absent keeps. */
    public Patch<java.util.Map<String, java.util.Map<String, String>>> textMaps(String name) {
        if (!body.has(name)) {
            return Patch.keep();
        }
        JsonNode node = body.get(name);
        if (!node.isObject()) {
            notNull.add(name);
            throw invalid(name, "an object of objects of strings");
        }
        JsonPatch inner = new JsonPatch(node);
        java.util.Map<String, java.util.Map<String, String>> out = new java.util.LinkedHashMap<>();
        for (String key : node.propertyNames()) {
            java.util.Map<String, String> value = inner.textMap(key).value();
            if (value == null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-field", "'" + name + "." + key
                        + "' must be an object of strings.", name + "." + key, Map.of());
            }
            out.put(key, value);
        }
        return Patch.of(java.util.Collections.unmodifiableMap(out));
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
     * its own fields, refused like the outer body when it names a field not in {@code allowed}. Its refusals name a field
     * with the object's name in front ({@code smtp.port}).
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
                throw new ApiException(HttpStatus.BAD_REQUEST, "request.unknown-field", "'" + path + name
                        + "' does not take '" + field + "'. It takes " + String.join(", ", allowed) + ".",
                        path + name + "." + field, Map.of());
            }
        }
        return Patch.of(new JsonPatch(node, path + name + "."));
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

    private ApiException invalid(String name, String expected) {
        return new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-field", "'" + path + name + "' must be "
                + expected + (notNull.contains(name) ? "." : " or null."), path + name, Map.of());
    }
}
