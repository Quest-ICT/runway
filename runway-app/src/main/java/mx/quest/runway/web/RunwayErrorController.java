package mx.quest.runway.web;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteContextFilter;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.site.SiteScriptHosts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.ApiProblems;

/**
 * Replaces Spring Boot's Whitelabel error page for every uncontrolled condition — an exception that bubbles to
 * the container, a method-not-allowed, a 404 on a reserved path. Registering an {@link ErrorController} bean
 * also removes Boot's {@code BasicErrorController} (it is {@code @ConditionalOnMissingBean(ErrorController)}),
 * so the whitelabel page is gone platform-wide. Runway's two surfaces get two treatments:
 *
 * <ul>
 *   <li><b>Public tenant pages</b> — the bound site's own {@code _<code>} error page composed through its
 *       master, with a master-independent static fallback ({@link ErrorPages}); the site stays
 *       self-contained even on errors (the {@code No fallback chrome} guarantee).</li>
 *   <li><b>Console / reserved paths</b> ({@code /__app}, {@code /__admin}, {@code /__plugin}, {@code /app/*},
 *       {@code /actuator}) — a self-contained, dependency-free styled error page: no template render and no
 *       external asset, so the error path can never recurse into the very failure it is reporting.</li>
 * </ul>
 *
 * <p>One exception: a console path that {@link ConsoleHostFilter} refused on this host gets the public treatment,
 * the same 404 as an unknown page there, so a refused host gives no hint that a console exists.
 *
 * <p>Runs on the container's {@code /error} dispatch, after the request filters have unwound, so it
 * re-resolves the site from the host (the per-request {@link SiteResolver} binding is already cleared) and
 * reads the original status/path from the {@code jakarta.servlet.RequestDispatcher.ERROR_*} attributes.
 */
@Controller
public class RunwayErrorController implements ErrorController {

    private final SiteResolver siteResolver;
    private final ErrorPages errorPages;
    /** Whether only the consoles answer on a host name ({@link SiteScriptHosts#keepsPagesOff}). */
    private final Predicate<String> noPages;

    @Autowired
    public RunwayErrorController(SiteResolver siteResolver, ErrorPages errorPages, SiteScriptHosts scripts) {
        this(siteResolver, errorPages, scripts::keepsPagesOff);
    }

    /** With a site's own error page on every name that reaches it. */
    public RunwayErrorController(SiteResolver siteResolver, ErrorPages errorPages) {
        this(siteResolver, errorPages, serverName -> false);
    }

    private RunwayErrorController(SiteResolver siteResolver, ErrorPages errorPages, Predicate<String> noPages) {
        this.noPages = noPages;
        this.siteResolver = Objects.requireNonNull(siteResolver, "siteResolver");
        this.errorPages = Objects.requireNonNull(errorPages, "errorPages");
    }

    @RequestMapping("/error")
    public ResponseEntity<String> handle(HttpServletRequest request) {
        HttpStatus status = statusOf(request);
        // The original URI as sent, decoded the way the dispatcher routed it (RequestPaths.decode): an error on
        // /%5F%5Fapp/… happened on the console, and gets the console's error page like one on /__app/….
        String path = RequestPaths.decode(originalPath(request));

        // A console path refused on this host (ConsoleHostFilter) must look like any unknown page of the site that
        // answers here: the site's own 404, never the console error page with its "Back to the console" link.
        boolean refusedConsole = request.getAttribute(ConsoleHostFilter.REFUSED_ATTRIBUTE) != null;
        // The admin API answers every error as a problem document, whatever produced it (no handler, the firewall,
        // a body limit): a program must never have to parse an HTML page.
        if (!refusedConsole && ApiPaths.isApi(path)) {
            return apiError(status, path);
        }
        // The host is asked about here too: a request refused before the site was bound carries no mark.
        boolean consoleHost = onConsoleHost(request) || siteResolver.isConsoleHost(request.getServerName());
        if (isConsoleError(request) || consoleHost) {
            String home = AppRealmPaths.isAppRealm(path) && !refusedConsole ? "/__app"
                    : path.startsWith("/__admin") || consoleHost ? "/__admin" : "/";
            return consoleError(status, home);
        }
        // Where only the consoles answer, no page of the site may, its error page included: it has the same scripts.
        if (noPages.test(request.getServerName())) {
            return errorPages.render(null, Locale.ENGLISH, status);
        }
        // A public tenant page: the site's own error page composed through its master, else the kernel's
        // master-independent static fallback. Re-resolve by host (the per-request binding is gone here).
        Optional<Site> site = siteResolver.resolve(request.getServerName());
        Locale locale = site.map(Site::defaultLocale).orElse(Locale.ENGLISH);
        return errorPages.render(site.orElse(null), locale, status);
    }

    /** The problem document for an error on an admin API path ({@link ApiProblems#ofStatus}). */
    private static ResponseEntity<String> apiError(HttpStatus status, String path) {
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(ApiProblem.MEDIA_TYPE))
                .body(new String(ApiProblems.toBytes(ApiProblems.ofStatus(status, path)), StandardCharsets.UTF_8));
    }

    /**
     * A self-contained, dependency-free error page for the operator console / reserved paths — inline CSS
     * only (no {@code /__assets}, no template), so it renders even when the console chrome or a template is
     * the cause of the error.
     */
    private static ResponseEntity<String> consoleError(HttpStatus status, String home) {
        String code = String.valueOf(status.value());
        String reason = escape(status.getReasonPhrase());
        String html = "<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                + "<meta name=\"robots\" content=\"noindex\"><title>" + code + " " + reason + "</title>"
                + "<style>" + KernelPageStyles.CONSOLE_ERROR + "</style></head><body><div class=\"card\">"
                + "<div class=\"code\">" + code + "</div>"
                + "<p class=\"reason\">" + reason + "</p>"
                + "<p class=\"msg\">The request could not be completed.</p>"
                + "<a class=\"back\" href=\"" + escape(home) + "\">Back to the console</a>"
                + "</div></body></html>";
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .body(html);
    }

    private static HttpStatus statusOf(HttpServletRequest request) {
        Object code = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        if (code instanceof Integer i) {
            HttpStatus resolved = HttpStatus.resolve(i);
            if (resolved != null) {
                return resolved;
            }
        }
        return HttpStatus.INTERNAL_SERVER_ERROR;
    }

    /**
     * Whether an error of this request is answered with the console's own error page: one on a console or reserved path,
     * unless the path was refused on this host, and every one on a site's console address. {@link CspFilter} asks too, so that a page and its policy agree.
     */
    static boolean isConsoleError(HttpServletRequest request) {
        String path = RequestPaths.decode(originalPath(request));
        return onConsoleHost(request) || request.getAttribute(ConsoleHostFilter.REFUSED_ATTRIBUTE) == null
                && (AppRealmPaths.isAppRealm(path) || path.startsWith("/__"));
    }

    /** On a site's console address no error is answered with the site's own error page, which may carry its scripts. */
    private static boolean onConsoleHost(HttpServletRequest request) {
        return request.getAttribute(SiteContextFilter.CONSOLE_HOST_ATTRIBUTE) != null;
    }

    private static String originalPath(HttpServletRequest request) {
        Object uri = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        return uri instanceof String s ? s : request.getRequestURI();
    }

    /** Escapes for HTML text AND attribute context (both quote styles), so it is safe in the {@code href} too. */
    private static String escape(String text) {
        return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
