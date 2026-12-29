package mx.quest.runway.ops.sites;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.console.SiteConfigInput;
import mx.quest.runway.event.HostWriteScope;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.content.HeadFieldRules;
import mx.quest.runway.page.ContentUrls;
import mx.quest.runway.page.PageStore;
import mx.quest.runway.platform.EmbedHostService;
import mx.quest.runway.platform.ScriptHostService;
import mx.quest.runway.seo.SeoConfigService;
import mx.quest.runway.seo.SiteSeoConfig;
import mx.quest.runway.site.EditorialLevel;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteContact;
import mx.quest.runway.site.SiteContactService;
import mx.quest.runway.site.SiteCspService;
import mx.quest.runway.site.SiteLifecycleService;
import mx.quest.runway.site.SiteParamsService;
import mx.quest.runway.site.SiteSettingsFile;
import mx.quest.runway.site.SiteStore;
import org.springframework.stereotype.Service;

/**
 * What a site's own managers set about it: name, languages, contact, template parameters and editorial level; search
 * and sharing tags; which third parties its pages may use; and maintenance mode. What the site console's Site config,
 * SEO and Maintenance screens and the matching calls of the admin API do.
 *
 * <p>Changes need {@code CONFIGURE_SITE} ({@code MAINTENANCE_MODE} for maintenance), and the editorial level
 * {@code APPROVE_PAGES} too. {@code READ_SITE_SETTINGS} is enough to read. Every change is written to the site's audit
 * log with the names of what changed, never the values.
 */
@Service
public class SiteSettingsOperations {

    public static final String CONFIG_CHANGED = "site-config.changed";
    public static final String SEO_CHANGED = "seo.changed";
    public static final String EMBEDS_CHANGED = "site.embeds-changed";
    public static final String STRICT_CHANGED = "site.strict-policy-changed";
    public static final String MAINTENANCE_CHANGED = "site.maintenance-changed";

    private final OperationGuard guard;
    private final SiteStore sites;
    private final SiteLifecycleService lifecycle;
    private final SiteContactService contacts;
    private final SiteParamsService siteParams;
    private final SeoConfigService seo;
    private final SiteCspService siteCsp;
    private final EmbedHostService embedHosts;
    private final ScriptHostService scriptHosts;
    private final PageStore pages;
    private final SiteLogService siteLog;

    public SiteSettingsOperations(OperationGuard guard, SiteStore sites, SiteLifecycleService lifecycle,
                                  SiteContactService contacts, SiteParamsService siteParams, SeoConfigService seo,
                                  SiteCspService siteCsp, EmbedHostService embedHosts, ScriptHostService scriptHosts,
                                  PageStore pages, SiteLogService siteLog) {
        this.guard = guard;
        this.sites = sites;
        this.lifecycle = lifecycle;
        this.contacts = contacts;
        this.siteParams = siteParams;
        this.seo = seo;
        this.siteCsp = siteCsp;
        this.embedHosts = embedHosts;
        this.scriptHosts = scriptHosts;
        this.pages = pages;
        this.siteLog = siteLog;
    }

    // --- name, languages, contact, parameters, editorial level ------------------------------------------

    /** How to reach whoever runs the site. */
    @Schema(name = "SiteContactDetails", description = "How to reach whoever runs the site; templates can show it.")
    public record ContactView(@Schema(description = "An e-mail address.", nullable = true) String email,
                              @Schema(description = "A telephone number.", nullable = true) String phone,
                              @Schema(description = "A postal address.", nullable = true) String address) {
    }

    /** The site's configuration. */
    @Schema(name = "SiteConfigView", description = "The site's configuration, as its managers set it.")
    public record ConfigView(
            @Schema(description = "The site's name.") String name,
            @Schema(description = "The default language, as a tag such as `en`; its pages have no language prefix.")
            String defaultLocale,
            @Schema(description = "Every language the site is offered in, the default first.") List<String> locales,
            @Schema(description = "How to reach whoever runs the site.") ContactView contact,
            @Schema(description = "Parameters every page can read as `${params.key}`; a page's own win. They are part "
                    + "of what visitors can see: put no secret here.") Map<String, String> params,
            @Schema(description = "`advisory` (quality findings block nothing), `enforced` (quality errors block "
                    + "publishing) or `reviewed` (enforced, and someone with `APPROVE_PAGES` approves).")
            String editorial) {
    }

