package mx.quest.runway.console;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.content.FragmentOperations;
import mx.quest.runway.ops.content.FragmentOperations.FragmentDetail;
import mx.quest.runway.page.FragmentTemplates;
import mx.quest.runway.site.SiteResolver;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The tenant console's <b>Fragments</b> screen ({@code /__admin/fragments}): a site manager lists, creates,
 * edits, reloads and deletes the site's reusable chrome partials — the shared layout {@code _master} and
 * any include such as {@code _head}, {@code _scripts}, {@code _nav} — over {@link FragmentTemplates}. These
 * are the {@code _}-prefixed templates the masters and pages pull by name; they are never routable and never
 * appear in the Pages list.
 *
 * <p><b>Error pages.</b> The same screen manages the site's own pages for an error status ({@code _404},
 * {@code _500}: {@code _} and a status from 400 to 599), which {@link mx.quest.runway.web.ErrorPages} renders
 * through the master. They are created from the site's {@code _master} with starter text for the status, and
 * edited, saved and deleted through the same editor and URLs as a fragment; the name decides which rule applies.
 * A fragment can still never be named like an error page.
 *
 * <p><b>Editor reuse.</b> The edit view reuses the page editor's self-hosted CodeMirror bundle (an HTML pane
 * over {@code textarea[data-cm]} and an XML pane for the optional {@code .th.xml}) via the layout's
 * {@code contentScripts} seam, so fragment authoring gets the same editing surface as page authoring without
 * a second bundle.
 *
 * <p><b>Immediate apply.</b> Every mutation ({@code save}/{@code create}/{@code delete}/{@code reload}) clears
 * the whole site chrome cache in {@link FragmentTemplates} — a fragment is inlined into its consuming masters
 * and pages, so a full clear is what actually refreshes them — and the change is live
 * on the next render.
 *
 * <p><b>Isolation.</b> The edited tenancy is <em>always</em> the bound one ({@link SiteResolver#current()}),
 * never a path/param id, and the fragment name is confined under the site's own {@code templates/} directory
 * (traversal-safe, error pages rejected). A crafted request can therefore only ever touch the current site's
 * chrome, never another site's or the application's files.
 *
 * <p>Gated by the grantable {@code CONFIGURE_SITE} permission — the gate Site config / SEO / Icons already use
 * here.
 */
@Controller
public class TenantFragmentsController {

    private final SiteResolver siteResolver;
    private final FragmentTemplates fragments;
    private final MessageSource messages;
    private final FragmentOperations operations;

    /** The statuses a site most often wants its own page for, offered when creating one. */
    static final List<Integer> SUGGESTED_ERROR_CODES = List.of(404, 410, 403, 500);

    public TenantFragmentsController(SiteResolver siteResolver, FragmentTemplates fragments,
                                     @Qualifier("operatorAwareMessageSource") MessageSource messages,
                                     FragmentOperations operations) {
        this.operations = operations;
        this.siteResolver = siteResolver;
        this.fragments = fragments;
        this.messages = messages;
    }

    @GetMapping("/__admin/fragments")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String list(Model model) {
        String siteId = currentSiteId();
        model.addAttribute("fragments", fragments.list(siteId));
        List<FragmentTemplates.FragmentInfo> errorPages = fragments.errorPages(siteId);
        Map<String, String> reasons = new LinkedHashMap<>();
        for (FragmentTemplates.FragmentInfo page : errorPages) {
            int code = Integer.parseInt(page.name().substring(1));
            HttpStatus status = HttpStatus.resolve(code);
            reasons.put(page.name(), code + (status == null ? "" : " " + status.getReasonPhrase()));
        }
        model.addAttribute("errorPages", errorPages);
        model.addAttribute("errorReasons", reasons);
        model.addAttribute("suggestedErrorCodes", SUGGESTED_ERROR_CODES.stream()
                .filter(code -> !reasons.containsKey("_" + code)).toList());
        model.addAttribute("contentTemplate", "operator/admin/fragments");
        model.addAttribute("pageTitleKey", "op.fragments.title");
        return "operator/op-layout";
    }

    /** The blank create form (a fresh fragment name + empty editors). */
    @GetMapping("/__admin/fragments/new")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String newForm(Model model) {
        editModel(model, "", "", "", true);
        return "operator/op-layout";
    }

    /** The edit form for an existing fragment; 404 if the name is unsafe or the fragment is absent. */
    @GetMapping("/__admin/fragments/{name}/edit")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String edit(@PathVariable String name, Authentication authentication, Model model) {
        String siteId = currentSiteId();
        FragmentDetail now;
        try {
            now = operations.get(ConsoleCallers.person(authentication, siteId), siteId, name);
        } catch (OperationException absent) {
            throw new ResponseStatusException(HttpStatus.valueOf(absent.kind().status()), "no such fragment");
        }
        editModel(model, name, now.html(), now.thxml() == null ? "" : now.thxml(), false);
        model.addAttribute("fingerprint", now.fingerprint());
        return "operator/op-layout";
    }

    /** Creates the site's page for an error status ({@link FragmentOperations#createErrorPage}) and opens it. */
    @PostMapping("/__admin/fragments/error-pages")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String createErrorPage(@RequestParam(required = false) String code, Authentication authentication,
                                  RedirectAttributes redirect) {
        String siteId = currentSiteId();
        return run(redirect, "redirect:/__admin/fragments", () -> {
            String name = operations.createErrorPage(ConsoleCallers.person(authentication, siteId), siteId, code,
                    Mode.APPLY).name();
            redirect.addFlashAttribute("flash", message("op.fragments.errors.created", "Error page created."));
            return "redirect:/__admin/fragments/" + name + "/edit";
        });
    }

    /** Creates a new fragment (rejects an existing name); on success redirects to its editor. */
    @PostMapping("/__admin/fragments")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String create(@RequestParam String name, @RequestParam(required = false) String html,
                         @RequestParam(required = false) String thxml, Authentication authentication,
                         RedirectAttributes redirect) {
        String siteId = currentSiteId();
        return run(redirect, "redirect:/__admin/fragments/new", () -> {
            operations.create(ConsoleCallers.person(authentication, siteId), siteId, name, html, thxml, Mode.APPLY);
            redirect.addFlashAttribute("flash", message("op.fragments.created", "Fragment created."));
            return "redirect:/__admin/fragments/" + name + "/edit";
        });
    }

    /**
     * Saves an existing fragment's or error page's sources as the editor shows them. When someone else saved it since the
     * editor was opened, nothing is written: the editor is shown again with what was typed, and saving once more replaces
     * the other version knowingly.
     */
    @PostMapping("/__admin/fragments/{name}")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String save(@PathVariable String name, @RequestParam(required = false) String html,
                       @RequestParam(required = false) String thxml,
                       @RequestParam(required = false) String fingerprint, Authentication authentication,
                       Model model, RedirectAttributes redirect) {
        String siteId = currentSiteId();
        Caller caller = ConsoleCallers.person(authentication, siteId);
        String body = html == null ? "" : html;
        return run(redirect, "redirect:/__admin/fragments", () -> {
            try {
                operations.edit(caller, siteId, name, Patch.of(html), Patch.of(thxml), fingerprint, Mode.APPLY);
            } catch (OperationException refused) {
                if (!"fragment.changed".equals(refused.code())) {
                    throw refused;
                }
                editModel(model, name, body, thxml == null ? "" : thxml, false);
                model.addAttribute("fingerprint", operations.get(caller, siteId, name).fingerprint());
                model.addAttribute("error", ConsoleCallers.message(messages, refused));
                return "operator/op-layout";
            }
            redirect.addFlashAttribute("flash", message("op.fragments.saved", "Fragment saved."));
            return "redirect:/__admin/fragments/" + name + "/edit";
        });
    }

    /** Deletes a fragment, then returns to the list. */
    @PostMapping("/__admin/fragments/{name}/delete")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String delete(@PathVariable String name, Authentication authentication, RedirectAttributes redirect) {
        String siteId = currentSiteId();
        return run(redirect, "redirect:/__admin/fragments", () -> {
            operations.delete(ConsoleCallers.person(authentication, siteId), siteId, name, Mode.APPLY);
            redirect.addFlashAttribute("flash", message("op.fragments.deleted", "Fragment deleted."));
            return "redirect:/__admin/fragments";
        });
    }

    /** Reload: clears the site's chrome cache so an out-of-band edit takes effect on the next render. */
    @PostMapping("/__admin/fragments/{name}/reload")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String reload(@PathVariable String name, Authentication authentication, RedirectAttributes redirect) {
        String siteId = currentSiteId();
        return run(redirect, "redirect:/__admin/fragments", () -> {
            operations.reload(ConsoleCallers.person(authentication, siteId), siteId, name);
            redirect.addFlashAttribute("flash", message("op.fragments.reloaded", "Fragment reloaded."));
            return "redirect:/__admin/fragments";
        });
    }

    /** Runs {@code action}; a refusal becomes the error flash on {@code refused}. */
    private String run(RedirectAttributes redirect, String refused, Supplier<String> action) {
        try {
            return action.get();
        } catch (OperationException e) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, e));
            return refused;
        }
    }

    /**
     * Populates the shared model the fragment editor needs (name, sources, create-vs-edit flag). The form
     * action is computed <b>here</b> and passed as a value: a {@code /__admin/…} literal inside a Thymeleaf
     * expression would trip the {@code __…__} preprocessing pass, so the template
     * only ever binds the string value, never a literal it must concatenate.
     */
    private void editModel(Model model, String name, String html, String thxml, boolean creating) {
        model.addAttribute("name", name);
        model.addAttribute("body", html);
        model.addAttribute("logic", thxml);
        model.addAttribute("creating", creating);
        model.addAttribute("formAction", creating ? "/__admin/fragments" : "/__admin/fragments/" + name);
        model.addAttribute("contentTemplate", "operator/admin/fragment-editor");
        model.addAttribute("contentScripts", "operator/admin/fragment-editor");
        model.addAttribute("pageTitleKey", creating ? "op.fragments.new.title" : "op.fragments.edit.title");
    }

    private String currentSiteId() {
        return siteResolver.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy")).id();
    }

    private String message(String key, String fallback) {
        return messages.getMessage(key, null, fallback, LocaleContextHolder.getLocale());
    }
}
