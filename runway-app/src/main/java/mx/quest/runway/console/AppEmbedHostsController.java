package mx.quest.runway.console;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.platform.EmbedHostOperations;
import mx.quest.runway.ops.platform.ScriptHostOperations;
import mx.quest.runway.platform.EmbedHostService;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteCspService;
import mx.quest.runway.site.SiteStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Settings → <b>Embed hosts</b> ({@code /__app/embed-hosts}): the third-party hosts the operator approves for sites to
 * add to their own public pages' Content Security Policy, each limited to the directives chosen here
 * ({@link EmbedHostService}). A site then switches on the ones it needs on its Site config. A platform operation,
 * gated to the master and wildcard admins like the other Settings screens; every change applies on the next page.
 */
@Controller
public class AppEmbedHostsController {

    private static final String SCREEN = "/__app/embed-hosts";
    private static final String SCRIPTS = "/__app/script-hosts";

    private final EmbedHostService hosts;
    private final PlatformAuthority platformAuthority;
    private final SiteStore sites;
    private final SiteCspService siteCsp;
    private final EmbedHostOperations operations;
    private final MessageSource messages;
    private final ScriptHostOperations scripts;

    public AppEmbedHostsController(EmbedHostService hosts, PlatformAuthority platformAuthority, SiteStore sites,
                                   SiteCspService siteCsp, EmbedHostOperations operations,
                                   @Qualifier("operatorAwareMessageSource") MessageSource messages,
                                   ScriptHostOperations scripts) {
        this.scripts = scripts;
        this.hosts = hosts;
        this.platformAuthority = platformAuthority;
        this.sites = sites;
        this.siteCsp = siteCsp;
        this.operations = operations;
        this.messages = messages;
    }

    @GetMapping(SCREEN)
    public String list(Authentication authentication, Model model) {
        platformAuthority.require(authentication);
        Map<String, Integer> usage = new LinkedHashMap<>();
        for (Site site : sites.findAll()) {
            for (String id : siteCsp.chosen(site.id())) {
                usage.merge(id, 1, Integer::sum);
            }
        }
        model.addAttribute("hosts", hosts.list());
        model.addAttribute("usage", usage);
        model.addAttribute("directives", EmbedHostService.DIRECTIVES);
        model.addAttribute("scriptHosts", scripts.list(ConsoleCallers.platform(authentication)));
        model.addAttribute("contentTemplate", "operator/app/embed-hosts");
        model.addAttribute("pageTitleKey", "op.embed.title");
        return "operator/op-layout";
    }

    /** Approves a host, or replaces the entry with the same id. */
    @PostMapping(SCREEN)
    public String save(@RequestParam(required = false) String id, @RequestParam(required = false) String label,
                       @RequestParam(required = false) String source,
                       @RequestParam(name = "directives", required = false) List<String> directives,
                       Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            EmbedHostOperations.EmbedHostView saved = operations.save(ConsoleCallers.platform(authentication), id,
                    label, source, directives, Mode.APPLY);
            redirect.addFlashAttribute("flash", messages.getMessage("op.embed.saved", new Object[] {saved.label()},
                    "Saved.", LocaleContextHolder.getLocale()));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", refused.getCause() instanceof EmbedHostService.Invalid invalid
                    ? message("op.embed.invalid." + invalid.code(), invalid.getMessage()) : refused.getMessage());
        }
        return "redirect:" + SCREEN;
    }

    /** Withdraws approval; the sites that had switched it on lose it on their next page. */
    @PostMapping(SCREEN + "/remove")
    public String remove(@RequestParam String id, Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            operations.remove(ConsoleCallers.platform(authentication), id, Mode.APPLY);
            redirect.addFlashAttribute("flash", message("op.embed.removed", "Removed."));
        } catch (OperationException refused) {
            // Already gone (a second click, another operator): nothing to say, as before.
        }
        return "redirect:" + SCREEN;
    }

    /** Adds a script host, or replaces the entry with the same id. It reaches no site until it is assigned on Sites. */
    @PostMapping(SCRIPTS)
    public String saveScript(@RequestParam(required = false) String id, @RequestParam(required = false) String label,
                             @RequestParam(required = false) String source,
                             @RequestParam(name = "directives", required = false) List<String> directives,
                             Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            ScriptHostOperations.ScriptHostView saved = scripts.save(ConsoleCallers.platform(authentication), id, label,
                    source, directives, Mode.APPLY);
            redirect.addFlashAttribute("flash", messages.getMessage(
                    saved.siteCount() == 0 ? "op.scripts.saved" : "op.scripts.replaced",
                    new Object[] {saved.label(), saved.siteCount()}, "Saved.", LocaleContextHolder.getLocale()));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", refused.getCause() instanceof EmbedHostService.Invalid invalid
                    ? message("op.embed.invalid." + invalid.code(), invalid.getMessage()) : refused.getMessage());
        }
        return "redirect:" + SCREEN;
    }

    /** Withdraws a script host, from every site it is assigned to as well. */
    @PostMapping(SCRIPTS + "/remove")
    public String removeScript(@RequestParam String id, Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            scripts.remove(ConsoleCallers.platform(authentication), id, Mode.APPLY);
            redirect.addFlashAttribute("flash", message("op.scripts.removed", "Removed."));
        } catch (OperationException refused) {
            // Already gone (a second click, another operator): nothing to say.
        }
        return "redirect:" + SCREEN;
    }

    private String message(String key, String fallback) {
        return messages.getMessage(key, null, fallback, LocaleContextHolder.getLocale());
    }
}
