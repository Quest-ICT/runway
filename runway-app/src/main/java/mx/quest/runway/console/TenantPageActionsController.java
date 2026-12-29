package mx.quest.runway.console;

import java.util.Optional;
import java.util.stream.Collectors;
import mx.quest.runway.editorial.EditorialService.Outcome;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.pages.PageBlockedException;
import mx.quest.runway.ops.pages.PageOperations;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteResolver;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The tenant page mutating <b>actions</b> that are not content edits: publish/unpublish (disable/enable) and
 * re-seed. Kept off the editor controller so their distinct permission gates read cleanly.
 *
 * <p><b>Visibility is {@code DISABLE_PAGES}, content is {@code EDIT_PAGES}.</b> Disable/enable flip a page's
 * draft/published state (its public visibility), so they require {@code DISABLE_PAGES} — separate from the
 * {@code EDIT_PAGES} that authors content, so a content editor cannot publish. Re-seed only refreshes the
 * page's offline chrome copy (never what visitors see, which is pulled live from the master), so it is an
 * {@code EDIT_PAGES} action. All are bound-tenancy only.
 *
 * <p><b>Publishing follows the site's editorial level</b> ({@link EditorialService#publish}): on an enforced or
 * reviewed site the quality gate runs first and an {@code ERROR} refuses it (the findings are flashed); on a
 * reviewed site a user without {@code APPROVE_PAGES} is refused even with {@code DISABLE_PAGES} — they submit for
 * review instead. Unpublishing is never gated by the level: taking a page down needs no second opinion.
 */
@Controller
public class TenantPageActionsController {

    private final SiteResolver siteResolver;
    private final PageOperations operations;
    private final MessageSource messages;

    public TenantPageActionsController(SiteResolver siteResolver, PageOperations operations,
                                       @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.siteResolver = siteResolver;
        this.operations = operations;
        this.messages = messages;
    }

    /** Unpublish a page (make it a draft). */
    @PostMapping("/__admin/pages/{slug}/disable")
    @PreAuthorize("@authz.may('DISABLE_PAGES')")
    public String disable(@PathVariable String slug, Authentication authentication, RedirectAttributes redirect) {
        String siteId = siteId();
        try {
            operations.unpublish(caller(authentication, siteId), siteId, slug, Mode.APPLY);
        } catch (OperationException ex) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, ex));
        }
        return "redirect:/__admin/pages";
    }

    /** Publish a page (clear its draft flag). */
    @PostMapping("/__admin/pages/{slug}/enable")
    @PreAuthorize("@authz.may('DISABLE_PAGES')")
    public String enable(@PathVariable String slug, Authentication authentication, RedirectAttributes redirect) {
        String siteId = siteId();
        try {
            operations.publish(caller(authentication, siteId), siteId, slug, Mode.APPLY);
        } catch (PageBlockedException ex) {
            redirect.addFlashAttribute("error", message("op.review.blocked.publish",
                    "Not published: the page has quality errors.") + " " + reasons(ex));
        } catch (OperationException ex) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, ex));
        }
        return "redirect:/__admin/pages";
    }

    /** Refresh the page's chrome copy from its master ({@link PageOperations#reseed}), then return to the editor. */
    @PostMapping("/__admin/pages/{slug}/reseed")
    @PreAuthorize("@authz.may('EDIT_PAGES')")
    public String reseed(@PathVariable String slug, Authentication authentication, RedirectAttributes redirect) {
        String siteId = siteId();
        try {
            Optional<Outcome> done = operations.reseed(caller(authentication, siteId), siteId, slug);
            redirect.addFlashAttribute("flash", done.isEmpty()
                    ? message("op.pages.reseed.nochange", "Already in sync.")
                    : message(done.get() == Outcome.SAVED_AS_REVISION ? "op.pages.reseed.revision"
                            : "op.pages.reseed.done", "Re-seeded."));
        } catch (PageBlockedException ex) {
            redirect.addFlashAttribute("error", message("op.pages.reseed.blocked",
                    "Not re-seeded: the page is published and the result has quality errors.") + " " + reasons(ex));
        } catch (OperationException ex) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, ex));
        }
        return editor(slug);
    }

    /** Renames a page ({@link PageOperations#rename}): its id, and its path when that follows the id. */
    @PostMapping("/__admin/pages/{slug}/rename")
    @PreAuthorize("@authz.may('EDIT_PAGES')")
    public String rename(@PathVariable String slug, @RequestParam(required = false) String to,
                         Authentication authentication, RedirectAttributes redirect) {
        String siteId = siteId();
        try {
            String now = operations.rename(caller(authentication, siteId), siteId, slug, to, Mode.APPLY).slug();
            if (!now.equals(slug)) {
                redirect.addFlashAttribute("flash", messages.getMessage("op.pages.rename.done",
                        new Object[] {slug, now}, "Renamed.", LocaleContextHolder.getLocale()));
            }
            return editor(now);
        } catch (OperationException ex) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, ex));
            return editor(slug);
        }
    }

    /** Deletes a page from its editor ({@link PageOperations#delete}). */
    @PostMapping("/__admin/pages/{slug}/delete")
    @PreAuthorize("@authz.may('EDIT_PAGES')")
    public String delete(@PathVariable String slug, Authentication authentication, RedirectAttributes redirect) {
        String siteId = siteId();
        try {
            operations.delete(caller(authentication, siteId), siteId, slug, Mode.APPLY);
            redirect.addFlashAttribute("flash", messages.getMessage("op.pages.delete.done", new Object[] {slug},
                    "Deleted.", LocaleContextHolder.getLocale()));
            return "redirect:/__admin/pages";
        } catch (OperationException ex) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, ex));
            return "page.not-found".equals(ex.code()) ? "redirect:/__admin/pages" : editor(slug);
        }
    }

    /** Each blocking finding's message in the operator's language. */
    private String reasons(PageBlockedException blocked) {
        return blocked.findings().stream().map(f -> messages.getMessage("quality." + f.code(), null, f.message(),
                LocaleContextHolder.getLocale())).collect(Collectors.joining(" · "));
    }

    private static String editor(String slug) {
        return "redirect:/__admin/pages/" + slug + "/edit";
    }

    private static Caller caller(Authentication authentication, String siteId) {
        return ConsoleCallers.person(authentication, siteId);
    }

    private String message(String code, String fallback) {
        return messages.getMessage(code, null, fallback, LocaleContextHolder.getLocale());
    }

    private String siteId() {
        return siteResolver.current().map(Site::id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy"));
    }
}