    /** A changed configuration, and what to look at because of it. */
    @Schema(name = "SiteConfigChanged", description = "The configuration as it now is, and what needs a look.")
    public record ConfigChanged(
            @Schema(description = "The configuration.") ConfigView config,
            @Schema(description = "The ids of pages that are offered in a language the site no longer has; they "
                    + "still work in their other languages.") List<String> pagesWithRemovedLanguages,
            @Schema(description = "Whether the default language changed. Pages keep their addresses, so an address may "
                    + "no longer match its page's language.") boolean defaultLanguageChanged) {
    }

    /**
     * A partial change of the configuration; an unset field keeps its value.
     *
     * @param params makes the new parameters from the current ones, or {@code null} to keep them
     */
    public record ConfigEdit(Patch<String> name, Patch<String> defaultLocale, Patch<List<String>> locales,
                             Patch<String> email, Patch<String> phone, Patch<String> address,
                             UnaryOperator<Map<String, String>> params, Patch<String> editorial) {
    }

    /** The configuration. */
    public ConfigView config(Caller caller, String siteId) {
        requireReader(caller, siteId);
        return configOf(site(siteId));
    }

    /**
     * Changes the configuration; it applies on the next page. Everything is checked before anything is written. Each
     * part is then changed as it is stored at that moment, and a part whose write fails leaves the ones before it
     * changed: the audit line names exactly those.
     *
     * @throws OperationException {@code config.invalid} naming the field; {@code config.editorial-needs-approval}
     */
    public ConfigChanged editConfig(Caller caller, String siteId, ConfigEdit change, Mode mode) {
        requireConfigurer(caller, siteId);
        Site before = site(siteId);
        SiteConfigInput.Valid valid = nameAndLanguages(before, change);
        EditorialLevel level = editorial(caller, before, change.editorial());
        UnaryOperator<SiteContact> contactEdit = now -> new SiteContact(text(change.email(), now.email()),
                text(change.phone(), now.phone()), text(change.address(), now.address()));
        UnaryOperator<Map<String, String>> paramsEdit = change.params() == null ? now -> now : change.params();
        SiteContact contact = contactEdit.apply(contacts.get(siteId));
        Map<String, String> params = paramsEdit.apply(siteParams.get(siteId));

        if (mode.applies()) {
            List<String> changed = new ArrayList<>();
            // One scope around the parts: plugins hear of them once all are written.
            try (HostWriteScope scope = HostWriteScope.enter()) {
                if (change.name().set() || change.locales().set() || change.defaultLocale().set()) {
                    changed.addAll(saveNameAndLanguages(siteId, change));
                }
                if ((change.email().set() || change.phone().set() || change.address().set())
                        && contacts.update(siteId, contactEdit).written()) {
                    changed.add("contact");
                }
                if (change.params() != null && siteParams.update(siteId, paramsEdit).written()) {
                    changed.add("params");
                }
                if (level != before.editorial()) {
                    lifecycle.updateEditorial(siteId, level);
                    changed.add("editorial=" + level.key());
                }
            } catch (IOException e) {
                throw new UncheckedIOException("the configuration of " + siteId, e);
            } finally {
                if (!changed.isEmpty()) {
                    audit(caller, siteId, CONFIG_CHANGED, String.join(",", changed));
                }
            }
        }
        List<String> orphaned = pages.findAll(siteId).stream()
                .filter(p -> p.locales().stream().anyMatch(l -> ContentUrls.ownLocale(l, valid.locales()) == null))
                .map(p -> p.slug()).toList();
        ConfigView view = mode.applies() ? configOf(site(siteId)) : new ConfigView(valid.name(),
                valid.defaultLocale().toLanguageTag(), tags(valid.locales()), contactOf(contact), params, level.key());
        return new ConfigChanged(view, orphaned, !valid.defaultLocale().equals(before.defaultLocale()));
    }

    /** Saves the two over the record as it is stored at that moment; the names of what changed. */
    private List<String> saveNameAndLanguages(String siteId, ConfigEdit change) {
        List<String> changed = new ArrayList<>();
        lifecycle.changeConfig(siteId, now -> {
            SiteConfigInput.Valid v = nameAndLanguages(now, change);
            if (!v.name().equals(now.name())) {
                changed.add("name");
            }
            if (!v.locales().equals(now.locales()) || !v.defaultLocale().equals(now.defaultLocale())) {
                changed.add("languages");
            }
            return new SiteLifecycleService.Config(v.name(), v.defaultLocale(), v.locales());
        });
        return changed;
    }

