package mx.quest.runway.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.core.annotation.AnnotatedElementUtils;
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
 * The checks that an admin API describes itself to a reader with no other context, for the kernel's operations
 * ({@code ApiDescriptionCompletenessTest}) and for a module's. The protection module compiles this one file into its
 * own tests (see its pom), so it uses nothing else from this source tree.
 */
public final class ApiDescriptionChecks {

    /** Answers that are files: their body is the bytes, so they need no schema. */
    private static final Set<String> FILE_MEDIA_TYPES = Set.of("application/zip", "text/csv",
            "application/octet-stream");

    private ApiDescriptionChecks() {
    }

    /** The admin API's own handlers, without the ones that serve the description itself. */
    public static Map<RequestMappingInfo, HandlerMethod> apiHandlers(RequestMappingHandlerMapping handlerMapping) {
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

    /**
     * What {@code handlers} leave undescribed: an operation without {@code @Operation} summary and description, a
     * path, query or header parameter without a {@code @Parameter} description, a request record's component without
     * a {@code @Schema} one.
     */
    public static List<String> undescribed(Collection<HandlerMethod> handlers) {
        List<String> problems = new ArrayList<>();
        for (HandlerMethod handler : handlers) {
            Method method = handler.getMethod();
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
        return problems;
    }

    /**
     * The classes the handlers read or answer, and every class inside those, under the schema name the generator
     * gives each: the class's simple name, or its {@code @Schema(name = ...)}.
     */
    public static Map<String, Set<String>> schemaNames(Collection<HandlerMethod> handlers) {
        Map<String, Set<String>> byName = new java.util.TreeMap<>();
        Set<java.lang.reflect.Type> seen = new java.util.HashSet<>();
        for (HandlerMethod handler : handlers) {
            Method method = handler.getMethod();
            walk(method.getGenericReturnType(), byName, seen);
            for (java.lang.reflect.Parameter parameter : method.getParameters()) {
                if (parameter.isAnnotationPresent(RequestBody.class)) {
                    walk(parameter.getParameterizedType(), byName, seen);
                }
            }
            Operation operation = AnnotatedElementUtils.findMergedAnnotation(method, Operation.class);
            if (operation != null) {
                for (Content content : operation.requestBody().content()) {
                    walk(content.schema().implementation(), byName, seen);
                }
            }
            for (ApiResponse response : AnnotatedElementUtils.findMergedRepeatableAnnotations(method,
                    ApiResponse.class)) {
                for (Content content : response.content()) {
                    walk(content.schema().implementation(), byName, seen);
                    walk(content.array().schema().implementation(), byName, seen);
                }
            }
        }
        return byName;
    }

    /** The schema names more than one class has. */
    public static List<String> shared(Map<String, Set<String>> byName) {
        return byName.entrySet().stream().filter(e -> e.getValue().size() > 1)
                .map(e -> e.getKey() + " " + e.getValue()).toList();
    }

    /**
     * What the generated {@code document} lacks: an endpoint of {@code handlers}, the description of a schema's
     * property, a type that admits the {@code null} its description speaks of, the type of a success answer that is not a file, or a refusal any call can meet.
     */
    public static List<String> problems(JsonNode document, Map<RequestMappingInfo, HandlerMethod> handlers) {
        Set<String> documented = new TreeSet<>();
        document.path("paths").properties().forEach(path -> path.getValue().properties()
                .forEach(op -> documented.add(op.getKey().toUpperCase(java.util.Locale.ROOT) + " " + path.getKey())));
        List<String> problems = new ArrayList<>();
        for (RequestMappingInfo info : handlers.keySet()) {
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
                    if (property.getValue().has("$ref") && property.getValue().has("type")) {
                        problems.add("schema " + schema.getKey() + "." + property.getKey() + " is a reference and a "
                                + "type at once, which no value satisfies (give the type as one of two)");
                    }
                    if (property.getValue().path("description").asString("").contains("`null`")
                            && !admitsNull(property.getValue())) {
                        problems.add("schema " + schema.getKey() + "." + property.getKey() + " speaks of `null`, which "
                                + "its type does not admit (nullable = true)");
                    }
                }));
        document.path("paths").properties().forEach(path -> path.getValue().properties().forEach(op -> op.getValue()
                .path("responses").properties().forEach(response -> {
                    if (!response.getKey().startsWith("2")) {
                        return;
                    }
                    response.getValue().path("content").properties().forEach(media -> {
                        if (!FILE_MEDIA_TYPES.contains(media.getKey()) && untyped(media.getValue().path("schema"))) {
                            problems.add("untyped answer: " + op.getKey().toUpperCase(java.util.Locale.ROOT) + " "
                                    + path.getKey() + " " + response.getKey() + " " + media.getKey()
                                    + " (give its @ApiResponse a content schema)");
                        }
                    });
                })));
        // What any call can meet is described on every one of them (ApiDescriptionConfig.commonRefusals).
        document.path("paths").properties().forEach(path -> path.getValue().properties().forEach(op -> {
            JsonNode responses = op.getValue().path("responses");
            for (String status : responses.has("202") ? List.of("401", "403", "429", "503")
                    : List.of("401", "403", "429")) {
                if (!responses.has(status)) {
                    problems.add("no " + status + " on " + op.getKey().toUpperCase(java.util.Locale.ROOT) + " "
                            + path.getKey());
                }
            }
        }));
        return problems;
    }

