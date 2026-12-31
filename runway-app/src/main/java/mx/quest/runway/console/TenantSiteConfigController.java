package mx.quest.runway.console;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.AuthzExpressions;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.sites.SiteSettingsOperations.ConfigChanged;
import mx.quest.runway.ops.sites.SiteSettingsOperations.ConfigEdit;
import mx.quest.runway.ops.sites.SiteSettingsOperations;
import mx.quest.runway.site.EditorialLevel;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteContact;
import mx.quest.runway.site.SiteContactService;
import mx.quest.runway.site.SiteLifecycleService;
import mx.quest.runway.site.SiteParamsService;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.web.RunwayCspProperties;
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
 * The tenant console's <b>Site config</b> screen ({@code /__admin/config}): a site manager edits the site's
 * settings in Runway's kernel field set —
 *
 * <ul>
 *   <li><b>display name</b> — the site's human-facing name;</li>
 *   <li><b>languages</b> — the available locales and which one is the default (the default must be among the
 *       available; validated server-side);</li>
 *   <li><b>contact</b> — the site's public contact information ({@link SiteContact}: email, phone, address);</li>
 *   <li><b>template parameters</b> — the site-level {@code params.yml} key/value editor deferred here from the
 *       page editor, reusing the page editor's exact parallel-array param rows, scoped to the site
 *       (a page's own params overlay these at render time);</li>
 *   <li><b>editorial level</b> — {@link EditorialLevel advisory, enforced or reviewed}: how strictly publishing
 *       is governed. Changing it additionally requires {@code APPROVE_PAGES}: the level is what stands between an
 *       editor and the live site, so a user who could otherwise only configure the site must not be able to
 *       switch review off and publish. Without that permission the choice is shown read-only and a posted value
 *       is ignored. A missing value keeps the current level (an older form cannot reset it to advisory).</li>
 *   <li><b>search engines</b> — visible or {@linkplain mx.quest.runway.site.SearchEngines hidden}, a form of its
 *       own ({@code POST /__admin/config/search-engines}) through the operation the admin API calls, which writes
 *       its own audit line ({@code site.search-engines-changed}).</li>
 * </ul>
 *
 * <p><b>What stays app-controlled, and why.</b> A tenant may <em>not</em> edit its {@code hosts} (host→site
 * routing is a platform concern — a tenant could otherwise hijack another site's host or the app realm) nor the
 * site {@code id} (its folder name and stable identity), nor its lifecycle ({@code status}/maintenance are
 * operator/tenant-maintenance surfaces of their own). Those fields are simply absent from this form and
 * preserved by {@link Site#withConfig}, so a crafted POST cannot change them.
 *
 * <p><b>Isolation.</b> The edited tenancy is <em>always</em> the bound one ({@link SiteResolver#current()}),
 * never a path/param id — so this screen can only ever read and write the current site's own files, and a
 * second site is provably untouched.
 *
 * <p><b>Immediate apply.</b> Each part is saved by its own store ({@link SiteLifecycleService} for the name, the
 * languages and the editorial level, {@link SiteContactService}, {@link SiteParamsService}), which publishes a
 * {@code SiteChangedEvent(UPDATED)} for a part that changed: every per-site cache drops the site's entry, on the other
 * nodes of a cluster too, so the change is live on the next request.
 *
 * <p><b>Audit.</b> A save that changed anything is recorded in the site's audit log as
 * {@code site-config.changed}, naming which parts changed ({@code name}, {@code languages}, {@code contact},
 * {@code params}, and {@code editorial=<level>}) — never the other values, since a template parameter may hold
 * something a site manager would not want copied into a journal; the editorial level is not sensitive and the
 * journal is where a reviewer looks to see when review was switched on or off.
 *
 * <p>Gated by the grantable {@code CONFIGURE_SITE} permission — the same gate as SEO/Icons.
 */
@Controller
public class TenantSiteConfigController {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(TenantSiteConfigController.class);

    private final SiteResolver siteResolver;
    private final SiteSettingsOperations operations;
    private final SiteContactService contacts;
    private final SiteParamsService siteParams;
    private final MessageSource messages;
    private final AuthzExpressions authz;

    private final mx.quest.runway.platform.EmbedHostService embedHosts;
    private final mx.quest.runway.site.SiteCspService siteCsp;
    private final RunwayCspProperties csp;
    private final mx.quest.runway.ops.sites.SiteSearchEngineOperations searchEngines;

    private final mx.quest.runway.platform.ScriptHostService scriptHosts;
    private final mx.quest.runway.ops.signin.SignInOperations signIn;

    public TenantSiteConfigController(SiteResolver siteResolver, SiteSettingsOperations operations,
                                      SiteContactService contacts, SiteParamsService siteParams,
                                      @Qualifier("operatorAwareMessageSource") MessageSource messages,
                                      AuthzExpressions authz,
                                      mx.quest.runway.platform.EmbedHostService embedHosts,
                                      mx.quest.runway.site.SiteCspService siteCsp,
                                      mx.quest.runway.ops.sites.SiteSearchEngineOperations searchEngines,
                                      RunwayCspProperties csp,
                                      mx.quest.runway.platform.ScriptHostService scriptHosts,
                                      mx.quest.runway.ops.signin.SignInOperations signIn) {
        this.signIn = signIn;
        this.scriptHosts = scriptHosts;
        this.csp = csp;
        this.searchEngines = searchEngines;
        this.embedHosts = embedHosts;
        this.siteCsp = siteCsp;
        this.authz = authz;
        this.siteResolver = siteResolver;
        this.operations = operations;
        this.contacts = contacts;
        this.siteParams = siteParams;
        this.messages = messages;
    }

    @GetMapping("/__admin/config")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String form(Model model, Authentication authentication) {
        Site site = boundTenancy();
        model.addAttribute("signIn", signIn.site(ConsoleCallers.person(authentication, site.id()), site.id()));
        model.addAttribute("site", site);
        model.addAttribute("effectiveBaseUrl", mx.quest.runway.site.SiteViews.toView(site).baseUrl());
        model.addAttribute("embedHosts", embedHosts.list());
        model.addAttribute("scriptHosts", scriptHosts.assigned(site.id()));
        model.addAttribute("embedChosen", siteCsp.chosen(site.id()));
        model.addAttribute("strictPolicy", siteCsp.strict(site.id()));
        model.addAttribute("policyUnreadable", siteCsp.unreadable(site.id()));
        model.addAttribute("policyOff", csp.getMode() == RunwayCspProperties.Mode.OFF);
        model.addAttribute("siteName", site.name());
        model.addAttribute("defaultLocale", site.defaultLocale().toLanguageTag());
        model.addAttribute("locales", site.locales());
        model.addAttribute("contact", contacts.get(site.id()));
        // Site-level template parameters as an ordered entry list, exactly like the page editor's paramEntries
        // (the .th.xml iterates a row per entry, plus a trailing blank row to add one).
        model.addAttribute("paramEntries", List.copyOf(siteParams.get(site.id()).entrySet()));
        model.addAttribute("editorialLevel", site.editorial().key());
        model.addAttribute("editorialLevels", java.util.Arrays.stream(EditorialLevel.values())
                .map(EditorialLevel::key).toList());
        model.addAttribute("mayChangeEditorial", authz.may("APPROVE_PAGES"));
        model.addAttribute("pageTitleKey", "op.config.title");
        model.addAttribute("contentTemplate", "operator/admin/site-config");
        return "operator/op-layout";
    }

    /**
     * Switches the operator's approved embed hosts on or off for this site's public pages. Only approved ids are kept
     * ({@link mx.quest.runway.site.SiteCspService#save}); the change applies on the next page.
     */
    @PostMapping("/__admin/config/embeds")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String saveEmbeds(@RequestParam(name = "hosts", required = false) List<String> hosts,
                             org.springframework.security.core.Authentication authentication,
                             RedirectAttributes redirect) {
        Site site = boundTenancy();
        // An approval withdrawn while the screen was open drops that host; the rest is saved.
        List<String> approved = embedHosts.list().stream().map(h -> h.id()).toList();
        List<String> kept = hosts == null ? List.of() : hosts.stream().filter(approved::contains).distinct().toList();
        try {
            operations.editPolicy(ConsoleCallers.person(authentication, site.id()), site.id(), Patch.keep(),
                    Patch.of(kept), Mode.APPLY);
        } catch (java.io.UncheckedIOException e) {
            return policyNotSaved(e, redirect);
        }
        redirect.addFlashAttribute("flash", messages.getMessage("op.config.embeds.saved", null,
                "Embedded content saved.", LocaleContextHolder.getLocale()));
        return "redirect:/__admin/config";
    }

    /**
     * Switches the strict security policy of this site's public pages on or off
     * ({@link mx.quest.runway.site.SiteCspService#saveStrict}); the change applies on the next page.
     */
    @PostMapping("/__admin/config/strict-policy")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String saveStrictPolicy(@RequestParam(name = "strict", defaultValue = "false") boolean strict,
                                   org.springframework.security.core.Authentication authentication,
                                   RedirectAttributes redirect) {
        Site site = boundTenancy();
        try {
            operations.editPolicy(ConsoleCallers.person(authentication, site.id()), site.id(), Patch.of(strict),
                    Patch.keep(), Mode.APPLY);
        } catch (java.io.UncheckedIOException e) {
            return policyNotSaved(e, redirect);
        }
        redirect.addFlashAttribute("flash", messages.getMessage(
                strict ? "op.config.strict.on" : "op.config.strict.off", null, "Security policy saved.",
                LocaleContextHolder.getLocale()));
        return "redirect:/__admin/config";
    }

    private String policyNotSaved(java.io.UncheckedIOException e, RedirectAttributes redirect) {
        log.warn("{}: {}", e.getMessage(), String.valueOf(e.getCause()));
        redirect.addFlashAttribute("error", messages.getMessage("op.config.strict.notSaved", null, "Not saved.",
                LocaleContextHolder.getLocale()));
        return "redirect:/__admin/config";
    }

    /** Sets whether this site's console requires a second factor, and how long a browser is remembered. */
    @PostMapping("/__admin/config/sign-in")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String saveSignIn(@RequestParam(defaultValue = "false") boolean required,
                             @RequestParam(required = false) Long rememberDays, Authentication authentication,
                             RedirectAttributes redirect) {
        Site site = boundTenancy();
        try {
            signIn.editSite(ConsoleCallers.person(authentication, site.id()), site.id(), Patch.of(required),
                    Patch.of(rememberDays), Mode.APPLY);
            redirect.addFlashAttribute("flash", message("op.signIn.saved", "Sign-in settings saved."));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (java.io.UncheckedIOException e) {
            log.warn("could not save the sign-in settings of site '{}'", site.id(), e);
            redirect.addFlashAttribute("error", message("op.config.error.save", "Could not save site settings."));
        }
        return "redirect:/__admin/config";
    }

    /**
     * Sets whether search engines may index the site, through the operation the admin API calls too
     * ({@link mx.quest.runway.ops.sites.SiteSearchEngineOperations#set}), which writes the
     * {@code site.search-engines-changed} audit line. It applies on the next request.
     */
    @PostMapping("/__admin/config/search-engines")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String saveSearchEngines(@RequestParam(name = "searchEngines", required = false) String value,
                                    Authentication authentication, RedirectAttributes redirect) {
        Site site = boundTenancy();
        try {
            var result = searchEngines.set(ConsoleCallers.person(authentication, site.id()), site.id(), value,
                    mx.quest.runway.ops.Mode.APPLY);
            boolean hidden = "hidden".equals(result.searchEngines());
            redirect.addFlashAttribute("flash", hidden
                    ? message("op.config.search.savedHidden", "Saved: search engines are asked not to index this site.")
                    : message("op.config.search.savedVisible", "Saved: search engines may index this site."));
        } catch (mx.quest.runway.ops.OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        }
        return "redirect:/__admin/config";
    }

    @PostMapping("/__admin/config")
    @PreAuthorize("@authz.may('CONFIGURE_SITE')")
    public String save(@RequestParam(required = false) String name,
                       @RequestParam(required = false) String defaultLocale,
                       @RequestParam(name = "locale", required = false) List<String> localeTags,
                       @RequestParam(required = false) String contactEmail,
                       @RequestParam(required = false) String contactPhone,
                       @RequestParam(required = false) String contactAddress,
                       @RequestParam(name = "paramKey", required = false) List<String> paramKeys,
                       @RequestParam(name = "paramValue", required = false) List<String> paramValues,
                       @RequestParam(required = false) String editorial,
                       Authentication authentication, RedirectAttributes redirect) {
        Site site = boundTenancy();
        Map<String, String> params = zipParams(paramKeys, paramValues);
        // The form's "add a language" field is posted with the ticked languages, blank unless one was typed.
        List<String> locales = localeTags == null ? List.of()
                : localeTags.stream().filter(tag -> tag != null && !tag.isBlank()).toList();
        ConfigChanged saved;
        try {
            saved = operations.editConfig(ConsoleCallers.person(authentication, site.id()), site.id(),
                    new ConfigEdit(Patch.of(name), Patch.of(defaultLocale), Patch.of(locales),
                            Patch.of(contactEmail), Patch.of(contactPhone), Patch.of(contactAddress),
                            current -> params, Patch.of(editorial)), Mode.APPLY);
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
            return "redirect:/__admin/config";
        } catch (RuntimeException e) {
            log.warn("could not save the configuration of site '{}'", site.id(), e);
            redirect.addFlashAttribute("error", message("op.config.error.save", "Could not save site settings."));
            return "redirect:/__admin/config";
        }
        List<String> orphaned = saved.pagesWithRemovedLanguages();
        String flash = orphaned.isEmpty()
                ? message("op.config.saved", "Site settings saved.")
                : message("op.config.saved.langWarn", "Saved. Some pages still declare a language you removed: ")
                        + String.join(", ", orphaned);
        if (saved.defaultLanguageChanged()) {
            // Existing pages keep their URL paths (authored for the previous default), so a slug may no longer
            // match its content language — nudge the operator to review page paths (we never rewrite them).
            flash += " " + message("op.config.saved.defaultLocaleWarn",
                    "You changed the default language — existing pages keep their URL paths, so a page's URL may "
                            + "no longer match its content language. Review each page's Path in the page editor.");
        }
        redirect.addFlashAttribute("flash", flash);
        return "redirect:/__admin/config";
    }

    /**
     * Pairs the {@code paramKey[]}/{@code paramValue[]} arrays positionally into an ordered map, mirroring the
     * page editor's {@code PageForm.zipParams}: a blank/null key is dropped, a missing value becomes empty, and
     * the last value wins on a duplicate key. {@link SiteParamsService#save} re-sanitizes (trims keys, rejects
     * nested values), so this stays deliberately thin.
     */
    private static Map<String, String> zipParams(List<String> keys, List<String> values) {
        Map<String, String> params = new LinkedHashMap<>();
        if (keys == null) {
            return params;
        }
        for (int i = 0; i < keys.size(); i++) {
            String key = keys.get(i);
            if (key == null || key.isBlank()) {
                continue;
            }
            String value = (values != null && i < values.size() && values.get(i) != null) ? values.get(i) : "";
            params.put(key.trim(), value);
        }
        return params;
    }

    private Site boundTenancy() {
        return siteResolver.current()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "no bound tenancy"));
    }

    private String message(String key, String fallback) {
        return messages.getMessage(key, null, fallback, LocaleContextHolder.getLocale());
    }
}