    private SiteConfigInput.Valid nameAndLanguages(Site now, ConfigEdit change) {
        List<String> locales = change.locales().or(tags(now.locales()));
        for (String tag : locales == null ? List.<String>of() : locales) {
            requireTag(tag, "locales");
        }
        if (change.defaultLocale().set() && change.defaultLocale().value() != null
                && !change.defaultLocale().value().isBlank()) {
            requireTag(change.defaultLocale().value(), "defaultLocale");
        }
        try {
            return SiteConfigInput.validate(change.name().or(now.name()),
                    change.defaultLocale().or(now.defaultLocale().toLanguageTag()), locales);
        } catch (SiteConfigInput.Invalid e) {
            String field = e.messageKey().endsWith("blankName") ? "name" : "defaultLocale";
            throw new OperationException(Kind.INVALID, "config.invalid", e.getMessage(), field, Map.of())
                    .withConsoleMessage(e.messageKey());
        }
    }

    private static void requireTag(String tag, String field) {
        if (tag == null || tag.isBlank() || Locale.forLanguageTag(tag.trim()).getLanguage().isEmpty()) {
            throw new OperationException(Kind.INVALID, "config.invalid", "'" + tag + "' is not a language tag such as "
                    + "`en`, `es` or `pt-BR`.", field, Map.of()).withConsoleMessage("op.config.error.badLanguage", tag == null ? "" : tag);
        }
    }

    private EditorialLevel editorial(Caller caller, Site before, Patch<String> change) {
        String wanted = change.or(null);
        if (wanted == null || wanted.isBlank() || wanted.equals(before.editorial().key())) {
            return before.editorial();
        }
        EditorialLevel level = EditorialLevel.parseStrict(wanted).orElseThrow(() -> new OperationException(
                Kind.INVALID, "config.invalid", "`editorial` is `advisory`, `enforced` or `reviewed`.", "editorial",
                Map.of()).withConsoleMessage("op.config.error.editorial"));
        if (!guard.may(caller, Permissions.APPROVE_PAGES)) {
            throw new OperationException(Kind.FORBIDDEN, "config.editorial-needs-approval", "The editorial level "
                    + "decides who may publish without review: changing it also needs `APPROVE_PAGES`.")
                    .withConsoleMessage("op.config.error.editorialPermission");
        }
        return level;
    }

    private ConfigView configOf(Site site) {
        return new ConfigView(site.name(), site.defaultLocale().toLanguageTag(), tags(site.locales()),
                contactOf(contacts.get(site.id())), siteParams.get(site.id()), site.editorial().key());
    }

    private static ContactView contactOf(SiteContact c) {
        return new ContactView(c.email(), c.phone(), c.address());
    }

    private static List<String> tags(List<Locale> locales) {
        return locales.stream().map(Locale::toLanguageTag).toList();
    }

    // --- search and sharing tags ------------------------------------------------------------------------

    /** A partial change of the tags; {@code null} or blank clears a text. */
    public record SeoEdit(Patch<String> ogImage, Patch<String> ogType, Patch<String> twitterCard,
                          Patch<String> twitterSite, Patch<String> googleVerification, Patch<String> bingVerification,
                          Patch<String> extraHead, Patch<Boolean> documentsNoindex) {
    }

    /** The tags every page of the site carries in its head. */
    public SiteSeoConfig seo(Caller caller, String siteId) {
        requireReader(caller, siteId);
        return seo.get(siteId);
    }

    /**
     * Changes the tags; it applies on the next page.
     *
     * @throws OperationException {@code seo.invalid} naming the field
     */
    public SiteSeoConfig editSeo(Caller caller, String siteId, SeoEdit change, Mode mode) {
        requireConfigurer(caller, siteId);
        UnaryOperator<SiteSeoConfig> edit = now -> edited(now, change);
        if (!mode.applies()) {
            return edit.apply(seo.get(siteId));
        }
        try {
            SiteSettingsFile.Change<SiteSeoConfig> done = seo.update(siteId, edit);
            if (done.written()) {
                audit(caller, siteId, SEO_CHANGED, String.join(",", differing(done.before(), done.after())));
            }
            return done.after();
        } catch (IOException e) {
            throw new UncheckedIOException("the SEO settings of " + siteId, e);
        }
    }

