package mx.quest.runway.api;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * A request body read field by field (see {@link JsonPatch}), bound through this type rather than as a bare
 * {@link JsonNode} because of its {@link #toString()}: Spring writes every body it converts to the log when
 * {@code org.springframework.web} is at {@code DEBUG} or {@code TRACE}, and a node's text is its JSON, secrets
 * included. This one names the fields and never shows a value.
 */
public final class PatchBody {

    private final JsonNode node;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public PatchBody(JsonNode node) {
        this.node = node;
    }

    /** The body as it was sent; never written to a log. */
    @JsonValue
    public JsonNode node() {
        return node;
    }

    @Override
    public String toString() {
        if (node == null || !node.isObject()) {
            return "PatchBody[not an object]";
        }
        // How many fields, not their names either: a client that misplaces a value may send it as a name.
        return "PatchBody[" + List.copyOf(node.propertyNames()).size() + " fields]";
    }
}
