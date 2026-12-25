package mx.quest.runway.console;

import java.io.IOException;
import java.io.InputStream;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.plugins.PluginOperations;
import mx.quest.runway.plugin.PluginAdminService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The plugin-management screen (the operator console's headline) and its actions, app-realm only
 * ({@code /__app/plugins}). The screen lists every install folder with its drift badge and the restart-required
 * banner, each plugin's health this boot (contained failures, refused contributions, compliance warnings, the
 * "uses host internals" badge); the actions install (upload), enable/disable, retry a quarantined plugin,
 * uninstall, and restart-to-apply (through {@link mx.quest.runway.ops.system.SystemOperations#restart}, shared with
 * the admin API).
 *
 * <p><b>Authority.</b> Plugin management is a <b>platform operation</b> reserved to the application master or a
 * wildcard admin — checked here through {@link PlatformAuthority} (the shared master/wildcard gate), <b>not</b>
 * a grantable permission (the master-only ops are a target-based guard, not a permission anyone can be
 * granted). The read-only listing is open to any authenticated app operator (the chain already restricts to
 * {@code SYSTEM_*}); every <b>mutation</b> (and the restart) re-checks the gate and answers {@code 403}
 * otherwise — proven by test.
 *
 * <p>Mutations change only the {@code external/plugins} tree and apply on the <b>next restart</b> (the locked
 * restart-to-install decision); the restart action triggers the supervised relaunch ({@link mx.quest.runway.wizard.Restarter}) and
 * returns a standalone interstitial that meta-refreshes to the console once the fresh JVM is up.
 */
@Controller
@RequestMapping("/__app/plugins")
public class PluginAdminController {

    private final PluginAdminService plugins;
    private final PlatformAuthority platformAuthority;
    private final mx.quest.runway.ops.system.SystemOperations system;
    private final PluginOperations pluginOps;
    private final mx.quest.runway.web.UploadLimits uploadLimits;
    private final MessageSource messages;

    public PluginAdminController(PluginAdminService plugins, PlatformAuthority platformAuthority,
                                 mx.quest.runway.ops.system.SystemOperations system, PluginOperations pluginOps,
                                 mx.quest.runway.web.UploadLimits uploadLimits,
                                 @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.messages = messages;
        this.uploadLimits = uploadLimits;
        this.plugins = plugins;
        this.platformAuthority = platformAuthority;
        this.system = system;
        this.pluginOps = pluginOps;
    }

    @GetMapping
    public String list(Model model) {
        model.addAttribute("plugins", plugins.list());
        model.addAttribute("restartRequired", plugins.restartRequired());
        model.addAttribute("contentTemplate", "operator/app/plugins");
        model.addAttribute("pageTitleKey", "op.plugins.title");
        return "operator/op-layout";
    }

    @PostMapping("/upload")
    public String upload(@RequestParam("file") MultipartFile file, Authentication authentication,
                         RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        if (file == null || file.isEmpty()) {
            redirect.addFlashAttribute("error", "No file was uploaded.");
            return "redirect:/__app/plugins";
        }
        if (mx.quest.runway.web.UploadLimits.over(file.getSize(), uploadLimits.pluginBytes())) {
            redirect.addFlashAttribute("error", "Install failed: the file is too large; this upload accepts at most "
                    + mx.quest.runway.web.UploadLimits.describe(uploadLimits.pluginBytes()) + ".");
            return "redirect:/__app/plugins";
        }
        try (InputStream in = file.getInputStream()) {
            PluginOperations.Installed installed = pluginOps.install(ConsoleCallers.platform(authentication), in,
                    mx.quest.runway.ops.Mode.APPLY);
            redirect.addFlashAttribute("flash", installed.enabled()
                    ? "Installed " + installed.id() + " v" + installed.version() + " — restart to apply."
                    : messages.getMessage("op.plugins.installedDisabled",
                            new Object[] {installed.id(), installed.version()}, LocaleContextHolder.getLocale()));
        } catch (OperationException e) {
            redirect.addFlashAttribute("error", e.consoleKey() != null ? refusal(e)
                    : "Install failed: " + PluginOperations.consoleMessage(e));
        } catch (IOException | RuntimeException e) {
            redirect.addFlashAttribute("error", "Install failed: " + rootMessage(e));
        }
        return "redirect:/__app/plugins";
    }

    @PostMapping("/{id}/enable")
    public String enable(@PathVariable String id, Authentication authentication, RedirectAttributes redirect) {
        return setEnabled(id, true, authentication, redirect);
    }

    @PostMapping("/{id}/disable")
    public String disable(@PathVariable String id, Authentication authentication, RedirectAttributes redirect) {
        return setEnabled(id, false, authentication, redirect);
    }

    private String setEnabled(String id, boolean enabled, Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            pluginOps.setEnabled(ConsoleCallers.platform(authentication), id, enabled, mx.quest.runway.ops.Mode.APPLY);
            redirect.addFlashAttribute("flash",
                    "Plugin '" + id + "' " + (enabled ? "enabled" : "disabled") + " — restart to apply.");
        } catch (OperationException e) {
            redirect.addFlashAttribute("error", refusal(e));
        }
        return "redirect:/__app/plugins";
    }

    /**
     * Clears a quarantined plugin's marker so the next boot tries it again. A platform
     * operation like every other mutation here; applies on restart.
     */
    @PostMapping("/{id}/retry")
    public String retry(@PathVariable String id, Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            if (pluginOps.retry(ConsoleCallers.platform(authentication), id, mx.quest.runway.ops.Mode.APPLY)
                    .quarantined()) {
                redirect.addFlashAttribute("flash", "Quarantine cleared for '" + id
                        + "' — it will be tried again on the next restart.");
            } else {
                redirect.addFlashAttribute("flash", "'" + id + "' was not quarantined.");
            }
        } catch (OperationException e) {
            redirect.addFlashAttribute("error", refusal(e));
        }
        return "redirect:/__app/plugins";
    }

    @PostMapping("/{id}/uninstall")
    public String uninstall(@PathVariable String id, Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            pluginOps.uninstall(ConsoleCallers.platform(authentication), id, mx.quest.runway.ops.Mode.APPLY);
            redirect.addFlashAttribute("flash", "Uninstalled '" + id + "' — restart to apply.");
        } catch (OperationException e) {
            redirect.addFlashAttribute("error", refusal(e));
        }
        return "redirect:/__app/plugins";
    }

    @PostMapping("/restart")
    public String restart(Authentication authentication, Model model) {
        platformAuthority.require(authentication);
        // The operation records the line and schedules the supervised relaunch after this response flushes.
        system.restart(ConsoleCallers.platform(authentication), mx.quest.runway.ops.Mode.APPLY);
        model.addAttribute("pageTitleKey", "op.plugins.restart.title");
        return "operator/restarting";
    }

    /** The refusal in the operator's language when it has a message of its own, else the cause's own words. */
    private String refusal(OperationException refused) {
        return refused.consoleKey() != null ? ConsoleCallers.message(messages, refused)
                : PluginOperations.consoleMessage(refused);
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.toString() : root.getMessage();
    }
}
