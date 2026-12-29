package mx.quest.runway.api;

import java.util.Arrays;
import java.util.Collection;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.DeserializationProblemHandler;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

/**
 * Makes the JSON reader refuse a field that a {@link StrictBody} record does not have. Every other type keeps the
 * reader's own setting, which drops it. {@link ApiExceptionAdvice} answers with the field's name.
 */
class StrictBodyHandler extends DeserializationProblemHandler {

    @Override
    public boolean handleUnknownProperty(DeserializationContext context, JsonParser parser,
                                         ValueDeserializer<?> deserializer, Object beanOrClass, String propertyName)
            throws JacksonException {
        Class<?> type = beanOrClass instanceof Class<?> c ? c : beanOrClass.getClass();
        if (!type.isAnnotationPresent(StrictBody.class)) {
            return false;
        }
        Collection<Object> known = Arrays.stream(type.getRecordComponents())
                .map(component -> (Object) component.getName()).toList();
        throw UnrecognizedPropertyException.from(parser, beanOrClass, propertyName, known);
    }
}
