package mx.quest.runway.console;

import java.util.List;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.spi.model.Realm;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The two <b>API tokens</b> screens: Settings → API tokens on the application console (platform tokens, for the
 * master and wildcard admins) and on a site's console (that site's tokens, for its superadmin and ADMIN-tier users).
 * Both delegate to {@link ApiTokensScreen}; every action is re-checked by the token
 * service, and {@link ConfirmationGate} asks someone with two-factor sign-in for a code before a new token string. Not reachable with a token: these paths are on the console chains, which take only signed-in people.
 */
public final class ApiTokensControllers {

    private ApiTokensControllers() {
    }

    /** Settings → API tokens on the application console. */
    @Controller
    @RequestMapping(AppScreen.PATH)
    public static class AppScreen {

        static final String PATH = "/__app/api-tokens";

        private final ApiTokensScreen screen;

        public AppScreen(ApiTokensScreen screen) {
            this.screen = screen;
        }

        @GetMapping
        public String list(Authentication authentication, Model model) {
            RunwayUserDetails actor = require(authentication);
            screen.model(model, actor, Realm.APPLICATION, null, PATH);
            return "operator/op-layout";
        }

        @PostMapping
        public String issue(@RequestParam(required = false) String name, @RequestParam(required = false) Integer days,
                            @RequestParam(required = false) String preset,
                            @RequestParam(name = "permissions", required = false) List<String> permissions,
                            @RequestParam(required = false) String cidrs, Authentication authentication,
                            RedirectAttributes redirect) {
            screen.issue(require(authentication), Realm.APPLICATION, null, name, days, preset, permissions, cidrs,
                    redirect);
            return "redirect:" + PATH;
        }

        @PostMapping("/rotate")
        public String rotate(@RequestParam String id, Authentication authentication, RedirectAttributes redirect) {
            screen.rotate(require(authentication), Realm.APPLICATION, null, id, redirect);
            return "redirect:" + PATH;
        }

        @PostMapping("/revoke")
        public String revoke(@RequestParam String id, Authentication authentication, RedirectAttributes redirect) {
            screen.revoke(require(authentication), Realm.APPLICATION, null, id, redirect);
            return "redirect:" + PATH;
        }

        @PostMapping("/reactivate")
        public String reactivate(@RequestParam String id, Authentication authentication,
                                 RedirectAttributes redirect) {
            screen.reactivate(require(authentication), Realm.APPLICATION, null, id, redirect);
            return "redirect:" + PATH;
        }

        private RunwayUserDetails require(Authentication authentication) {
            RunwayUserDetails actor = person(authentication);
            if (!screen.mayManage(actor, Realm.APPLICATION, null)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "platform API tokens are managed by the application master or a wildcard administrator");
            }
            return actor;
        }
    }

    /** Settings → API tokens on a site's console. */
    @Controller
    @RequestMapping(SiteScreen.PATH)
    public static class SiteScreen {

        static final String PATH = "/__admin/api-tokens";

        private final ApiTokensScreen screen;
        private final SiteResolver sites;

        public SiteScreen(ApiTokensScreen screen, SiteResolver sites) {
            this.screen = screen;
            this.sites = sites;
        }

        @GetMapping
        public String list(Authentication authentication, Model model) {
            String site = site();
            screen.model(model, require(authentication, site), Realm.TENANT, site, PATH);
            return "operator/op-layout";
        }

        @PostMapping
        public String issue(@RequestParam(required = false) String name, @RequestParam(required = false) Integer days,
                            @RequestParam(required = false) String preset,
                            @RequestParam(name = "permissions", required = false) List<String> permissions,
                            @RequestParam(required = false) String cidrs, Authentication authentication,
                            RedirectAttributes redirect) {
            String site = site();
            screen.issue(require(authentication, site), Realm.TENANT, site, name, days, preset, permissions, cidrs,
                    redirect);
            return "redirect:" + PATH;
        }

        @PostMapping("/rotate")
        public String rotate(@RequestParam String id, Authentication authentication, RedirectAttributes redirect) {
            String site = site();
            screen.rotate(require(authentication, site), Realm.TENANT, site, id, redirect);
            return "redirect:" + PATH;
        }

        @PostMapping("/revoke")
        public String revoke(@RequestParam String id, Authentication authentication, RedirectAttributes redirect) {
            String site = site();
            screen.revoke(require(authentication, site), Realm.TENANT, site, id, redirect);
            return "redirect:" + PATH;
        }

        @PostMapping("/reactivate")
        public String reactivate(@RequestParam String id, Authentication authentication,
                                 RedirectAttributes redirect) {
            String site = site();
            screen.reactivate(require(authentication, site), Realm.TENANT, site, id, redirect);
            return "redirect:" + PATH;
        }

        private String site() {
            return sites.current().map(Site::id).orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.NOT_FOUND, "no site is served on this host"));
        }

        private RunwayUserDetails require(Authentication authentication, String site) {
            RunwayUserDetails actor = person(authentication);
            if (!screen.mayManage(actor, Realm.TENANT, site)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "this site's API tokens are managed by its superadmin and its ADMIN-tier users");
            }
            return actor;
        }
    }

    private static RunwayUserDetails person(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof RunwayUserDetails actor) {
            return actor;
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "sign in to manage API tokens");
    }
}
