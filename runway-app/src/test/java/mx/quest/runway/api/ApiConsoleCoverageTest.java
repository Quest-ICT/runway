package mx.quest.runway.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import mx.quest.runway.endpoint.EndpointContributorRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * The console has no action the admin API forgets. Every console request mapping ({@code /__app/…}, {@code /__admin/…}) and every non-anonymous operator
 * route a plugin contributes must appear in {@code docs/api/console-coverage.yml} as one of:
 * <ul>
 *   <li>{@code api <METHOD> <path>[, <METHOD> <path>…]}: the API operations that do the same, each a live mapping;</li>
 *   <li>{@code planned <x.y.z>}: the release that brings its group to the API;</li>
 *   <li>{@code human <reason>}: why it stays with people, in a sentence;</li>
 *   <li>{@code public <reason>}: a route a plugin or the kernel serves to visitors, not a console action.</li>
 * </ul>
 * The test also fails on an entry whose console route no longer exists, so the file cannot rot. When it fails for a
 * new console route it writes the missing keys to {@code target/console-coverage-missing.yml}, ready to classify.
 */
@SpringBootTest
class ApiConsoleCoverageTest {

    private static final Path FILE = Path.of("..", "docs", "api", "console-coverage.yml");
    private static final Pattern API = Pattern.compile("api (GET|POST|PUT|PATCH|DELETE) /__api/v1/\\S+"
            + "(, (GET|POST|PUT|PATCH|DELETE) /__api/v1/\\S+)*");
    private static final Pattern PLANNED = Pattern.compile("planned \\d+\\.\\d+\\.\\d+");
    private static final Pattern HUMAN = Pattern.compile("(human|public) \\S.{10,}");

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;
    @Autowired
    private EndpointContributorRegistry endpoints;

    @Test
    void everyConsoleRouteHasAnApiOperationAPlanOrAReason() throws Exception {
        Set<String> console = new TreeSet<>();
        Set<String> api = new TreeSet<>();
        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPatternValues()) {
                for (String method : methods.isEmpty() ? List.of("ANY")
                        : methods.stream().map(Enum::name).sorted().toList()) {
                    String key = method + " " + pattern;
                    if (pattern.startsWith("/__app") || pattern.startsWith("/__admin")) {
                        console.add(key);
                    } else if (pattern.startsWith(ApiPaths.PREFIX)) {
                        api.add(key);
                    }
                }
            }
        }
        for (EndpointContributorRegistry.Match match : endpoints.matches()) {
            if (!match.route().anonymous()) {
                console.add(match.route().method() + " " + match.route().pathPattern());
            }
        }
        assertThat(console).as("console mappings found").isNotEmpty();

        Map<String, String> entries = read();
        List<String> problems = new ArrayList<>();
        Map<String, String> missing = new LinkedHashMap<>();
        for (String route : console) {
            if (!entries.containsKey(route)) {
                missing.put(route, "TODO");
            }
        }
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            String route = entry.getKey();
            String value = entry.getValue() == null ? "" : entry.getValue().trim();
            if (!console.contains(route)) {
                problems.add("no console route '" + route + "' any more; remove its entry");
            }
            if (API.matcher(value).matches()) {
                for (String operation : value.substring(4).split(", ")) {
                    if (!api.contains(operation)) {
                        problems.add(route + ": no API mapping '" + operation + "'");
                    }
                }
            } else if (!PLANNED.matcher(value).matches() && !HUMAN.matcher(value).matches()) {
                problems.add(route + ": '" + value + "' is not 'api …', 'planned x.y.z', 'human <reason>' or "
                        + "'public <reason>'");
            }
        }
        if (!missing.isEmpty()) {
            Path out = Path.of("target", "console-coverage-missing.yml");
            Files.createDirectories(out.getParent());
            StringBuilder yaml = new StringBuilder();
            missing.keySet().forEach(route -> yaml.append('"').append(route).append("\": TODO\n"));
            Files.writeString(out, yaml.toString(), StandardCharsets.UTF_8);
            problems.add(missing.size() + " console route(s) not in " + FILE + " (listed in " + out.toAbsolutePath()
                    + "): " + missing.keySet());
        }
        assertThat(problems).as("docs/api/console-coverage.yml").isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> read() throws Exception {
        Map<String, Object> raw = YAMLMapper.builder().build().readValue(Files.readString(FILE), Map.class);
        Map<String, String> routes = new LinkedHashMap<>();
        Object listed = raw.get("routes");
        if (listed instanceof Map<?, ?> map) {
            map.forEach((key, value) -> routes.put(String.valueOf(key), value == null ? "" : String.valueOf(value)));
        }
        assertThat(routes).as("the routes of " + FILE).isNotEmpty();
        return routes;
    }
}
