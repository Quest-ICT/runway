package mx.quest.runway.api.sites;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import mx.quest.runway.api.ApiException;
import mx.quest.runway.ops.sites.SiteOperations.Patch;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

/**
 * A partial-change body read field by field: an absent field
 * keeps its value, JSON {@code null} is a value of its own, and a field the operation does not take is refused, so a
 * misspelt field never passes silently as "keep".
 */
final class JsonPatch {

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
    static JsonPatch of(JsonNode body, String... allowed) {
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

    /** A string field: absent keeps, {@code null} or a string sets. */
    Patch<String> text(String name) {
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
    Patch<List<String>> texts(String name) {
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
    Patch<Long> number(String name) {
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

    private static ApiException invalid(String name, String expected) {
        return new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-field", "'" + name + "' must be " + expected
                + " or null.", name, Map.of());
    }
}
