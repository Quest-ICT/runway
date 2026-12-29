package mx.quest.runway.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a request body record of the admin API that refuses a field it does not have ({@code 400
 * request.unknown-field}), as a body read through {@link JsonPatch} does. Without it an unknown field is dropped, and a
 * misspelt {@code html} becomes a page without its content behind a {@code 201}.
 *
 * <p>Every new body record carries it. The records of 1.4 and 1.5 do not, and must not get it: within {@code v1} a call
 * goes on accepting what it accepted.
 */
@Documented
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface StrictBody {
}