    /** The description as the API listener on {@code port} serves it to {@code token}. */
    public static ObjectNode fetch(int port, String token) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + ApiPaths.APP + "/openapi.json"))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new AssertionError("the description answered " + response.statusCode() + ": " + response.body());
        }
        return (ObjectNode) JsonMapper.builder().build().readTree(response.body());
    }

    /** Records every Runway class reachable from {@code type} under its schema name, through records and fields. */
    private static void walk(java.lang.reflect.Type type, Map<String, Set<String>> byName,
                             Set<java.lang.reflect.Type> seen) {
        if (type == null || !seen.add(type)) {
            return;
        }
        if (type instanceof java.lang.reflect.ParameterizedType parameterized) {
            walk(parameterized.getRawType(), byName, seen);
            for (java.lang.reflect.Type argument : parameterized.getActualTypeArguments()) {
                walk(argument, byName, seen);
            }
        } else if (type instanceof java.lang.reflect.WildcardType wildcard) {
            for (java.lang.reflect.Type bound : wildcard.getUpperBounds()) {
                walk(bound, byName, seen);
            }
        } else if (type instanceof java.lang.reflect.GenericArrayType array) {
            walk(array.getGenericComponentType(), byName, seen);
        } else if (type instanceof Class<?> c) {
            if (c.isArray()) {
                walk(c.getComponentType(), byName, seen);
                return;
            }
            if (c.isPrimitive() || c.isEnum() || c == Void.class || !c.getName().startsWith("mx.quest.")) {
                return;
            }
            Schema schema = c.getAnnotation(Schema.class);
            boolean fixedName = schema != null && !schema.name().isBlank();
            String name = fixedName ? schema.name() : c.getSimpleName();
            byName.computeIfAbsent(name, k -> new TreeSet<>()).add(c.getName());
            if (fixedName && c.getTypeParameters().length > 0) {
                // Every parameterization would share the one name, so every list one item type.
                byName.get(name).add(c.getName() + "<every type argument>");
            }
            if (c.isRecord()) {
                for (RecordComponent component : c.getRecordComponents()) {
                    walk(component.getGenericType(), byName, seen);
                }
            } else {
                for (java.lang.reflect.Field field : c.getDeclaredFields()) {
                    if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                        walk(field.getGenericType(), byName, seen);
                    }
                }
            }
        }
    }

    /** Whether {@code null} is valid for a property, or for a value inside it when it is an object of names. */
    private static boolean admitsNull(JsonNode schema) {
        JsonNode type = schema.path("type");
        if (type.asString("").equals("null") || type.isArray() && type.valueStream()
                .anyMatch(t -> t.asString("").equals("null"))) {
            return true;
        }
        return schema.path("oneOf").valueStream().anyMatch(ApiDescriptionChecks::admitsNull)
                || schema.path("additionalProperties").isObject() && admitsNull(schema.path("additionalProperties"));
    }

    /** No schema, an empty one, or a bare {@code object}: a reader cannot tell what the answer holds. */
    private static boolean untyped(JsonNode schema) {
        if (schema.isMissingNode() || schema.isEmpty()) {
            return true;
        }
        return schema.size() == 1 && "object".equals(schema.path("type").asString(""));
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
}
