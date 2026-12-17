package mx.quest.runway.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The admin API describes itself to a reader with no other context:
 * <ol>
 *   <li>every API handler carries {@code @Operation} with a summary and a description, every path, query and header
 *       parameter a {@code @Parameter} description, and every component of a request record a
 *       {@code @Schema} description;</li>
 *   <li>the generated document lists every mapped API endpoint, and every property of every schema in it has a
 *       description;</li>
 *   <li>the document equals the committed {@code docs/api/openapi.json}, so each change to the API shows as a
 *       reviewable diff. When it differs the test writes the new one to {@code target/openapi.json} and says how to
 *       refresh the committed copy.</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiDescriptionCompletenessTest {

    private static final Path SNAPSHOT = Path.of("..", "docs", "api", "openapi.json");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-description");
        new UserStore(new YamlStore()).save(external.resolve("app-users.yml"), new User("app-master", "root",
                PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Pw-12345"), "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;
    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private AppUserStore appUsers;

    @Test
    void everyHandlerParameterAndRequestFieldIsDescribed() {
        List<String> problems = new ArrayList<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : apiHandlers().entrySet()) {
            Method method = entry.getValue().getMethod();
            String where = method.getDeclaringClass().getSimpleName() + "." + method.getName();
            Operation operation = AnnotatedElementUtils.findMergedAnnotation(method, Operation.class);
            if (operation == null || operation.summary().isBlank() || operation.description().isBlank()) {
                problems.add(where + ": no @Operation with a summary and a description");
            }
            java.lang.reflect.Parameter[] parameters = method.getParameters();
            for (java.lang.reflect.Parameter parameter : parameters) {
                boolean described = parameter.isAnnotationPresent(PathVariable.class)
                        || parameter.isAnnotationPresent(RequestParam.class)
                        || parameter.isAnnotationPresent(RequestHeader.class);
                if (described) {
                    Parameter doc = parameter.getAnnotation(Parameter.class);
                    if (doc == null || doc.description().isBlank()) {
                        problems.add(where + ": parameter '" + parameter.getName() + "' has no @Parameter "
                                + "description");
                    }
                }
                if (parameter.isAnnotationPresent(RequestBody.class) && parameter.getType().isRecord()) {
                    for (RecordComponent component : parameter.getType().getRecordComponents()) {
                        if (!described(component) && !described(field(parameter.getType(), component.getName()))) {
                            problems.add(where + ": request field '" + parameter.getType().getSimpleName() + "."
                                    + component.getName() + "' has no @Schema description");
                        }
                    }
                }
            }
        }
        assertThat(problems).isEmpty();
    }

    @Test
    void theDocumentListsEveryEndpointDescribesEveryFieldAndMatchesTheCommittedCopy() throws Exception {
        JsonNode document = fetch();
        Set<String> documented = new TreeSet<>();
        document.path("paths").properties().forEach(path -> path.getValue().properties()
                .forEach(op -> documented.add(op.getKey().toUpperCase(java.util.Locale.ROOT) + " " + path.getKey())));
        List<String> problems = new ArrayList<>();
        for (RequestMappingInfo info : apiHandlers().keySet()) {
            for (String pattern : info.getPatternValues()) {
                for (var method : info.getMethodsCondition().getMethods()) {
                    if (!documented.contains(method.name() + " " + pattern)) {
                        problems.add("not in the document: " + method.name() + " " + pattern);
                    }
                }
            }
        }
        document.path("components").path("schemas").properties().forEach(schema -> schema.getValue()
                .path("properties").properties().forEach(property -> {
                    if (!described(property.getValue())) {
                        problems.add("schema " + schema.getKey() + "." + property.getKey() + " has no description");
                    }
                }));
        assertThat(problems).isEmpty();

        String generated = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(document) + "\n";
        String committed = Files.exists(SNAPSHOT) ? Files.readString(SNAPSHOT, StandardCharsets.UTF_8) : "";
        if (!generated.equals(committed)) {
            Path fresh = Path.of("target", "openapi.json");
            Files.writeString(fresh, generated, StandardCharsets.UTF_8);
            throw new AssertionError("docs/api/openapi.json differs from the API as built. Review the change, then "
                    + "refresh the committed copy: cp runway-app/target/openapi.json docs/api/openapi.json");
        }
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private Map<RequestMappingInfo, HandlerMethod> apiHandlers() {
        Map<RequestMappingInfo, HandlerMethod> api = new java.util.LinkedHashMap<>();
        handlerMapping.getHandlerMethods().forEach((info, handler) -> {
            if (info.getPatternValues().stream().anyMatch(p -> p.startsWith(ApiPaths.PREFIX))
                    && !handler.getBeanType().getName().startsWith("org.springdoc")
                    && !handler.getBeanType().getSimpleName().equals("ApiDescriptionYamlController")) {
                api.put(info, handler);
            }
        });
        return api;
    }

    private static java.lang.reflect.AnnotatedElement field(Class<?> type, String name) {
        try {
            return type.getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            return null;
        }
    }

    /** Described by {@code @Schema(description)}, or for a list by {@code @ArraySchema} on it or its items. */
    private static boolean described(java.lang.reflect.AnnotatedElement element) {
        if (element == null) {
            return false;
        }
        Schema schema = element.getAnnotation(Schema.class);
        if (schema != null && !schema.description().isBlank()) {
            return true;
        }
        ArraySchema array = element.getAnnotation(ArraySchema.class);
        return array != null && (!array.arraySchema().description().isBlank()
                || !array.schema().description().isBlank());
    }

    /**
     * A property is described by its own description, by its items' description (a list), or by the description of
     * what it refers to or wraps.
     */
    private static boolean described(JsonNode property) {
        if (!property.path("description").asString("").isBlank()
                || !property.path("items").path("description").asString("").isBlank()) {
            return true;
        }
        for (String key : List.of("allOf", "oneOf", "anyOf")) {
            for (JsonNode part : property.path(key)) {
                if (!part.path("description").asString("").isBlank()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The document as served, without the server list (it names this run's random port) and without
     * {@code info.version} (the Runway version, which changes at every release cut while the API may not).
     */
    private JsonNode fetch() throws Exception {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        String token = tokens.issue(master, new ApiTokenService.IssueRequest("describer", Realm.APPLICATION, null,
                Set.of("VIEW_APP_DASHBOARD"), 30, List.of())).token();
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + listener.boundPort() + ApiPaths.APP + "/openapi.json"))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        ObjectNode document = (ObjectNode) JSON.readTree(response.body());
        assertThat(document.path("info").path("version").asString("")).as("the served version").isNotBlank();
        document.remove("servers");
        ((ObjectNode) document.get("info")).remove("version"); // the build's version: the copy must not churn with it
        return sorted(document);
    }

    /** Object keys sorted at every level, so the committed copy does not churn with the generator's ordering. */
    private static JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            ObjectNode out = JSON.createObjectNode();
            List<String> names = new ArrayList<>();
            Iterator<String> it = node.propertyNames().iterator();
            it.forEachRemaining(names::add);
            names.stream().sorted().forEach(name -> out.set(name, sorted(node.get(name))));
            return out;
        }
        if (node.isArray()) {
            var out = JSON.createArrayNode();
            node.forEach(item -> out.add(sorted(item)));
            return out;
        }
        return node;
    }
}
