package mx.quest.runway.sso;

import java.util.ArrayList;
import java.util.List;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads what a provider sends. A name given twice, or text after the document, is refused: two readers could differ. */
final class Json {

    private static final JsonMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private Json() {
    }

    /** The object in {@code bytes}, or {@code null} when it is not one. */
    static JsonNode object(byte[] bytes) {
        try {
            JsonNode read = MAPPER.readTree(bytes);
            return read != null && read.isObject() ? read : null;
        } catch (JacksonException notJson) {
            return null;
        }
    }

    /** The text of {@code field}; {@code null} when it is absent or not text. */
    static String text(JsonNode object, String field) {
        JsonNode value = object == null ? null : object.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }

    /** The texts of {@code field}, which may be one text or a list of them; anything else in it is left out. */
    static List<String> texts(JsonNode object, String field) {
        JsonNode value = object == null ? null : object.get(field);
        List<String> texts = new ArrayList<>();
        if (value != null && value.isString()) {
            texts.add(value.stringValue());
        } else if (value != null && value.isArray()) {
            value.forEach(entry -> {
                if (entry.isString()) {
                    texts.add(entry.stringValue());
                }
            });
        }
        return texts;
    }
}
