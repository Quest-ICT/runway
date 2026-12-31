package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.server.PathContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPattern;

/**
 * The list of guarded changes against the console's real addresses: no rule guards an address that does not exist, and every
 * change that gives somebody a way in, named here by hand, is guarded. The behaviour itself is in SecondFactorSignInTest.
 */
@SpringBootTest
class ConfirmationGateTest {

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-gate");
        registry.add("runway.storage.external", external::toString);
        registry.add("runway.security.app-master-id", () -> "");
    }

    @Autowired
    private List<RequestMappingHandlerMapping> mappings;

    /**
     * Every other change of the two consoles, looked at one by one: it gives nobody a way in, or asks for the current
     * password itself. <b>A new {@code POST} fails the test until it is guarded or named here.</b>
     */
    private static final Set<String> NO_WAY_IN = Set.of(
            "/__admin/account", "/__admin/account/confirm", "/__admin/account/profile",
            "/__admin/account/sso/link", "/__admin/account/sso/unlink", "/__app/account/sso/link",
            "/__app/account/sso/unlink", "/__app/sso/{id}/check",
            "/__admin/account/two-factor/cancel", "/__admin/account/two-factor/forget-browsers",
            "/__admin/account/two-factor/move", "/__admin/account/two-factor/off", "/__admin/account/two-factor/on",
            "/__admin/account/two-factor/recovery-codes", "/__admin/account/two-factor/start",
            "/__admin/api-tokens/revoke", "/__admin/backups/create", "/__admin/backups/{name}/delete",
            "/__admin/config", "/__admin/config/embeds", "/__admin/config/search-engines",
            "/__admin/config/strict-policy", "/__admin/documents/delete", "/__admin/documents/toggle",
            "/__admin/documents/upload", "/__admin/fragments", "/__admin/fragments/error-pages",
            "/__admin/fragments/{name}", "/__admin/fragments/{name}/delete", "/__admin/fragments/{name}/reload",
            "/__admin/icons/generate", "/__admin/icons/{slot}/delete", "/__admin/icons/{slot}/upload",
            "/__admin/logs", "/__admin/maintenance", "/__admin/manifest", "/__admin/messages",
            "/__admin/messages/apply", "/__admin/pages/new", "/__admin/pages/{slug}", "/__admin/pages/{slug}/delete",
            "/__admin/pages/{slug}/disable", "/__admin/pages/{slug}/enable", "/__admin/pages/{slug}/preview",
            "/__admin/pages/{slug}/rename", "/__admin/pages/{slug}/reseed", "/__admin/pages/{slug}/submit",
            "/__admin/pages/{slug}/withdraw", "/__admin/plugins/{id}/settings", "/__admin/review/{slug}/approve",
            "/__admin/review/{slug}/return", "/__admin/seo", "/__admin/static/delete", "/__admin/static/folder",
            "/__admin/static/upload", "/__admin/widgets/{type}/{instance}", "/__app/account",
            "/__app/account/confirm", "/__app/account/profile", "/__app/account/two-factor/cancel",
            "/__app/account/two-factor/forget-browsers", "/__app/account/two-factor/move",
            "/__app/account/two-factor/off", "/__app/account/two-factor/on",
            "/__app/account/two-factor/recovery-codes", "/__app/account/two-factor/start",
            "/__app/api-tokens/revoke", "/__app/backups/{siteId}/save", "/__app/backups/{siteId}/{name}/delete",
            "/__app/embed-hosts", "/__app/embed-hosts/remove", "/__app/logs/levels", "/__app/plugins/restart",
            "/__app/plugins/{id}/disable", "/__app/plugins/{id}/uninstall", "/__app/script-hosts",
            "/__app/script-hosts/remove", "/__app/settings/clear-template-cache", "/__app/settings/test-email",
            "/__app/site-templates/import", "/__app/site-templates/new", "/__app/site-templates/{templateId}/delete",
            "/__app/site-templates/{templateId}/details", "/__app/site-templates/{templateId}/reset",
            "/__app/site-templates/{templateId}/reset-all", "/__app/site-templates/{templateId}/save",
            "/__app/sites/{id}/delete", "/__app/sites/{id}/disable-captcha", "/__app/sites/{id}/edit",
            "/__app/sites/{id}/resume", "/__app/sites/{id}/script-hosts", "/__app/sites/{id}/suspend");

    private static Map<PathPattern, String> rules() {
        return ConfirmationGate.GUARDED;
    }

    private Set<String> addresses(RequestMethod method) {
        Set<String> found = new TreeSet<>();
        mappings.forEach(m -> m.getHandlerMethods().keySet().stream()
                .filter(info -> info.getMethodsCondition().getMethods().contains(method))
                .forEach(info -> found.addAll(info.getPatternValues())));
        return found;
    }

    @Test
    void everyRuleGuardsARealChangeAndLeadsToARealScreen() throws Exception {
        Set<String> posts = addresses(RequestMethod.POST);
        Set<String> gets = addresses(RequestMethod.GET);
        for (Map.Entry<PathPattern, String> rule : rules().entrySet()) {
            assertThat(posts).as("%s", rule.getKey())
                    .anyMatch(p -> rule.getKey().matches(PathContainer.parsePath(p.replaceAll("\\{[^}]+}", "x"))));
            assertThat(gets).as("%s", rule.getKey()).anyMatch(g -> rule.getValue().isEmpty()
                    ? rule.getKey().matches(PathContainer.parsePath(g.replaceAll("\\{[^}]+}", "x")))
                    : g.equals(rule.getValue()) || g.startsWith(rule.getValue() + "/{"));
        }
    }

    @Test
    void everyChangeOfTheConsolesIsGuardedOrKnownToGiveNobodyAWayIn() {
        Set<PathPattern> rules = rules().keySet();
        Set<String> unguarded = new TreeSet<>();
        for (String change : addresses(RequestMethod.POST)) {
            PathContainer path = PathContainer.parsePath(change.replaceAll("\\{[^}]+}", "x"));
            if ((change.startsWith("/__app") || change.startsWith("/__admin")) && rules.stream().noneMatch(r -> r.matches(path))) {
                unguarded.add(change);
            }
        }
        assertThat(unguarded).isEqualTo(new TreeSet<>(NO_WAY_IN));
    }
}
