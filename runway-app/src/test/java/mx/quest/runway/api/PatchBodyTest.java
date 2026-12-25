package mx.quest.runway.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.log.LogFormatUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** A field-by-field body never shows its values, so Spring's DEBUG/TRACE log of a converted body holds no secret. */
class PatchBodyTest {

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void theTextOfABodyShowsNoValue() {
        PatchBody body = mapper.readValue("{\"smtp\":{\"password\":\"S3cret!\"},\"nodeName\":\"n1\"}", PatchBody.class);
        assertThat(body.node().get("smtp").get("password").asString()).isEqualTo("S3cret!");
        assertThat(body.toString()).isEqualTo("PatchBody[2 fields]");
        // what Spring's converter logs, at DEBUG and at TRACE
        assertThat(LogFormatUtils.formatValue(body, true)).doesNotContain("S3cret");
        assertThat(LogFormatUtils.formatValue(body, false)).doesNotContain("S3cret");
        assertThat(mapper.writeValueAsString(body)).as("it is still the body when written as JSON").contains("S3cret!");
    }

    @Test
    void aBodyThatIsNotAnObjectShowsNothingEither() {
        assertThat(mapper.readValue("\"S3cret!\"", PatchBody.class).toString()).doesNotContain("S3cret");
        assertThat(mapper.readValue("[\"S3cret!\"]", PatchBody.class).toString()).doesNotContain("S3cret");
    }

    /**
     * Spring logs every body it reads and every answer it writes through its {@code toString()}: a typed one that
     * carries a password, a secret or a token (in itself or in a record it holds) must mask it.
     */
    @Test
    void noTypedBodyOrAnswerShowsASecret() throws Exception {
        ClassPathScanningCandidateComponentProvider scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<Class<?>> types = new LinkedHashSet<>();
        for (BeanDefinition found : scan.findCandidateComponents("mx.quest.runway")) {
            for (Method method : Class.forName(found.getBeanClassName()).getDeclaredMethods()) {
                types.add(method.getReturnType());
                for (Parameter parameter : method.getParameters()) {
                    if (parameter.isAnnotationPresent(RequestBody.class)) {
                        types.add(parameter.getType());
                    }
                }
                for (ApiResponse answer : method.getAnnotationsByType(ApiResponse.class)) {
                    for (Content content : answer.content()) {
                        types.add(content.schema().implementation());
                    }
                }
            }
        }
        List<Class<?>> withSecret = types.stream().filter(PatchBodyTest::carriesSecret).toList();
        for (Class<?> type : withSecret) {
            assertThat(fill(type).toString()).as(type.getName()).doesNotContain("S3cret!");
        }
        assertThat(withSecret).as("the scan finds the bodies that carry a password").hasSizeGreaterThanOrEqualTo(4);
    }

    private static boolean carriesSecret(Class<?> type) {
        return type.isRecord() && Stream.of(type.getRecordComponents()).anyMatch(c -> namedSecret(c)
                || (c.getType() != type && carriesSecret(c.getType())));
    }

    private static boolean namedSecret(RecordComponent component) {
        return component.getType() == String.class && component.getName().toLowerCase(Locale.ROOT)
                .matches(".*(password|secret|secretkey|token|hash)");
    }

    /** The record with "S3cret!" in every text component named like a secret, records inside it included. */
    private static Object fill(Class<?> type) throws Exception {
        RecordComponent[] components = type.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            Class<?> c = types[i] = components[i].getType();
            if (c == String.class) {
                values[i] = namedSecret(components[i]) ? "S3cret!" : "x";
            } else if (c.isRecord() && c != type) {
                values[i] = fill(c);
            } else if (c.isEnum()) {
                values[i] = c.getEnumConstants()[0];
            } else if (c.isPrimitive()) {
                values[i] = Array.get(Array.newInstance(c, 1), 0);
            } else {
                values[i] = c == List.class ? List.of() : c == Set.class ? Set.of() : c == Map.class ? Map.of() : null;
            }
        }
        Constructor<?> constructor = type.getDeclaredConstructor(types);
        constructor.setAccessible(true);
        return constructor.newInstance(values);
    }

    /** A controller that binds a bare JsonNode would put its text, secrets included, back in the log. */
    @Test
    void noApiControllerBindsABareNode() throws Exception {
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java/mx/quest/runway/api"))) {
            for (Path source : sources.filter(p -> p.toString().endsWith(".java")).toList()) {
                assertThat(Files.readString(source)).as(source.toString())
                        .doesNotContainPattern("@RequestBody(\\([^)]*\\))?\\s+JsonNode");
            }
        }
    }
}
