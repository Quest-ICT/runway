package mx.quest.runway.console;

import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.pages.PageOperations;
import mx.quest.runway.page.MasterTemplates;
import mx.quest.runway.page.Page;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.ui.Model;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Creates a new tenant page ({@code /__admin/pages/new}) — the two authoring shapes:
 *
 * <ul>
 *   <li><b>Born from a master</b> — the operator picks one of the tenancy's masters ({@link MasterTemplates});
 *       {@link PageScaffold#fromMaster} emits a skeleton that pulls that master's seams so the page previews
 *       finished immediately and the author only fills {@code #content};</li>
 *   <li><b>Standalone</b> — a self-contained single-document page ({@link PageScaffold#standalone}), no master.</li>
 * </ul>
 *
 * <p>New pages are created as <b>drafts</b> (never published on creation), through {@link
 * PageWriteService#create} (which refuses to clobber an existing slug and validates the page). On success the
 * operator lands in the editor for the new page; a rejection returns to the form with a flash error. Gated
 * by {@code @authz.may('EDIT_PAGES')}, bound tenancy only.
 */
@Controller
public class TenantPageNewController {

    private final SiteResolver siteResolver;
    private final MasterTemplates masters;
    private final PageOperations operations;
    private final MessageSource messages;

    public TenantPageNewController(SiteResolver siteResolver, MasterTemplates masters, PageOperations operations,
                                   @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.siteResolver = siteResolver;
        this.masters = masters;
        this.operations = operations;
        this.messages = messages;
    }

    @GetMapping("/__admin/pages/new")
    @PreAuthorize("@authz.may('EDIT_PAGES')")
    public String form(Model model) {
        Site site = boundTenancy();
        model.addAttribute("masters", masters.list(site.id()));
        model.addAttribute("pageTitleKey", "op.pages.new.title");
        model.addAttribute("contentTemplate", "operator/admin/page-new");
        return "operator/op-layout";
    }

    @PostMapping("/__admin/pages/new")
    @PreAuthorize("@authz.may('EDIT_PAGES')")
    public String create(@RequestParam String slug, @RequestParam(required = false) String title,
                         @RequestParam(required = false) String path, @RequestParam(required = false) String master,
                         Authentication authentication, RedirectAttributes redirect) {
        String siteId = boundTenancy().id();
        try {
            String created = operations.create(ConsoleCallers.person(authentication, siteId), siteId, slug, path, title,
                    master, Mode.APPLY).slug();
            redirect.addFlashAttribute("flash", message("op.pages.new.created", "Page created."));
            return "redirect:/__admin/pages/" + created + "/edit";
        } catch (OperationException ex) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, ex));
            return "redirect:/__admin/pages/new";
        }
    }

    private String message(String code, String fallback) {
        return messages.getMessage(code, null, fallback, LocaleContextHolder.getLocale());
    }

    private Site boundTenancy() {
        return siteResolver.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy"));
    }
}
