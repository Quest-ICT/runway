package mx.quest.runway.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The admin API's path rules, listener setting and problem-document shape. */
class ApiFoundationTest {

    // --- paths ---

    @Test
    void theApiNamespaceIsExactNeverAPrefixMatch() {
        assertThat(ApiPaths.isApi("/__api")).isTrue();
        assertThat(ApiPaths.isApi("/__api/v1/app/about")).isTrue();
        assertThat(ApiPaths.isApi("/__apix")).isFalse();
        assertThat(ApiPaths.isApi("/__app")).isFalse();
        assertThat(ApiPaths.isApi(null)).isFalse();
        assertThat(ApiPaths.isPlatform("/__api/v1/app")).isTrue();
        assertThat(ApiPaths.isPlatform("/__api/v1/apps")).isFalse();
    }

    @Test
    void aRefusalThatSaysWhenToRetryCarriesRetryAfter() {
        org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest("POST", "/__api/v1/app/users");
        ApiException refused = new ApiException(HttpStatus.TOO_MANY_REQUESTS, "idempotency.too-many-keys", "Wait.");
        assertThat(new ApiExceptionAdvice().api(refused, request).getHeaders().getFirst("Retry-After")).isNull();
        org.springframework.http.ResponseEntity<ApiProblem> answer = new ApiExceptionAdvice().api(
                refused.withRetryAfter(java.time.Duration.ofMinutes(2)), request);
        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(answer.getHeaders().getFirst("Retry-After")).isEqualTo("120");
        assertThat(answer.getHeaders().getFirst("Cache-Control")).isEqualTo("no-store");
        assertThat(answer.getHeaders().getContentType()).hasToString("application/problem+json");
        assertThat(answer.getBody().code()).isEqualTo("idempotency.too-many-keys");
    }

    @Test
    void aSitePathNamesItsSiteOnlyWhenTheIdIsSafe() {
        assertThat(ApiPaths.siteId("/__api/v1/sites/acme")).contains("acme");
        assertThat(ApiPaths.siteId("/__api/v1/sites/acme/backups/x")).contains("acme");
        assertThat(ApiPaths.siteId("/__api/v1/sites")).isEmpty();
        assertThat(ApiPaths.siteId("/__api/v1/sites/")).isEmpty();
        assertThat(ApiPaths.siteId("/__api/v1/sites/..")).isEmpty();
        assertThat(ApiPaths.siteId("/__api/v1/sites/a|b")).isEmpty();
        assertThat(ApiPaths.siteId("/__api/v1/app/sites/acme")).isEqualTo(Optional.empty());
    }

    // --- listener setting ---

    @Test
    void theDefaultListenerIsLoopbackPort8091() {
        RunwayApiProperties.Listen listen = new RunwayApiProperties().listenAddress();
        assertThat(listen).isEqualTo(new RunwayApiProperties.Listen("127.0.0.1", 8091));
    }

    @Test
    void offAndBlankTurnTheListenerOff() {
        assertThat(props("off").listenAddress()).isNull();
        assertThat(props("OFF").listenAddress()).isNull();
        assertThat(props(" ").listenAddress()).isNull();
        assertThat(props(null).listenAddress()).isNull();
    }

    @Test
    void ipv6LoopbackAndOtherLoopbackAddressesAreAccepted() {
        assertThat(props("[::1]:9000").listenAddress()).isEqualTo(new RunwayApiProperties.Listen("::1", 9000));
        assertThat(props("127.0.0.2:0").listenAddress()).isEqualTo(new RunwayApiProperties.Listen("127.0.0.2", 0));
    }

    @Test
    void aNonLoopbackAddressOrAHostNameFailsStartup() {
        for (String bad : new String[] {"0.0.0.0:8091", "192.168.1.5:8091", "[::]:8091", "localhost:8091",
                "example.com:8091"}) {
            assertThatThrownBy(() -> props(bad).listenAddress())
                    .as(bad).isInstanceOf(IllegalStateException.class).hasMessageContaining("loopback");
        }
    }

    @Test
    void aMalformedValueFailsStartup() {
        for (String bad : new String[] {"8091", "127.0.0.1:", ":8091", "127.0.0.1:http", "127.0.0.1:70000"}) {
            assertThatThrownBy(() -> props(bad).listenAddress()).as(bad).isInstanceOf(IllegalStateException.class);
        }
    }

    // --- problem documents ---

    @Test
    void aProblemCarriesTheRfcMembersAndItsExtensionsAtTheTopLevel() {
        ApiProblem problem = new ApiException(HttpStatus.CONFLICT, "job.busy", "Jobs are running.", "jobs",
                Map.of("jobs", java.util.List.of("j_1"))).toProblem("/__api/v1/app/restart");
        JsonNode json = JsonMapper.builder().build()
                .readTree(new String(ApiProblems.toBytes(problem), StandardCharsets.UTF_8));

        assertThat(json.get("type").asString()).isEqualTo("urn:runway:problem:job.busy");
        assertThat(json.get("title").asString()).isEqualTo("Conflict");
        assertThat(json.get("status").asInt()).isEqualTo(409);
        assertThat(json.get("code").asString()).isEqualTo("job.busy");
        assertThat(json.get("detail").asString()).isEqualTo("Jobs are running.");
        assertThat(json.get("field").asString()).isEqualTo("jobs");
        assertThat(json.get("instance").asString()).isEqualTo("/__api/v1/app/restart");
        assertThat(json.get("jobs").get(0).asString()).isEqualTo("j_1");
        assertThat(json.has("extra")).as("extension members are top-level, not nested").isFalse();
    }

    @Test
    void absentMembersAreLeftOut() {
        JsonNode json = JsonMapper.builder().build().readTree(new String(ApiProblems.toBytes(
                ApiProblem.of(HttpStatus.NOT_FOUND, "site.not-found", "No such site.", "/x")), StandardCharsets.UTF_8));
        assertThat(json.has("field")).isFalse();
        assertThat(json.has("extra")).isFalse();
    }

    private static RunwayApiProperties props(String listen) {
        RunwayApiProperties properties = new RunwayApiProperties();
        properties.setListen(listen);
        return properties;
    }
}
