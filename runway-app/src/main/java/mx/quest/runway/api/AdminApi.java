package mx.quest.runway.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks an admin API controller that lives outside the kernel's API package, such as one an essential plugin adds:
 * its refusals become {@linkplain ApiProblem problem documents} through {@link ApiExceptionAdvice}, as the kernel's
 * own do.
 */
@Documented
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
public @interface AdminApi {
}
