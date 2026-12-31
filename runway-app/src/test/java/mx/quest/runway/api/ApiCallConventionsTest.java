package mx.quest.runway.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.HandlerMethod;

/**
 * What docs/API-STABILITY.md tells a client about every call, held against the handlers: which calls take no
 * {@code Idempotency-Key}, which have no dry run, and which bodies drop a field they do not know. A new call that
 * leaves the rule fails here until it is added, and to that document as well.
 */
class ApiCallConventionsTest {

    /** Upload sessions, calls that set a state, and two that change nothing of the site. */
    private static final Set<String> POSTS_WITHOUT_A_KEY = Set.of(
            "/app/uploads", "/app/uploads/{uploadId}/complete",
            "/sites/{siteId}/uploads", "/sites/{siteId}/uploads/{uploadId}/complete",
            "/app/plugins/{id}/enable", "/app/plugins/{id}/disable", "/app/plugins/{id}/retry",
            "/app/users/{id}/suspend", "/app/users/{id}/resume",
            "/sites/{siteId}/users/{id}/suspend", "/sites/{siteId}/users/{id}/resume",
            "/app/site-superadmins/{id}/enable", "/app/site-superadmins/{id}/disable",
            "/app/site-templates/{id}/reset", "/app/kernel-settings/{key}/adopt",
            "/sites/{siteId}/pages/{slug}/preview", "/sites/{siteId}/fragments/{name}/reload",
            "/app/sso/{id}/check");

    private static final Set<String> CHANGES_WITHOUT_A_DRY_RUN = Set.of(
            "POST /app/uploads", "PUT /app/uploads/{uploadId}", "POST /app/uploads/{uploadId}/complete",
            "DELETE /app/uploads/{uploadId}",
            "POST /sites/{siteId}/uploads", "PUT /sites/{siteId}/uploads/{uploadId}",
            "POST /sites/{siteId}/uploads/{uploadId}/complete", "DELETE /sites/{siteId}/uploads/{uploadId}",
            "POST /app/sites/{siteId}/backups", "POST /sites/{siteId}/backups",
            "POST /sites/{siteId}/pages/{slug}/submit", "POST /sites/{siteId}/pages/{slug}/withdraw",
            "POST /sites/{siteId}/pages/{slug}/reseed", "POST /sites/{siteId}/pages/{slug}/preview",
            "POST /sites/{siteId}/review/{slug}/return", "POST /sites/{siteId}/files/folders",
            "POST /sites/{siteId}/fragments/{name}/reload", "POST /app/sso/{id}/check");

    /** The calls of 1.4 and 1.5 with a record for a body, which keep accepting what they accepted. Nothing is added here. */
    private static final Set<String> LENIENT_BODIES = Set.of(
            "POST /app/plugins",
            "POST /app/roles",
            "POST /app/site-superadmins",
            "POST /app/site-superadmins/{id}/assign",
            "POST /app/site-superadmins/{id}/reset-password",
            "POST /app/site-superadmins/{id}/unassign",
            "POST /app/site-templates",
            "POST /app/site-templates/import",
            "POST /app/sites",
            "POST /app/sites/from-backup",
            "POST /app/sites/install-demo",
            "POST /app/sites/{siteId}/restore",
            "POST /app/uploads",
            "POST /app/users",
            "POST /app/users/{id}/reset-password",
            "POST /sites/{siteId}/restore",
            "POST /sites/{siteId}/roles",
            "POST /sites/{siteId}/uploads",
            "POST /sites/{siteId}/users",
            "POST /sites/{siteId}/users/{id}/reset-password",
            "PUT /app/default-site",
            "PUT /app/site-templates/{id}/files/{name}");

    private record Call(String name, RequestMethod verb, String path, HandlerMethod handler) {
    }

    private static Set<Call> calls() throws Exception {
        ClassPathScanningCandidateComponentProvider scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<Call> calls = new java.util.LinkedHashSet<>();
        for (var found : scan.findCandidateComponents("mx.quest.runway.api")) {
            Class<?> controller = Class.forName(found.getBeanClassName());
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) {
                    continue;
                }
                for (String path : mapping.path()) {
                    for (RequestMethod verb : mapping.method()) {
                        String shown = path.replaceFirst("^/__api/v1", "");
                        calls.add(new Call(verb + " " + shown, verb, shown,
                                new HandlerMethod(org.mockito.Mockito.mock(controller), method)));
                    }
                }
            }
        }
        assertThat(calls).hasSizeGreaterThan(100);
        return calls;
    }

    private static Set<String> names(Predicate<Call> which) throws Exception {
        Set<String> names = new TreeSet<>();
        calls().stream().filter(which).forEach(call -> names.add(call.name()));
        return names;
    }

    @Test
    void everyPostThatIsNotListedTakesAKey() throws Exception {
        Set<String> without = new TreeSet<>();
        for (Call call : calls()) {
            boolean takes = java.util.Arrays.stream(call.handler().getMethod().getParameters())
                    .map(p -> p.getAnnotation(RequestHeader.class))
                    .anyMatch(h -> h != null && "Idempotency-Key".equals(h.name()));
            if (call.verb() == RequestMethod.POST && !takes) {
                without.add(call.path());
            }
        }
        assertThat(without).containsExactlyInAnyOrderElementsOf(POSTS_WITHOUT_A_KEY);
    }

    @Test
    void everyChangeThatIsNotListedHasADryRun() throws Exception {
        NoDryRunInterceptor interceptor = new NoDryRunInterceptor();
        assertThat(names(call -> call.verb() != RequestMethod.GET && !interceptor.takesDryRun(call.handler())))
                .containsExactlyInAnyOrderElementsOf(CHANGES_WITHOUT_A_DRY_RUN);
    }

    @Test
    void aDryRunIsRefusedByEveryCallThatHasNoneAndByNoOther() throws Exception {
        NoDryRunInterceptor interceptor = new NoDryRunInterceptor();
        for (Call call : calls()) {
            MockHttpServletRequest request = new MockHttpServletRequest(call.verb().name(), call.path());
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertThat(interceptor.preHandle(request, response, call.handler())).isTrue();
            request.setQueryString("limit=1&dryRun=true");
            if (interceptor.takesDryRun(call.handler())) {
                assertThat(interceptor.preHandle(request, response, call.handler())).as(call.name()).isTrue();
            } else {
                assertThatThrownBy(() -> interceptor.preHandle(request, response, call.handler())).as(call.name())
                        .isInstanceOf(ApiException.class).extracting("code").isEqualTo("operation.no-dry-run");
            }
        }
    }

    @Test
    void theDescriptionSaysWhichChangesHaveNoDryRun() throws Exception {
        for (Call call : calls()) {
            var operation = call.handler().getMethodAnnotation(io.swagger.v3.oas.annotations.Operation.class);
            if (operation != null && operation.description().contains("no dry run")) {
                assertThat(CHANGES_WITHOUT_A_DRY_RUN).contains(call.name());
            }
        }
    }

    @Test
    void everyNewBodyRefusesAFieldItDoesNotKnow() throws Exception {
        Set<String> lenient = new TreeSet<>();
        for (Call call : calls()) {
            for (Parameter parameter : call.handler().getMethod().getParameters()) {
                Class<?> body = parameter.getType();
                if (parameter.isAnnotationPresent(RequestBody.class) && body.isRecord()
                        && !body.isAnnotationPresent(StrictBody.class)) {
                    lenient.add(call.name());
                }
            }
        }
        assertThat(lenient).containsExactlyInAnyOrderElementsOf(LENIENT_BODIES);
    }
}
