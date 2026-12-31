package mx.quest.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import mx.quest.runway.spi.model.ExternalIdentity;
import mx.quest.runway.spi.model.RouteRequest;
import mx.quest.runway.spi.model.RouteResponse;
import mx.quest.runway.spi.model.SignInResult;
import mx.quest.runway.spi.model.SignInStart;
import mx.quest.runway.spi.model.SiteView;
import mx.quest.runway.spi.testkit.FakeSignIn;
import mx.quest.runway.spi.testkit.FakeSiteServices;
import org.junit.jupiter.api.Test;

class DemoProviderSignInTest {

    private static final String HTTPS = "https://acme.test";
    private static final Locale SPANISH = Locale.of("es", "MX");

    private final FakeSignIn provider = new FakeSignIn().offering("idp", "Ex<ample").offering("two", "Another")
            .onHosts("acme.test").as(new ExternalIdentity("https://idp.test", "42", "<b>Ana</b>", "", "", false));
    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final DemoProviderSignIn demo = new DemoProviderSignIn(provider, new FakeSiteServices(), clock::get);

    private static RouteRequest get(String origin, Locale locale, String path, Map<String, List<String>> query, String cookie) {
        return new RouteRequest(new SiteView("acme", "Acme", Locale.ENGLISH, List.of(Locale.ENGLISH, SPANISH), null), locale,
                "GET", path, query, cookie == null ? Map.of() : Map.of("cookie", "other=1; " + cookie), null, null,
                "192.0.2.1", origin);
    }

    private static RouteRequest get(String path, Map<String, List<String>> query, String cookie) {
        return get(HTTPS, Locale.ENGLISH, path, query, cookie);
    }

