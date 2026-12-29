package mx.quest.runway.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.MethodParameter;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Refuses {@code dryRun} on a call that has none, before the call runs: {@code 400 operation.no-dry-run}. Spring drops a
 * query parameter the handler does not declare, so without this a client that tries a call out first would have it done.
 *
 * <p>Whether a call has a dry run is read from its handler's parameters, which is also where the API's description takes
 * it from, so the two agree and a new call needs nothing. It holds for every admin API controller, a plugin's
 * ({@link AdminApi}) included, and for reads as well. {@code dryRun=false} passes: it asks for what the call does.
 *
 * <p>A call that does have a dry run refuses the parameter without a value: Spring binds {@code ?dryRun} as absent, so
 * the call would act for a client that meant to try it out.
 */
class NoDryRunInterceptor implements HandlerInterceptor {

    static final String PARAMETER = "dryRun";

    private final ParameterNameDiscoverer names = new DefaultParameterNameDiscoverer();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method) || !isApi(method.getBeanType())) {
            return true;
        }
        List<String> values = values(request);
        if (takesDryRun(method)) {
            if (values.stream().anyMatch(String::isBlank)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "request.invalid-parameter", "`dryRun` needs a value: "
                        + "`true` to try the call out, `false` to do it. Nothing was done.", PARAMETER, Map.of());
            }
        } else if (values.stream().anyMatch(value -> !"false".equalsIgnoreCase(value))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "operation.no-dry-run", "This call has no dry run, so it "
                    + "takes no `dryRun`. Nothing was done.", PARAMETER, Map.of());
        }
        return true;
    }

    /** The controllers whose refusals {@link ApiExceptionAdvice} renders. */
    static boolean isApi(Class<?> controller) {
        return controller.getName().startsWith(NoDryRunInterceptor.class.getPackageName() + ".")
                || controller.isAnnotationPresent(AdminApi.class);
    }

    /**
     * What the query gives for the parameter, empty for none. Read from the query itself: asking for a parameter would
     * read the body of a form post.
     */
    private static List<String> values(HttpServletRequest request) {
        String query = request.getQueryString();
        return query == null ? List.of() : Arrays.stream(query.split("&")).map(pair -> pair.split("=", 2))
                .filter(pair -> PARAMETER.equals(decoded(pair[0])))
                .map(pair -> pair.length == 2 ? decoded(pair[1]) : "").toList();
    }

    private static String decoded(String name) {
        try {
            return java.net.URLDecoder.decode(name, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return name;
        }
    }

    boolean takesDryRun(HandlerMethod method) {
        for (MethodParameter parameter : method.getMethodParameters()) {
            RequestParam declared = parameter.getParameterAnnotation(RequestParam.class);
            if (declared == null) {
                continue;
            }
            parameter.initParameterNameDiscovery(names);
            String name = declared.name().isEmpty() ? parameter.getParameterName() : declared.name();
            if (PARAMETER.equals(name)) {
                return true;
            }
        }
        return false;
    }
}
