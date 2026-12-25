package mx.quest.runway.console;

import java.util.List;
import mx.quest.runway.authz.AuthorizationService;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.ops.system.SystemOperations;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.spi.model.Realm;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * The application-realm operator home ({@code /__app}) — a dashboard rendered through the {@code op-layout}
 * shell: at-a-glance counts (sites, application users, loaded plugins, the sites hidden from search engines) from
 * {@link SystemOperations#dashboard}, the operation the admin API calls too, plus the plugin dashboard-card host.
 * {@link OperatorModelAdvice} supplies the chrome (app topbar, plugin menu).
 *
 * <p><b>Gate.</b> The dashboard content — the counts <em>and</em> the plugin cards — needs
 * {@link Permissions#VIEW_APP_DASHBOARD}. The route itself does not: it is where every application sign-in lands,
 * so an operator without the permission gets a minimal landing (a heading and a pointer to the menu) instead of a
 * {@code 403} after a successful login. The application superadmin and {@code SYSTEMADMIN} pass as always; a
 * {@code SYSTEMOPERATOR} sees the dashboard once the permission is granted to them or one of their roles. A plugin
 * card that declares its own permission still needs it as well.
 */
@Controller
public class AppHomeController {

    private final SystemOperations system;
    private final DashboardCardRegistry cards;
    private final AuthorizationService authorization;

    public AppHomeController(SystemOperations system, DashboardCardRegistry cards,
                             AuthorizationService authorization) {
        this.system = system;
        this.cards = cards;
        this.authorization = authorization;
    }

    @GetMapping({"/__app", "/__app/"})
    public String home(Authentication authentication, Model model) {
        RunwayUserDetails principal = authentication != null
                && authentication.getPrincipal() instanceof RunwayUserDetails details ? details : null;
        boolean dashboard = principal != null
                && authorization.mayAccess(principal, Permissions.VIEW_APP_DASHBOARD, null);
        model.addAttribute("canViewDashboard", dashboard);
        if (dashboard) {
            SystemOperations.Dashboard counts = system.dashboard(ConsoleCallers.platform(authentication));
            model.addAttribute("countSites", counts.sites());
            model.addAttribute("countUsers", counts.appUsers());
            model.addAttribute("countPlugins", counts.plugins());
            model.addAttribute("hiddenCount", counts.hiddenFromSearchEnginesCount());
            // Empty for a viewer who may not list sites: the card then shows the number alone.
            model.addAttribute("hiddenSites", counts.hiddenFromSearchEngines());
        }
        model.addAttribute("dashboardCards",
                dashboard ? cards.cardsFor(Realm.APPLICATION, principal, null) : List.of());
        model.addAttribute("contentTemplate", "operator/app/home");
        model.addAttribute("pageTitleKey", "op.app.home.title");
        return "operator/op-layout";
    }
}