    private static String text(RouteResponse response) {
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    private RouteResponse start(String origin) {
        return demo.handle(get(origin, Locale.ENGLISH, "/demo/sign-in", Map.of("provider", List.of("idp")), null));
    }

    /** The cookie as a browser sends it back: name and value. */
    private static String sent(RouteResponse start) {
        String cookie = start.headers().get("Set-Cookie");
        return cookie.substring(0, cookie.indexOf(';'));
    }

    private static Map<String, List<String>> answer(RouteResponse start) {
        return FakeSignIn.answer(new SignInStart(start.headers().get("Location"), ""));
    }

    @Test
    void theWayThereAndBack() {
        assertTrue(text(demo.handle(get("/demo/sign-in", Map.of(), null))).contains("Continue with Ex&lt;ample"));
        RouteResponse start = start(HTTPS);
        assertEquals(303, start.status());
        RouteResponse back = demo.handle(get("/demo/sign-in/back", answer(start), sent(start)));
        assertEquals(200, back.status());
        assertTrue(text(back).contains("Hello, &lt;b&gt;Ana&lt;/b&gt;!"), text(back));
        assertTrue(text(back).contains("You are 42 at https://idp.test."), text(back));
        assertTrue(back.headers().get("Set-Cookie").contains("Max-Age=0"), "the cookie is used once");
        assertFalse(text(demo.handle(get("/demo/sign-in/back", answer(start), null))).contains("Hello"), "another browser");
    }

    /** Only a {@code __Host-} name keeps a neighbour under the same domain from planting a sign-in of its own. */
    @Test
    void overHttpsTheCookieCanOnlyComeFromThisHost() {
        RouteResponse start = start(HTTPS);
        String cookie = start.headers().get("Set-Cookie");
        assertTrue(cookie.startsWith("__Host-runway-demo-sign-in="), cookie);
        assertTrue(cookie.endsWith("; Path=/; Max-Age=600; HttpOnly; SameSite=Lax; Secure"), cookie);
        String cleared = demo.handle(get("/demo/sign-in/back", Map.of(), null)).headers().get("Set-Cookie");
        assertTrue(cleared.startsWith("__Host-runway-demo-sign-in=;") && cleared.endsWith("; Secure"), cleared);
        String planted = sent(start).substring("__Host-".length());
        assertEquals(400, demo.handle(get("/demo/sign-in/back", answer(start), planted)).status(), "a plain name is ignored");

        RouteResponse plain = start("http://acme.test");
        assertTrue(plain.headers().get("Set-Cookie").startsWith("runway-demo-sign-in="), "browsers refuse __Host- there");
        assertFalse(plain.headers().get("Set-Cookie").contains("Secure"));
        assertEquals(200, demo.handle(get("http://acme.test", Locale.ENGLISH, "/demo/sign-in/back", answer(plain),
                sent(plain))).status());
    }

    @Test
    void anAnswerOnAnotherProvidersAddressIsRefused() {
        RouteResponse start = start(HTTPS);
        Map<String, List<String>> elsewhere = new HashMap<>(answer(start));
        elsewhere.put("sso", List.of("two"));
        assertEquals(400, demo.handle(get("/demo/sign-in/back", elsewhere, sent(start))).status());
    }

    @Test
    void whatCannotWorkSaysSo() {
        assertEquals(404, demo.handle(get("/demo/sign-in", Map.of("provider", List.of("nobody")), null)).status());
        assertTrue(text(new DemoProviderSignIn(new FakeSignIn(), new FakeSiteServices()).handle(get("/demo/sign-in", Map.of(),
                null))).contains("No provider is offered to this site&#39;s plugins."));
        RouteResponse start = start(HTTPS);
        RouteResponse refused = demo.handle(get("/demo/sign-in/back", FakeSignIn.refusal(new SignInStart(start.headers()
                .get("Location"), "")), sent(start)));
        assertEquals(400, refused.status());
        assertTrue(text(refused).contains("You did not finish at the provider."));
        provider.unreachable();
        assertTrue(text(demo.handle(get("/demo/sign-in/back", answer(start), sent(start)))).contains("does not answer now"));
        assertEquals(503, start(HTTPS).status(), "the provider does not answer");
        provider.failing(SignInResult.Outcome.FAILED);
        assertEquals(503, start("https://elsewhere.test").status(), "not a host of the site");
        assertEquals(303, start(HTTPS).status());
    }

    @Test
    void aDamagedCookieIsNoCookie() {
        for (String damaged : List.of("%zz", "%", "", "ENC(x)")) {
            assertEquals(400, demo.handle(get("/demo/sign-in/back", answer(start(HTTPS)),
                    "__Host-runway-demo-sign-in=" + damaged)).status(), damaged);
        }
    }

    @Test
    void oneAddressCanOnlyTrySoOften() {
        RouteResponse start = start(HTTPS);
        for (int i = 1; i < DemoProviderSignIn.ATTEMPTS_PER_WINDOW; i++) {
            assertEquals(400, demo.handle(get("/demo/sign-in/back", Map.of(), null)).status());
        }
        RouteResponse limited = demo.handle(get("/demo/sign-in/back", answer(start), sent(start)));
        assertEquals(429, limited.status());
        assertEquals("60", limited.headers().get("Retry-After"));
        assertFalse(limited.headers().containsKey("Set-Cookie"), "the sign-in can still be finished");
        assertEquals(429, start(HTTPS).status(), "both routes count together");
        assertEquals(200, demo.handle(get("/demo/sign-in", Map.of(), null)).status(), "the list asks no provider");
        clock.addAndGet(DemoRateLimit.WINDOW_MILLIS);
        assertEquals(200, demo.handle(get("/demo/sign-in/back", answer(start), sent(start))).status());
    }

    @Test
    void thePagesSpeakTheVisitorsLanguage() throws Exception {
        Properties spanish = new Properties();
        try (var in = Files.newBufferedReader(Path.of("i18n/messages_es.properties"), StandardCharsets.UTF_8)) {
            spanish.load(in);
        }
        FakeSiteServices messages = new FakeSiteServices();
        spanish.forEach((code, text) -> messages.message("acme", (String) code, (String) text));
        String page = text(new DemoProviderSignIn(provider, messages).handle(get(HTTPS, SPANISH, "/demo/sign-in", Map.of(), null)));
        assertTrue(page.contains("<html lang=\"es-MX\">") && page.contains("Continuar con Ex&lt;ample"), page);
        assertFalse(page.contains("Continue"), page);
    }
}
