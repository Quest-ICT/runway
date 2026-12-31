package mx.quest.demo;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import mx.quest.runway.spi.EndpointContributor;
import mx.quest.runway.spi.model.ExternalIdentity;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.spi.model.Route;
import mx.quest.runway.spi.model.RouteRequest;
import mx.quest.runway.spi.model.RouteResponse;
import mx.quest.runway.spi.model.SignInProvider;
import mx.quest.runway.spi.model.SignInResult;
import mx.quest.runway.spi.model.SignInStart;
import mx.quest.runway.spi.model.SurfacePosture;
import mx.quest.runway.spi.service.ExternalSignIn;
import mx.quest.runway.spi.service.Messages;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link ExternalSignIn} — signing a site's own members in through an identity provider the operator set up on
 * <i>Settings → Single sign-on</i>. The kernel holds the provider's secret and checks what it answers; the plugin learns who
 * the person is.
 *
 * <ul>
 *   <li>{@code GET /demo/sign-in} — a link per provider this site's plugins may use; with {@code ?provider=<id>} it starts,
 *       keeping the kernel's sealed state in a cookie.</li>
 *   <li>{@code GET /demo/sign-in/back} — where the provider sends the browser back. The kernel adds
 *       {@code ?sso=<provider id>}, so the address to register at the provider {@code entra} is
 *       {@code https://<the site's host>/demo/sign-in/back?sso=entra}, and {@code finish} checks it.</li>
 * </ul>
 *
 * <p>What the service leaves to a plugin, and this class does: keep the sealed state in this browser only
 * ({@link #cookieName}), limit the attempts of one address on both routes, since the kernel may ask the provider in each and
 * the request waits meanwhile, and log why a sign-in could not begin, which nobody else does.
 *
 * <p>The demo greets the person and forgets them. A real plugin would now look its member up by issuer <b>and</b> subject,
 * never by name or e-mail address, and start a session of its own with a new id. <b>For somebody it does not know, it must
 * decide whether they may be a member</b>: the provider proves everybody who has an account there.
 */
public class DemoProviderSignIn implements EndpointContributor {

    static final String START_PATH = "/demo/sign-in";
    static final String BACK_PATH = "/demo/sign-in/back";
    /**
     * Requests one client address may make per {@link DemoRateLimit#WINDOW_MILLIS}, both routes together: many people can
     * share an address, and a sign-in takes two.
     */
    static final int ATTEMPTS_PER_WINDOW = 30;

    private static final Logger log = LoggerFactory.getLogger(DemoProviderSignIn.class);

    private final ExternalSignIn signIn;
    private final Messages messages;
    private final DemoRateLimit attempts;

    public DemoProviderSignIn(ExternalSignIn signIn, Messages messages) {
        this(signIn, messages, System::currentTimeMillis);
    }

    DemoProviderSignIn(ExternalSignIn signIn, Messages messages, LongSupplier clockMillis) {
        this.signIn = signIn;
        this.messages = messages;
        this.attempts = new DemoRateLimit(ATTEMPTS_PER_WINDOW, clockMillis);
    }

    @Override
    public String key() {
        return "runway-demo/provider-sign-in";
    }

    @Override
    public List<Route> routes() {
        return List.of(new Route("GET", START_PATH, Realm.TENANT, SurfacePosture.safeDefault()),
                new Route("GET", BACK_PATH, Realm.TENANT, SurfacePosture.safeDefault()));
    }

    @Override
    public RouteResponse handle(RouteRequest req) {
        return switch (req.path()) {
            case START_PATH -> start(req);
            case BACK_PATH -> back(req);
            default -> RouteResponse.notFound();
        };
    }

    private RouteResponse start(RouteRequest req) {
        List<SignInProvider> providers = signIn.providers(req.site().id());
        String wanted = req.param("provider").orElse(null);
        if (wanted == null) {
            StringBuilder links = new StringBuilder();
            for (SignInProvider provider : providers) {
                // nofollow: a crawler has nothing to do at a provider.
                links.append("<p><a rel=\"nofollow\" href=\"").append(START_PATH).append("?provider=")
                        .append(URLEncoder.encode(provider.id(), StandardCharsets.UTF_8)).append("\">")
                        .append(text(req, "runwaydemo.signIn.continue", "Continue with {0}", provider.name())).append("</a></p>");
            }
            return page(req, 200, providers.isEmpty()
                    ? paragraph(req, "runwaydemo.signIn.none", "No provider is offered to this site's plugins.")
                    : links.toString(), null);
        }
        if (providers.stream().noneMatch(provider -> provider.id().equals(wanted))) {
            return RouteResponse.notFound();
        }
        if (!attempts.allow(req.clientIp())) {
            return tooMany(req);
        }
        SignInStart start;
        try {
            // The kernel checks that the address is on one of the site's own hosts: req.origin() comes from the browser.
            start = signIn.begin(req.site().id(), wanted, req.origin() + BACK_PATH);
        } catch (IllegalArgumentException | IllegalStateException refused) {
            // Such as a site without a host of its own, or a provider that does not answer. The kernel tells only us.
            log.warn("site '{}', provider '{}': no sign-in can begin: {}", req.site().id(), wanted, refused.getMessage());
            return page(req, 503, paragraph(req, "runwaydemo.signIn.notNow", "That provider cannot be used now."),
                    null);
        }
        return new RouteResponse(303, Map.of("Location", start.address(), "Cache-Control", "no-store",
                "Set-Cookie", cookie(req, start.sealedState(), 600)), new byte[0]);
    }

    private RouteResponse back(RouteRequest req) {
        if (!attempts.allow(req.clientIp())) {
            return tooMany(req); // the cookie stays: loading the page again in a minute can still finish
        }
        SignInResult result = signIn.finish(req.site().id(), cookieOf(req), req.query());
        String said = switch (result.outcome()) {
            case OK -> greeting(req, result.identity().orElseThrow());
            case DENIED -> paragraph(req, "runwaydemo.signIn.denied", "You did not finish at the provider.");
            case UNAVAILABLE -> paragraph(req, "runwaydemo.signIn.unavailable",
                    "The provider does not answer now. Try again later.");
            // EXPIRED, FAILED, and whatever a later SPI adds
            default -> paragraph(req, "runwaydemo.signIn.failed", "That did not work. Start again.");
        };
        // Used once, whatever became of it.
        return page(req, result.outcome() == SignInResult.Outcome.OK ? 200 : 400, said, cookie(req, "", 0));
    }

    private RouteResponse tooMany(RouteRequest req) {
        return page(req, 429, paragraph(req, "runwaydemo.signIn.limited",
                "Too many attempts from your address. Try again in a minute."), null);
    }

    private String greeting(RouteRequest req, ExternalIdentity person) {
        return paragraph(req, "runwaydemo.signIn.hello", "Hello, {0}!",
                person.name().isEmpty() ? person.subject() : person.name())
                + paragraph(req, "runwaydemo.signIn.who", "You are {0} at {1}.", person.subject(), person.issuer());
    }

    /**
     * Over https the name starts with {@code __Host-}: browsers then take the cookie only from this very host, with
     * {@code Secure}, {@code Path=/} and no {@code Domain}. With any other name, another site under the same domain could put
     * its own sign-in into a visitor's browser, and the visitor would go on as somebody else. Plain http, where browsers
     * refuse such a name, is for development.
     */
    static String cookieName(RouteRequest req) {
        return secure(req) ? "__Host-runway-demo-sign-in" : "runway-demo-sign-in";
    }

    private static boolean secure(RouteRequest req) {
        return req.origin().startsWith("https:");
    }

    /** {@code Lax}: the browser comes back from another site, and a {@code Strict} cookie would stay behind. */
    private static String cookie(RouteRequest req, String value, int seconds) {
        return cookieName(req) + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8) + "; Path=/; Max-Age=" + seconds
                + "; HttpOnly; SameSite=Lax" + (secure(req) ? "; Secure" : "");
    }

    /** The sealed state, or {@code null} when there is none or somebody damaged it: {@code finish} says EXPIRED to that. */
    private static String cookieOf(RouteRequest req) {
        for (String pair : req.headers().getOrDefault("cookie", "").split(";")) {
            String[] parts = pair.strip().split("=", 2);
            if (parts.length == 2 && parts[0].equals(cookieName(req))) {
                try {
                    return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
                } catch (IllegalArgumentException damaged) {
                    return null;
                }
            }
        }
        return null;
    }

    private String paragraph(RouteRequest req, String key, String fallback, Object... args) {
        return "<p>" + text(req, key, fallback, args) + "</p>";
    }

    /** In the visitor's language, and escaped whole: the names in it are the provider's. */
    private String text(RouteRequest req, String key, String fallback, Object... args) {
        return Html.escape(messages.site(req.site().id(), req.locale(), key, fallback, args));
    }

    private RouteResponse page(RouteRequest req, int status, String body, String setCookie) {
        Map<String, String> headers = new LinkedHashMap<>(Map.of("Content-Type", "text/html; charset=utf-8",
                "Cache-Control", "no-store"));
        if (setCookie != null) {
            headers.put("Set-Cookie", setCookie);
        }
        if (status == 429) {
            headers.put("Retry-After", "60");
        }
        return new RouteResponse(status, headers, ("<!DOCTYPE html><html lang=\"" + req.locale().toLanguageTag()
                + "\"><head><meta charset=\"utf-8\"><title>" + text(req, "runwaydemo.signIn.title", "Demo sign-in")
                + "</title></head><body>" + body + "</body></html>").getBytes(StandardCharsets.UTF_8));
    }
}
