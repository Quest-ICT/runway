package mx.quest.runway.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import mx.quest.runway.endpoint.EndpointContributorRegistry;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteContextFilter;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.site.SiteStatus;
import mx.quest.runway.spi.EndpointContributor;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.spi.model.Route;
import mx.quest.runway.spi.model.RouteRequest;
import mx.quest.runway.spi.model.RouteResponse;
import mx.quest.runway.spi.model.SurfacePosture;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Which plugin routes work on a site's console address: a console screen's action, never the plugin's public side. */
class SiteConsoleHostFilterTest {

    private static final EndpointContributor PLUGIN = new EndpointContributor() {
        @Override
        public String key() {
            return "shop";
        }

        @Override
        public List<Route> routes() {
            return List.of(new Route("POST", "/shop/reindex", Realm.TENANT, SurfacePosture.safeDefault()),
                    Route.get("/shop/items.json", Realm.TENANT),
                    Route.anonymousPost("/shop/order", SurfacePosture.safeDefault()));
        }

        @Override
        public RouteResponse handle(RouteRequest request) {
            throw new UnsupportedOperationException();
        }
    };

    private int status(String method, String path, boolean consoleHost) throws Exception {
        return status(method, path, path, consoleHost);
    }

    private int status(String method, String sent, String path, boolean consoleHost) throws Exception {
        SiteResolver resolver = Mockito.mock(SiteResolver.class);
        Mockito.when(resolver.current()).thenReturn(java.util.Optional.of(new Site("s", "S", List.of("s.test"),
                java.util.Locale.ENGLISH, List.of(), null, SiteStatus.ACTIVE).withConsoleUrl("https://admin.s.test")));
        MockHttpServletRequest request = new MockHttpServletRequest(method, sent);
        request.setServletPath(path);
        if (consoleHost) {
            request.setAttribute(SiteContextFilter.CONSOLE_HOST_ATTRIBUTE, Boolean.TRUE);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        new SiteConsoleHostFilter(resolver, new EndpointContributorRegistry(List.of(PLUGIN))::isOperatorWrite)
                .doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    void aConsoleActionWorksOnTheConsoleHostAndThePublicSideDoesNot() throws Exception {
        assertThat(status("POST", "/shop/reindex", true)).isEqualTo(200);
        assertThat(status("GET", "/shop/reindex", true)).isEqualTo(404);
        assertThat(status("GET", "/shop/items.json", true)).isEqualTo(404);
        assertThat(status("POST", "/shop/order", true)).isEqualTo(404);
        assertThat(status("POST", "/about", true)).isEqualTo(404);
        for (String path : List.of("/shop/reindex", "/shop/order")) {
            assertThat(status("POST", path, false)).as("the public host is unchanged").isEqualTo(200);
        }
    }

    /** What the dispatcher will serve decides the exemption, never how the client spelled it. */
    @Test
    void onlyAnApiPathIsExemptAndNotAPageSpelledLikeOne() throws Exception {
        assertThat(status("GET", "/__api/v1/app/sites", true)).isEqualTo(200);
        assertThat(status("GET", "/__api/;x/../../about", "/about", true)).isEqualTo(404);
        assertThat(status("GET", "/__api/../__admin", "/__admin", false)).isEqualTo(404);
    }
}
