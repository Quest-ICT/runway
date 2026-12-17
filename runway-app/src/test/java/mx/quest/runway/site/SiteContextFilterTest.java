package mx.quest.runway.site;
import mx.quest.runway.platform.TestPlatformSettings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.FilterChain;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SiteContextFilterTest {

    private static final Locale EN = Locale.ENGLISH;

    private static SiteResolver resolverWithAcme(Path tmp) {
        StorageProperties props = new StorageProperties();
        props.setExternal(tmp);
        SiteStore store = new SiteStore(StorageLayout.from(props), new YamlStore());
        store.save(new Site("acme", "Acme", List.of("acme.test"), EN, List.of(EN), null, SiteStatus.ACTIVE));
        return new SiteResolver(store, TestPlatformSettings.empty());
    }

    @Test
    void bindsResolvedSiteDuringRequestThenClears(@TempDir Path tmp) throws Exception {
        SiteResolver resolver = resolverWithAcme(tmp);
        SiteContextFilter filter = new SiteContextFilter(resolver);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setServerName("acme.test");
        String[] boundDuringRequest = new String[1];
        FilterChain chain = (req, resp) ->
                boundDuringRequest[0] = resolver.current().map(Site::id).orElse(null);

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertEquals("acme", boundDuringRequest[0], "site is bound while the chain runs");
        assertTrue(resolver.current().isEmpty(), "binding is cleared after the request");
    }

    @Test
    void unresolvedHostLeavesNoBinding(@TempDir Path tmp) throws Exception {
        SiteResolver resolver = resolverWithAcme(tmp);
        SiteContextFilter filter = new SiteContextFilter(resolver);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setServerName("unknown.test");
        String[] boundDuringRequest = {"sentinel"};
        FilterChain chain = (req, resp) ->
                boundDuringRequest[0] = resolver.current().map(Site::id).orElse(null);

        filter.doFilter(request, new MockHttpServletResponse(), chain);
        assertNull(boundDuringRequest[0], "no site bound for an unknown host");
    }

    @Test
    void anApiSitePathBindsTheNamedSiteAndIgnoresTheHost(@TempDir Path tmp) throws Exception {
        SiteResolver resolver = resolverWithAcme(tmp);
        new SiteStore(StorageLayout.from(external(tmp)), new YamlStore()).save(
                new Site("shop", "Shop", List.of("shop.test"), EN, List.of(EN), null, SiteStatus.ACTIVE));

        assertEquals("shop", boundFor(resolver, "acme.test", "/__api/v1/sites/shop/backups"),
                "the path names the site; the Host header is never consulted");
    }

    @Test
    void anApiPathForAnUnknownSiteOrThePlatformBindsNothing(@TempDir Path tmp) throws Exception {
        SiteResolver resolver = resolverWithAcme(tmp);

        assertNull(boundFor(resolver, "acme.test", "/__api/v1/sites/nope/backups"),
                "an unknown site id binds nothing, never the Host's site");
        assertNull(boundFor(resolver, "acme.test", "/__api/v1/app/sites"),
                "a platform call binds no site, so the Host's (or default) site cannot leak into it");
        assertNull(boundFor(resolver, "acme.test", "/%5F%5Fapi/v1/app/sites"),
                "an encoded spelling of the API is the API too");
    }

    private static StorageProperties external(Path tmp) {
        StorageProperties props = new StorageProperties();
        props.setExternal(tmp);
        return props;
    }

    private static String boundFor(SiteResolver resolver, String host, String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setServerName(host);
        String[] bound = {"sentinel"};
        new SiteContextFilter(resolver).doFilter(request, new MockHttpServletResponse(),
                (req, resp) -> bound[0] = resolver.current().map(Site::id).orElse(null));
        return bound[0];
    }
}
