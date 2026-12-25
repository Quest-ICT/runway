package mx.quest.runway.api.system;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.PasswordEncoders;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.security.UserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The health call with a site whose role store is invalid: every platform token learns that one site is quarantined,
 * and which one only when it may list sites.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ApiHealthQuarantineTest {

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        Path external = Files.createTempDirectory("runway-api-quarantine");
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        StorageLayout layout = StorageLayout.from(props);
        YamlStore yaml = new YamlStore();
        new SiteStore(layout, yaml).save(new Site("unannounced", "Unannounced", List.of("u.test"), Locale.ENGLISH,
                List.of(Locale.ENGLISH), null, SiteStatus.ACTIVE));
        Files.writeString(layout.siteDir("unannounced").resolve("roles.yml"),
                "roles:\n- name: a\n  realm: TENANT\n  inherits: [ghost]\n");
        new UserStore(yaml).save(external.resolve("app-users.yml"), new User("app-master", "root",
                PasswordEncoders.argon2id(PasswordStrength.STANDARD).encode("Secret-Pass-7"), "Root", "", true, true,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of()));
        registry.add("runway.storage.external", () -> external.toString());
        registry.add("runway.security.app-master-id", () -> "app-master");
    }

    @Autowired
    private ApiListener listener;
    @Autowired
    private ApiTokenService tokens;
    @Autowired
    private AppUserStore appUsers;

    @Test
    void theQuarantinedSiteIsNamedOnlyToACallerWhoMayListSites() throws Exception {
        assertThat(health("VIEW_AUDIT")).contains("\"status\":\"DEGRADED\"", "\"quarantinedSiteCount\":1",
                "\"quarantinedSites\":[]").doesNotContain("unannounced");
        assertThat(health("MANAGE_SITE_HOSTS")).contains("\"quarantinedSites\":[\"unannounced\"]",
                "\"quarantinedSiteCount\":1");
    }

    private String health(String key) throws Exception {
        RunwayUserDetails master = new RunwayUserDetails(appUsers.findByPrincipalId("app-master").orElseThrow());
        String token = tokens.issue(master, new ApiTokenService.IssueRequest("health-" + key.toLowerCase(Locale.ROOT),
                Realm.APPLICATION, null, Set.of(key), 30, List.of())).token();
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:" + listener.boundPort() + "/__api/v1/app/health"))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }
}
