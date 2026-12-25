package mx.quest.runway.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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
 *   <li>the generated document lists every mapped API endpoint, every property of every schema in it has a
 *       description, and every success answer that is not a file download names its schema (an answer declared
 *       {@code ResponseEntity<?>} documents as a bare object unless its {@code @ApiResponse} gives the type);</li>
 *   <li>no two classes the API reads or answers share a schema name, which would make the document show one
 *       class's fields for the other;</li>
 *   <li>the document equals the committed {@code docs/api/openapi.json}, so each change to the API shows as a
 *       reviewable diff. When it differs the test writes the new one to {@code target/openapi.json} and says how to
 *       refresh the committed copy.</li>
 * </ol>
 *
 * <p>The checks of 1 to 3 are in {@link ApiDescriptionChecks}, which the protection module runs on its own operations.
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
        assertThat(ApiDescriptionChecks.undescribed(apiHandlers().values())).isEmpty();
    }

    /**
     * The generator names a schema after the class's simple name, and two classes with the same simple name silently
     * share one schema: the document then shows one class's fields for the other's request or answer. Every type an
     * API handler reads or answers, and every type inside one, must therefore have a schema name of its own; a
     * {@code @Schema(name = ...)} gives a duplicate one. A generic class must not fix its name, or each of its
     * parameterizations (each list's page) shares one schema.
     */
    @Test
    void noTwoTypesShareASchemaName() {
        Map<String, Set<String>> byName = ApiDescriptionChecks.schemaNames(apiHandlers().values());
        assertThat(byName).as("the walk reached the API's types").containsKeys("SiteView", "Problem");
        assertThat(ApiDescriptionChecks.shared(byName)).as("schema names used by more than one class").isEmpty();
    }

    @Test
    void theDocumentListsEveryEndpointDescribesEveryFieldAndMatchesTheCommittedCopy() throws Exception {
        JsonNode document = fetch();
        assertThat(ApiDescriptionChecks.problems(document, apiHandlers())).isEmpty();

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
        return ApiDescriptionChecks.apiHandlers(handlerMapping);
    }

    /**
     * The document as served, without the server list (it names this run's random port) and without
     * {@code info.version} (the Runway version, which changes at every release cut while the API may not).
     */
    private JsonNode fetch() throws Exception {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        String token = tokens.issue(master, new ApiTokenService.IssueRequest("describer", Realm.APPLICATION, null,
                Set.of("VIEW_APP_DASHBOARD"), 30, List.of())).token();
        ObjectNode document = ApiDescriptionChecks.fetch(listener.boundPort(), token);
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