    private static SiteSeoConfig edited(SiteSeoConfig now, SeoEdit change) {
        return new SiteSeoConfig(text(change.ogImage(), now.ogImage()),
                rule("ogType", change.ogType(), now.ogType(), HeadFieldRules::ogType),
                rule("twitterCard", change.twitterCard(), now.twitterCard(), HeadFieldRules::twitterCard),
                text(change.twitterSite(), now.twitterSite()),
                text(change.googleVerification(), now.googleVerification()),
                text(change.bingVerification(), now.bingVerification()), text(change.extraHead(), now.extraHead()),
                Boolean.TRUE.equals(change.documentsNoindex().or(now.documentsNoindex())));
    }

    private static List<String> differing(SiteSeoConfig a, SiteSeoConfig b) {
        List<String> names = new ArrayList<>();
        for (var part : SiteSeoConfig.class.getRecordComponents()) {
            try {
                if (!Objects.equals(part.getAccessor().invoke(a), part.getAccessor().invoke(b))) {
                    names.add(part.getName());
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        return names;
    }

    private static String rule(String field, Patch<String> change, String current, UnaryOperator<String> rule) {
        if (!change.set()) {
            return current;
        }
        try {
            return rule.apply(change.value());
        } catch (SiteConfigInput.Invalid e) {
            throw new OperationException(Kind.INVALID, "seo.invalid", e.getMessage(), field, Map.of())
                    .withConsoleMessage(e.messageKey());
        }
    }

    // --- the security policy of the site's pages ----------------------------------------------------------

    /** A host whose content the site's pages may show. */
    @Schema(name = "SiteEmbedHost", description = "A host the platform approved, whose content the site's pages may "
            + "show once the site switches it on.")
    public record EmbedView(
            @Schema(description = "Its id; a change names it by this.") String id,
            @Schema(description = "Its address.") String source,
            @Schema(description = "What its content may be, as directives of the security policy, such as "
                    + "`frame-src`.") List<String> directives,
            @Schema(description = "Whether the site has switched it on.") boolean on) {
    }

    /** What the site's pages may load. */
    @Schema(name = "SiteSecurityPolicy", description = "What the site's public pages may load from elsewhere.")
    public record PolicyView(
            @Schema(description = "Whether the pages get the strict policy: scripts and styles from the site's own "
                    + "files only, besides the hosts below.") boolean strict,
            @Schema(description = "The hosts the platform approved for embedded content.") List<EmbedView> embedHosts,
            @Schema(description = "The hosts whose scripts the platform lets this site run; only the platform changes "
                    + "them.") List<String> scriptHosts,
            @Schema(description = "`true` when the site's policy file cannot be read, so that the values shown are "
                    + "the last ones known; any change writes a good one.") boolean unreadable) {
    }

    /** What the site's pages may load. */
    public PolicyView policy(Caller caller, String siteId) {
        requireReader(caller, siteId);
        return policyOf(siteId, siteCsp.strict(siteId), new HashSet<>(siteCsp.chosen(siteId)));
    }

    /**
     * Changes what the site's pages may load; it applies on the next page.
     *
     * @param strict whether the strict policy applies
     * @param hosts  the ids of the embed hosts to have on, all others off
     * @throws OperationException {@code policy.unknown-host} for an id the platform has not approved
     */
    public PolicyView editPolicy(Caller caller, String siteId, Patch<Boolean> strict, Patch<List<String>> hosts,
                                 Mode mode) {
        requireConfigurer(caller, siteId);
        List<String> approved = embedHosts.list().stream().map(h -> h.id()).toList();
        List<String> wanted = hosts.set() && hosts.value() != null ? hosts.value() : List.of();
        for (String id : wanted) {
            if (!approved.contains(id)) {
                throw new OperationException(Kind.UNPROCESSABLE, "policy.unknown-host", "The platform has not approved "
                        + "an embed host '" + id + "'. Approved: " + (approved.isEmpty() ? "none"
                        : String.join(", ", approved)) + ".", "embedHosts", Map.of());
            }
        }
        boolean on = Boolean.TRUE.equals(strict.or(siteCsp.strict(siteId)));
        if (!mode.applies()) {
            return policyOf(siteId, on, hosts.set() ? new HashSet<>(wanted) : new HashSet<>(siteCsp.chosen(siteId)));
        }
        if (hosts.set()) {
            siteCsp.save(siteId, wanted);
            audit(caller, siteId, EMBEDS_CHANGED, String.join(",", siteCsp.chosen(siteId)));
        }
        if (strict.set()) {
            siteCsp.saveStrict(siteId, on);
            audit(caller, siteId, STRICT_CHANGED, on ? "on" : "off");
        }
        return policy(caller, siteId);
    }

    private PolicyView policyOf(String siteId, boolean strict, Set<String> on) {
        return new PolicyView(strict, embedHosts.list().stream().map(h -> new EmbedView(h.id(), h.source(),
                List.copyOf(h.directives()), on.contains(h.id()))).toList(),
                scriptHosts.assigned(siteId).stream().map(h -> h.source()).toList(), siteCsp.unreadable(siteId));
    }

    // --- maintenance ------------------------------------------------------------------------------------

    /** Maintenance mode. */
    @Schema(name = "SiteMaintenance", description = "Whether visitors get a maintenance page (503) instead of the "
            + "site.")
    public record MaintenanceView(
            @Schema(description = "Whether it is on.") boolean on,
            @Schema(description = "What the maintenance page says; `null` for the standard text.", nullable = true)
            String message) {
    }

    /** Whether maintenance mode is on. */
    public MaintenanceView maintenance(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.MAINTENANCE_MODE, Permissions.READ_SITE_SETTINGS);
        Site site = site(siteId);
        return new MaintenanceView(site.maintenance(), site.maintenanceMessage());
    }

    /** Switches maintenance mode; it applies on the next request. */
    public MaintenanceView editMaintenance(Caller caller, String siteId, Patch<Boolean> on, Patch<String> message,
                                           Mode mode) {
        checkMaintenance(caller, siteId);
        Site before = site(siteId);
        UnaryOperator<Site> edit = now -> now.withMaintenance(Boolean.TRUE.equals(on.or(now.maintenance())),
                message.or(now.maintenanceMessage()));
        Site after = edit.apply(before);
        if (mode.applies()) {
            SiteStore.Change done = lifecycle.changeMaintenance(siteId, edit);
            after = done.after();
            if (done.changed()) {
                audit(caller, siteId, MAINTENANCE_CHANGED, after.maintenance() == done.before().maintenance()
                        ? "message" : after.maintenance() ? "on" : "off");
            }
        }
        return new MaintenanceView(after.maintenance(), after.maintenanceMessage());
    }

    // --- shared -----------------------------------------------------------------------------------------

    /** Refuses a caller that may not switch maintenance mode, before a body is read. */
    public void checkMaintenance(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.MAINTENANCE_MODE);
    }

    /** Refuses a caller that may not configure the site, before a body is read. */
    public void requireConfigurer(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
    }

    private void requireReader(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE, Permissions.READ_SITE_SETTINGS);
    }

    private Site site(String siteId) {
        return sites.find(siteId).orElseThrow(() -> new OperationException(Kind.NOT_FOUND, "site.not-found",
                "There is no site '" + siteId + "'."));
    }

    private void audit(Caller caller, String siteId, String action, String detail) {
        siteLog.auditNow(siteId, caller.auditActor(), action, caller.withAuditDetail(detail));
    }

    private static String text(Patch<String> change, String current) {
        String value = change.or(current);
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** The parameters after {@code change} is merged in: a {@code null} value removes, a {@code null} change empties. */
    public static UnaryOperator<Map<String, String>> mergeParams(Map<String, String> change) {
        return current -> {
            Map<String, String> merged = new LinkedHashMap<>();
            if (change != null) {
                merged.putAll(current);
                change.forEach((key, value) -> {
                    if (key.isBlank()) {
                        throw new OperationException(Kind.INVALID, "config.invalid", "A parameter needs a name.",
                                "params", Map.of());
                    }
                    if (value == null) {
                        merged.remove(key.trim());
                    } else {
                        merged.put(key.trim(), value);
                    }
                });
            }
            return merged;
        };
    }
}
