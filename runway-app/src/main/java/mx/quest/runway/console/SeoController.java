package mx.quest.runway.console;

import java.io.UncheckedIOException;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.sites.SiteSettingsOperations.SeoEdit;
import mx.quest.runway.ops.sites.SiteSettingsOperations;
import mx.quest.runway.seo.SeoConfigService;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The tenant console's SEO screen ({@code /__admin/seo}): a site manager edits the site's core social-card
 * hints, search-engine verification tokens, and a verbatim extra-{@code <head>} block. These are the lean
 * kernel fields — the platform already emits canonical URLs, {@code hreflang} alternates and {@code robots}
 * for free, and richer concerns (analytics, consent, GEO) are contributed by plugins. Gated by the grantable
 * {@code CONFIGURE_SITE} permission; the bound tenancy is taken from the host, never a parameter.
 */
@Controller
public class SeoController {

    private final SiteResolver siteResolver;
    private final SeoConfigService seo;
    private final SiteSettingsOperations operations;
    private final MessageSource messages;

    public SeoController(SiteResolver siteResolver, SeoConfigService seo, SiteSettingsOperations operations,
                         @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.siteResolver = siteResolver;
        this.seo = seo;
        this.operations = operations;
        this.messages = messages;
    }

    @GetMapping("/__admin/seo")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String form(Model model) {
        model.addAttribute("seo", seo.get(currentSiteId()));
        model.addAttribute("contentTemplate", "operator/admin/seo");
        model.addAttribute("pageTitleKey", "op.seo.title");
        return "operator/op-layout";
    }

    @PostMapping("/__admin/seo")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String save(@RequestParam(required = false) String ogImage,
                       @RequestParam(required = false) String ogType,
                       @RequestParam(required = false) String twitterCard,
                       @RequestParam(required = false) String twitterSite,
                       @RequestParam(required = false) String googleVerification,
                       @RequestParam(required = false) String bingVerification,
                       @RequestParam(required = false) String extraHead,
                       @RequestParam(defaultValue = "false") boolean documentsNoindex,
                       Authentication authentication, RedirectAttributes redirect) {
        String siteId = currentSiteId();
        try {
            operations.editSeo(ConsoleCallers.person(authentication, siteId), siteId, new SeoEdit(Patch.of(ogImage),
                    Patch.of(ogType), Patch.of(twitterCard), Patch.of(twitterSite), Patch.of(googleVerification),
                    Patch.of(bingVerification), Patch.of(extraHead), Patch.of(documentsNoindex)), Mode.APPLY);
            redirect.addFlashAttribute("flash", message("op.seo.saved", "SEO settings saved."));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (UncheckedIOException e) {
            redirect.addFlashAttribute("error", message("op.seo.failed", "Could not save SEO settings."));
        }
        return "redirect:/__admin/seo";
    }

    private String currentSiteId() {
        return siteResolver.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy"))
                .id();
    }

    private String message(String key, String fallback) {
        return messages.getMessage(key, null, fallback, LocaleContextHolder.getLocale());
    }
}
