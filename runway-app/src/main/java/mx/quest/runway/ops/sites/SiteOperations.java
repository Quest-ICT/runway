package mx.quest.runway.ops.sites;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.bandwidth.BandwidthService;
import mx.quest.runway.bandwidth.SiteBandwidthQuotas;
import mx.quest.runway.console.SiteConfigInput;
import mx.quest.runway.demo.DemoSiteInstaller;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.platform.ScriptHostOperations;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.TenantProvisioning;
import mx.quest.runway.security.User;
import mx.quest.runway.site.SearchEngines;
import mx.quest.runway.site.SeedTemplateStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteBaseUrl;
import mx.quest.runway.site.SiteConsoleUrl;
import mx.quest.runway.site.SiteHosts;
import mx.quest.runway.site.SiteLifecycleService;
import mx.quest.runway.site.SiteScriptHosts;
import mx.quest.runway.site.SiteStorageCeilings;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.SiteLoginProtectionControl;
import mx.quest.runway.storage.PathSafety;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * The platform's Sites operations: list and read sites, create one with its
 * superadmin, change its name, languages, bandwidth cap and storage ceiling, set its hosts, suspend, resume, delete,
 * rescue a site locked out by its CAPTCHA, choose the default site, and install a bundled demo. Shared by the console
 * and the admin API; each operation checks its caller itself, validates, acts, then writes its activity-log line.
 *
 * <p><b>Who may.</b> Reading needs {@code VIEW_TENANCIES} or {@code MANAGE_SITE_HOSTS}. Hosts need
 * {@code MANAGE_SITE_HOSTS}, and the default site's hosts also {@code MANAGE_TENANCIES}, since with no console host
 * configured they decide where platform password-reset links point. The lifecycle needs {@code MANAGE_TENANCIES};
 * creating a site or installing a demo needs {@code CREATE_SITES} and, because it gives the new superadmin a
 * password, {@code SET_CREDENTIALS}. The default site is a platform setting: {@code CONFIGURE_PLATFORM}. For a
 * person the non-grantable keys mean the master or a wildcard administrator, as before.
 */
@Service
public class SiteOperations {

    private final OperationGuard guard;
    private final SiteStore sites;
    private final SiteLifecycleService lifecycle;
    private final TenantProvisioning provisioning;
    private final TenantMasterStore masters;
    private final PasswordEncoder passwords;
    private final PlatformSettingsStore platform;
    private final SeedTemplateStore templates;
    private final SiteLoginProtectionControl protection;
    private final DemoSiteInstaller demos;
    private final SiteBandwidthQuotas quotas;
    private final BandwidthService bandwidth;
    private final SiteStorageCeilings ceilings;
    private final AppActivityLog activity;

    private final SiteScriptHosts scriptRules;

    public SiteOperations(OperationGuard guard, SiteStore sites, SiteLifecycleService lifecycle,
                          TenantProvisioning provisioning, TenantMasterStore masters, PasswordEncoder passwords,
                          PlatformSettingsStore platform, SeedTemplateStore templates,
                          SiteLoginProtectionControl protection, DemoSiteInstaller demos, SiteBandwidthQuotas quotas,
                          BandwidthService bandwidth, SiteStorageCeilings ceilings, AppActivityLog activity,
                          SiteScriptHosts scriptRules) {
        this.scriptRules = scriptRules;
        this.guard = guard;
        this.sites = sites;
        this.lifecycle = lifecycle;
        this.provisioning = provisioning;
        this.masters = masters;
        this.passwords = passwords;
        this.platform = platform;
        this.templates = templates;
        this.protection = protection;
        this.demos = demos;
        this.quotas = quotas;
        this.bandwidth = bandwidth;
        this.ceilings = ceilings;
        this.activity = activity;
    }

    // ---- reads ---------------------------------------------------------------------------------------------

    /** Every site, by id. Needs {@code VIEW_TENANCIES} or {@code MANAGE_SITE_HOSTS}. */
    public List<SiteView> list(Caller caller) {
        requireReader(caller);
        String defaultSite = platform.get().defaultSite().orElse(null);
        return sites.findAll().stream().map(site -> view(site, defaultSite)).toList();
    }

    /** One site. Needs {@code VIEW_TENANCIES} or {@code MANAGE_SITE_HOSTS}. */
    public SiteView get(Caller caller, String siteId) {
        requireReader(caller);
        return view(existing(siteId), platform.get().defaultSite().orElse(null));
    }

    // ---- create --------------------------------------------------------------------------------------------

    /**
     * Creates a site born from a site template, with its superadmin. The superadmin's username must be free; a
     * failure to create the superadmin deletes the site again, so no site is left without one. A dry run checks
     * everything (permission, id, hosts, languages, template, username) and creates nothing.
     */
    public SiteView create(Caller caller, CreateSite in, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CREATE_SITES);
        guard.requireAny(caller, Permissions.SET_CREDENTIALS);
        Objects.requireNonNull(in, "in");
        String id = requireNewId(in.id());
        SiteConfigInput.Valid config = config(in.name(), in.defaultLocale(), in.locales());
        List<String> hosts = checkedHosts(id, in.hosts());
        String template = template(in.templateId());
        String username = requireFreeUsername(in.superadmin() == null ? null : in.superadmin().username());
        String password = requirePassword(in.superadmin().password());
        if (!mode.applies()) {
            return new SiteView(id, config.name(), hosts, null, config.defaultLocale().toLanguageTag(),
                    config.locales().stream().map(Locale::toLanguageTag).toList(), "ACTIVE", false, List.of(username),
                    false, null, null, false, SearchEngines.VISIBLE.key(), null);
        }
        try {
            lifecycle.create(id, config.name(), hosts, config.defaultLocale(), config.locales(), template);
        } catch (IllegalStateException | IllegalArgumentException raced) {
            throw new OperationException(Kind.CONFLICT, "site.conflict", raced.getMessage());
        }
        try {
            provisioning.provisionMaster(UUID.randomUUID().toString(), username, passwords.encode(password), id,
                    config.name(), in.superadmin().email() == null ? "" : in.superadmin().email().trim());
        } catch (RuntimeException failed) {
            lifecycle.delete(id);   // a site is never left without a superadmin
            if (failed instanceof mx.quest.runway.security.UsernameTakenException) {
                throw new OperationException(Kind.CONFLICT, "user.username-taken",
                        "'" + username + "' is already taken. Choose another username.", "superadmin.username",
                        Map.of());
            }
            throw failed;
        }
        activity.record(caller.auditActor(), "site.created", caller.withAuditDetail(id));
        return reread(id);
    }

    /**
     * A new site.
     *
     * @param id            the site id: lowercase letters, digits and '-', unique
     * @param name          the display name
     * @param hosts         the host names it answers on; may be empty
     * @param defaultLocale the default language tag
     * @param locales       the available language tags; must include the default
     * @param templateId    the site template it is born from; {@code null} for the built-in default
     * @param superadmin    its first superadmin
     */
    public record CreateSite(String id, String name, List<String> hosts, String defaultLocale, List<String> locales,
                             String templateId, NewSuperadmin superadmin) {
    }

    /**
     * A site's first superadmin.
     *
     * @param username its login name, unique among site superadmins
     * @param password its password; stored only as an Argon2id hash
     * @param email    a recovery address, or {@code null}
     */
    public record NewSuperadmin(String username, String password, String email) {
        @Override
        public String toString() {
            return "NewSuperadmin[username=" + username + ", password=***, email=" + email + "]";
        }
    }

    // ---- update --------------------------------------------------------------------------------------------

    /**
     * Changes a site's name, languages, monthly bandwidth cap, storage ceiling and whether search engines are asked
     * to index it. Each field of {@code in} that is
     * not {@linkplain Patch#set() set} keeps its value. A cap or ceiling of {@code null} restores the platform
     * default; {@code 0} means none. A cap the server's configuration sets for the site cannot be changed here
     * ({@code site.quota-host-set}). Needs {@code MANAGE_TENANCIES}.
     */
    public SiteView update(Caller caller, String siteId, UpdateSite in, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_TENANCIES);
        Site site = existing(siteId);
        // A field the change does not name comes from the record it is applied to: read here for the checks and a dry
        // run, read again under the site's lock when it is saved.
        Function<Site, SiteConfigInput.Valid> merged = stored -> config(
                in.name().set() ? in.name().value() : stored.name(),
                in.defaultLocale().set() ? in.defaultLocale().value() : stored.defaultLocale().toLanguageTag(),
                in.locales().set() ? in.locales().value()
                        : stored.locales().stream().map(Locale::toLanguageTag).toList());
        SiteConfigInput.Valid config = merged.apply(site);
        Long quota = in.bandwidthQuotaBytes().set() ? nonNegative(in.bandwidthQuotaBytes().value(),
                "bandwidthQuotaBytes") : null;
        Long storage = in.storageCeilingBytes().set() ? nonNegative(in.storageCeilingBytes().value(),
                "storageCeilingBytes") : null;
        if (in.bandwidthQuotaBytes().set() && quotas.hostLock(site.id()).isPresent()) {
            throw new OperationException(Kind.CONFLICT, "site.quota-host-set", "The server's configuration sets this "
                    + "site's bandwidth cap, so it cannot be changed here.", "bandwidthQuotaBytes", Map.of());
        }
        boolean setsSearchEngines = in.searchEngines() != null && in.searchEngines().set();
        SearchEngines searchEngines = setsSearchEngines
                ? SiteSearchEngineOperations.parse(in.searchEngines().value()) : site.searchEngines();
        if (!mode.applies()) {
            return view(site.withConfig(config.name(), config.defaultLocale(), config.locales())
                    .withSearchEngines(searchEngines), platform.get().defaultSite().orElse(null));
        }
        if (in.name().set() || in.defaultLocale().set() || in.locales().set()) {
            lifecycle.updateConfig(site.id(), stored -> {
                SiteConfigInput.Valid now = merged.apply(stored);
                return new SiteLifecycleService.Config(now.name(), now.defaultLocale(), now.locales());
            });
        }
        if (setsSearchEngines && lifecycle.changeSearchEngines(site.id(), searchEngines).changed()) {
            activity.record(caller.auditActor(), SiteSearchEngineOperations.AUDIT,
                    caller.withAuditDetail(site.id() + " (" + searchEngines.key() + ")"));
        }
        if (in.storageCeilingBytes().set()) {
            AtomicBoolean changed = new AtomicBoolean();
            platform.update(current -> {
                if (Objects.equals(current.siteStorageCeilings().get(site.id()), storage)) {
                    return current;
                }
                changed.set(true);
                return current.withSiteStorageCeiling(site.id(), storage);
            });
            if (changed.get()) {
                activity.record(caller.auditActor(), "site.storage-ceiling-changed", caller.withAuditDetail(
                        site.id() + " (" + (storage == null ? "default" : storage + " bytes") + ")"));
            }
        }
        if (in.bandwidthQuotaBytes().set()) {
            AtomicBoolean changed = new AtomicBoolean();
            // A site deleted meanwhile gets no cap: its deletion cleared it, and this change must not put it back.
            platform.update(current -> {
                if (Objects.equals(current.siteQuotas().get(site.id()), quota) || !sites.exists(site.id())) {
                    return current;
                }
                changed.set(true);
                return current.withSiteQuota(site.id(), quota);
            });
            if (changed.get()) {
                bandwidth.refreshQuotas();
                activity.record(caller.auditActor(), "site.quota-changed", caller.withAuditDetail(
                        site.id() + " (" + (quota == null ? "default" : quota + " bytes") + ")"));
            }
        }
        SiteView updated = reread(site.id());
        activity.record(caller.auditActor(), "site.updated", caller.withAuditDetail(site.id() + " ("
                + String.join(",", updated.locales()) + ")"));
        return updated;
    }

    /**
     * A change to a site; a field not {@linkplain Patch#set() set} keeps its value.
     *
     * @param name                the display name
     * @param defaultLocale       the default language tag
     * @param locales             the available language tags
     * @param bandwidthQuotaBytes the monthly bandwidth cap in bytes, {@code 0} for none, {@code null} for the
     *                            platform default
     * @param storageCeilingBytes the storage ceiling for the site's files in bytes, {@code 0} for none,
     *                            {@code null} for the platform default
     * @param searchEngines       {@code visible} or {@code hidden}
     */
    public record UpdateSite(Patch<String> name, Patch<String> defaultLocale, Patch<List<String>> locales,
                             Patch<Long> bandwidthQuotaBytes, Patch<Long> storageCeilingBytes,
                             Patch<String> searchEngines) {

        /** A change that leaves the search-engines setting as it is. */
        public UpdateSite(Patch<String> name, Patch<String> defaultLocale, Patch<List<String>> locales,
                          Patch<Long> bandwidthQuotaBytes, Patch<Long> storageCeilingBytes) {
            this(name, defaultLocale, locales, bandwidthQuotaBytes, storageCeilingBytes, Patch.keep());
        }
    }

    // ---- hosts ---------------------------------------------------------------------------------------------

    /**
     * Sets a site's hosts and, when {@code baseUrl} is set, its base URL (blank or {@code null}: derived from the
     * first host). A host another site already has is refused ({@code site.host-taken}, with the hosts in
     * {@code hosts}). Needs {@code MANAGE_SITE_HOSTS}; the default site's also {@code MANAGE_TENANCIES}.
     *
     * <p>So does a change of where the site's own links point ({@code site.link-origin}): its base URL or, when it has
     * none, its first host. The site's "Forgot your password?" mails link there, so whoever chooses it can receive the
     * reset tokens of the site's superadmins and users.
     */
    public SiteView setHosts(Caller caller, String siteId, List<String> hosts, Patch<String> baseUrl, Mode mode) {
        return setHosts(caller, siteId, hosts, baseUrl, Patch.keep(), mode);
    }

    /**
     * {@link #setHosts(Caller, String, List, Patch, Mode)}, and when {@code consoleUrl} is set, the address the site's
     * own console answers on, apart from its public hosts (blank or {@code null}: on the public hosts). The reset links
     * go there, so changing it needs {@code MANAGE_TENANCIES} too. An address on one of the site's own public hosts is
     * refused ({@code site.invalid-console-url}); one another site has, like a host ({@code site.host-taken}).
     */
    public SiteView setHosts(Caller caller, String siteId, List<String> hosts, Patch<String> baseUrl,
                             Patch<String> consoleUrl, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_SITE_HOSTS);
        Site site = existing(siteId);
        if (platform.get().defaultSite().filter(site.id()::equals).isPresent()) {
            guard.requireAny(caller, Permissions.MANAGE_TENANCIES);
        }
        List<String> normalized = checkedHosts(site.id(), hosts);
        String base = null;
        if (baseUrl.set()) {
            try {
                base = SiteBaseUrl.normalize(baseUrl.value());
            } catch (IllegalArgumentException invalid) {
                throw new OperationException(Kind.INVALID, "site.invalid-base-url", invalid.getMessage(), "baseUrl",
                        Map.of());
            }
        }
        String console = null;
        if (consoleUrl.set()) {
            try {
                console = SiteConsoleUrl.normalize(consoleUrl.value());
            } catch (IllegalArgumentException invalid) {
                throw invalidConsoleUrl(invalid).withConsoleMessage("op.sites.console.invalid");
            }
        }
        String newBase = base;
        String newConsole = console;
        UnaryOperator<Site> addresses = record -> {
            Site based = baseUrl.set() ? record.withBaseUrl(newBase) : record;
            return consoleUrl.set() ? based.withConsoleUrl(newConsole) : based;
        };
        Site would = addresses.apply(site.withHosts(normalized));
        try {
            SiteConsoleUrl.requireApart(would);
        } catch (IllegalArgumentException shared) {
            throw invalidConsoleUrl(shared).withConsoleMessage("op.sites.console.shared",
                    SiteConsoleUrl.host(would).orElse(""));
        }
        requireRoomForScripts(would);
        SiteConsoleUrl.host(would).ifPresent(host -> {
            try {
                requireFree(site.id(), List.of(host), "consoleUrl");
            } catch (OperationException taken) {
                throw taken.withConsoleMessage("op.sites.console.taken", host);
            }
        });
        // Asked again with the record under the save's own hold: script hosts may have been assigned meanwhile.
        BiConsumer<Site, Site> originCheck = (before, after) -> {
            LinkOrigin.require(guard, caller, before, after, false);
            requireRoomForScripts(after);
        };
        if (!mode.applies()) {
            originCheck.accept(site, would);
            return view(would, platform.get().defaultSite().orElse(null));
        }
        try {
            lifecycle.updateRouting(site.id(), normalized, addresses, originCheck);
        } catch (IllegalArgumentException raced) {
            throw new OperationException(Kind.CONFLICT, "site.host-taken", raced.getMessage(), "hosts", Map.of());
        }
        SiteView updated = reread(site.id());
        activity.record(caller.auditActor(), "site.hosts-updated", caller.withAuditDetail(site.id() + " hosts="
                + String.join(",", updated.hosts()) + " baseUrl=" + (updated.baseUrl() == null ? "-"
                : updated.baseUrl()) + " consoleUrl=" + (updated.consoleUrl() == null ? "-" : updated.consoleUrl())));
        return updated;
    }

    /** Refuses addresses a site with script hosts may not have ({@link ScriptHostOperations#requireRoom}). */
    private void requireRoomForScripts(Site after) {
        if (scriptRules.assignedTo(after.id())) {
            ScriptHostOperations.requirePublicHost(after);
            ScriptHostOperations.requireRoom(scriptRules, after);
        }
    }

    private static OperationException invalidConsoleUrl(IllegalArgumentException why) {
        return new OperationException(Kind.INVALID, "site.invalid-console-url", why.getMessage(), "consoleUrl",
                Map.of());
    }

    // ---- lifecycle -----------------------------------------------------------------------------------------

    /** Suspends a site: its public pages and console answer 503 until it is resumed. Needs {@code MANAGE_TENANCIES}. */
    public SiteView suspend(Caller caller, String siteId, Mode mode) {
        return transition(caller, siteId, mode, true);
    }

    /** Resumes a suspended site. Needs {@code MANAGE_TENANCIES}. */
    public SiteView resume(Caller caller, String siteId, Mode mode) {
        return transition(caller, siteId, mode, false);
    }

    private SiteView transition(Caller caller, String siteId, Mode mode, boolean suspend) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_TENANCIES);
        Site site = existing(siteId);
        if (!mode.applies()) {
            return view(site.withStatus(suspend ? mx.quest.runway.site.SiteStatus.SUSPENDED
                    : mx.quest.runway.site.SiteStatus.ACTIVE), platform.get().defaultSite().orElse(null));
        }
        if (suspend) {
            lifecycle.suspend(site.id());
        } else {
            lifecycle.resume(site.id());
        }
        activity.record(caller.auditActor(), suspend ? "site.suspended" : "site.resumed",
                caller.withAuditDetail(site.id()));
        return reread(site.id());
    }

    /**
     * Deletes a site with all its files, users and settings; its API tokens are revoked. Cannot be undone except by
     * restoring a backup taken before. Needs {@code MANAGE_TENANCIES}.
     */
    public SiteView delete(Caller caller, String siteId, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_TENANCIES);
        SiteView before;
        try {
            before = view(existing(siteId), platform.get().defaultSite().orElse(null));
        } catch (OperationException refused) {
            if (!UNREADABLE.equals(refused.code())) {
                throw refused;
            }
            before = SiteView.unreadable(siteId); // deleting it is one way out, so it must not need the record
        }
        if (mode.applies()) {
            if (!lifecycle.delete(before.id())) {
                throw notFound(before.id());
            }
            activity.record(caller.auditActor(), "site.deleted", caller.withAuditDetail(before.id()));
        }
        return before;
    }

    /**
     * Switches a site's login CAPTCHA off, keeping its keys, so a site locked out by a broken CAPTCHA can sign in and
     * fix it. Does nothing when no protection plugin is installed. Needs {@code MANAGE_TENANCIES}.
     */
    public SiteView disableCaptcha(Caller caller, String siteId, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_TENANCIES);
        Site site = existing(siteId);
        if (mode.applies()) {
            protection.disableCaptcha(site.id());
            activity.record(caller.auditActor(), "site.captcha-disabled", caller.withAuditDetail(site.id()));
        }
        SiteView view = view(site, platform.get().defaultSite().orElse(null));
        return mode.applies() ? view : view.withCaptcha(false);
    }

    // ---- default site --------------------------------------------------------------------------------------

    /**
     * Makes {@code siteId} the default site, which answers every host no site claims; {@code null} clears it (such
     * hosts then get 404). Needs {@code CONFIGURE_PLATFORM}, and {@code MANAGE_TENANCIES} to change it
     * ({@link LinkOrigin#requireDefaultSite}).
     *
     * @return the default site's id after the change, or {@code null}
     */
    public String setDefaultSite(Caller caller, String siteId, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        String target = siteId == null || siteId.isBlank() ? null : existing(siteId).id();
        LinkOrigin.requireDefaultSite(guard, caller, platform.get().defaultSite().orElse(null), target);
        if (!mode.applies()) {
            return target;
        }
        AtomicBoolean vanished = new AtomicBoolean();
        String before = platform.get().defaultSite().orElse(null);
        platform.update(current -> {
            // Checked inside the change: a site deleted meanwhile cannot become the default.
            if (target != null && !sites.exists(target)) {
                vanished.set(true);
                return current;
            }
            LinkOrigin.requireDefaultSite(guard, caller, current.defaultSite().orElse(null), target);
            return current.withDefaultSiteId(target);
        });
        if (vanished.get()) {
            throw notFound(target);
        }
        if (!Objects.equals(before, target)) {
            activity.record(caller.auditActor(), "platform.default-site-changed",
                    caller.withAuditDetail((before == null ? "-" : before) + " -> " + (target == null ? "-" : target)));
        }
        return target;
    }

    // ---- demo ----------------------------------------------------------------------------------------------

    /** The bundled demo sites, and whether each is installed. Needs {@code VIEW_TENANCIES} or {@code MANAGE_SITE_HOSTS}. */
    public List<DemoView> demos(Caller caller) {
        requireReader(caller);
        return demos.available().stream().map(demo -> new DemoView(demo.id(), demo.name(), demo.hostList(),
                demo.defaultSite(), demos.isInstalled(demo.id()))).toList();
    }

    /**
     * A bundled demo site.
     *
     * @param id          its site id
     * @param name        its name
     * @param hosts       the hosts it is installed with unless others are given
     * @param makesDefault installing it makes it the default site
     * @param installed   a site with its id exists
     */
    public record DemoView(
            @Schema(description = "Its site id.") String id,
            @Schema(description = "Its name.") String name,
            @Schema(description = "The hosts it is installed with unless others are given.") List<String> hosts,
            @Schema(description = "Installing it makes it the default site.") boolean makesDefault,
            @Schema(description = "A site with its id exists.") boolean installed) {
    }

    /**
     * Installs a bundled demo as an ordinary site with its superadmin. A site with the demo's id already present is
     * refused ({@code site.exists}). Needs {@code CREATE_SITES} and {@code SET_CREDENTIALS}, and
     * {@code MANAGE_TENANCIES} when it becomes the default site ({@link LinkOrigin#requireDefaultSite}).
     *
     * @param demoId      the demo
     * @param hosts       the hosts to install it with; empty for the demo's own
     * @param superadmin  its superadmin (the demo's default username when blank; a password is required)
     * @param makeDefault also make it the default site
     */
    public SiteView installDemo(Caller caller, String demoId, List<String> hosts, NewSuperadmin superadmin,
                                boolean makeDefault, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CREATE_SITES);
        guard.requireAny(caller, Permissions.SET_CREDENTIALS);
        var demo = demos.find(demoId == null ? "" : demoId.trim()).orElseThrow(() -> new OperationException(
                Kind.NOT_FOUND, "demo.not-found", "There is no bundled demo '" + demoId + "'. List the demos to see "
                + "their ids.", "demoId", Map.of()));
        if (sites.exists(demo.id())) {
            throw new OperationException(Kind.CONFLICT, "site.exists", "A site '" + demo.id() + "' already exists.",
                    "demoId", Map.of());
        }
        if (makeDefault || demo.defaultSite()) {
            LinkOrigin.requireDefaultSite(guard, caller, platform.get().defaultSite().orElse(null), demo.id());
        }
        List<String> chosen = hosts == null || hosts.isEmpty() ? demo.hostList() : hosts;
        List<String> normalized = checkedHosts(demo.id(), chosen);
        String username = superadmin == null || superadmin.username() == null || superadmin.username().isBlank()
                ? demo.masterUsername() : superadmin.username();
        username = requireFreeUsername(username);
        String password = requirePassword(superadmin == null ? null : superadmin.password());
        if (!mode.applies()) {
            return new SiteView(demo.id(), demo.name(), normalized, null, demo.defaultLocaleOrEnglish().toLanguageTag(),
                    demo.localeList().stream().map(Locale::toLanguageTag).toList(), "ACTIVE", false,
                    List.of(username), false, null, null, makeDefault || demo.defaultSite(),
                    SearchEngines.VISIBLE.key(), null);
        }
        DemoSiteInstaller.Outcome outcome = demos.install(demo.id(), normalized, username, password, makeDefault);
        if (outcome == DemoSiteInstaller.Outcome.ALREADY_EXISTS) {
            throw new OperationException(Kind.CONFLICT, "site.exists", "A site '" + demo.id() + "' already exists.",
                    "demoId", Map.of());
        }
        activity.record(caller.auditActor(), "demo.installed", caller.withAuditDetail(demo.id()));
        return reread(demo.id());
    }

    // ---- views ---------------------------------------------------------------------------------------------

    /**
     * A site as the API and console show it.
     *
     * @param id            the site id
     * @param name          its display name
     * @param hosts         the hosts it answers on
     * @param baseUrl       the origin of its absolute links, or {@code null} when derived from the first host
     * @param defaultLocale its default language tag
     * @param locales       its available language tags, the default first
     * @param status        {@code ACTIVE} or {@code SUSPENDED}
     * @param maintenance   its manager switched maintenance mode on
     * @param superadmins   the usernames of its superadmins
     * @param captcha       its login CAPTCHA is switched on
     * @param bandwidthQuota its monthly bandwidth cap, or {@code null} in a dry run
     * @param storageCeiling its storage ceiling, or {@code null} in a dry run
     * @param defaultSite   it is the default site
     * @param searchEngines {@code visible} or {@code hidden}
     * @param consoleUrl    the address of its own console, or {@code null} when it answers on the public hosts
     */
    public record SiteView(
            @Schema(description = "The site id.") String id,
            @Schema(description = "Its display name.") String name,
            @Schema(description = "The hosts it answers on.") List<String> hosts,
            @Schema(description = "The origin of its absolute links, or `null` when derived from the first host.",
                    nullable = true)
                    String baseUrl,
            @Schema(description = "Its default language tag.") String defaultLocale,
            @Schema(description = "Its available language tags, the default first.") List<String> locales,
            @Schema(description = "`ACTIVE` or `SUSPENDED`; `UNREADABLE` only in the answer to deleting a site whose "
                    + "record cannot be read, with the other fields empty.") String status,
            @Schema(description = "Its manager switched maintenance mode on.") boolean maintenance,
            @Schema(description = "The usernames of its superadmins.") List<String> superadmins,
            @Schema(description = "Its login CAPTCHA is switched on.") boolean captcha,
            @Schema(description = "Its monthly bandwidth cap, or `null` in a dry run.",
                    nullable = true) Limit bandwidthQuota,
            @Schema(description = "Its storage ceiling, or `null` in a dry run.", nullable = true) Limit storageCeiling,
            @Schema(description = "It is the default site.") boolean defaultSite,
            @Schema(description = "`visible` (search engines may index it) or `hidden` (every response asks them not "
                    + "to, robots.txt disallows everything, and the sitemap, llms.txt and IndexNow key answer 404).")
                    String searchEngines,
            @Schema(description = "The address its own console answers on, apart from its public hosts, or `null` when "
                    + "the console is on the public hosts.", nullable = true) String consoleUrl) {

        static SiteView unreadable(String id) {
            return new SiteView(id, id, List.of(), null, "", List.of(), "UNREADABLE", false, List.of(), false, null, null,
                    false, "", null);
        }

        SiteView withCaptcha(boolean on) {
            return new SiteView(id, name, hosts, baseUrl, defaultLocale, locales, status, maintenance, superadmins,
                    on, bandwidthQuota, storageCeiling, defaultSite, searchEngines, consoleUrl);
        }
    }

    /**
     * A size limit and where it comes from.
     *
     * @param bytes  the limit in bytes; {@code 0} means none
     * @param source {@code SITE} (set for this site), {@code HOST} (set by the server's configuration) or
     *               {@code DEFAULT} (the platform default)
     */
    public record Limit(
            @Schema(description = "The limit in bytes; `0` means none.") long bytes,
            @Schema(description = "`SITE` (set for this site), `HOST` (set by the server's configuration) or "
                    + "`DEFAULT` (the platform default).") String source) {
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    /** The site as stored after a change. */
    private SiteView reread(String siteId) {
        return view(existing(siteId), platform.get().defaultSite().orElse(null));
    }

    private SiteView view(Site site, String defaultSite) {
        SiteBandwidthQuotas.Quota quota = quotas.of(site.id());
        SiteStorageCeilings.Ceiling ceiling = ceilings.of(site.id());
        List<String> admins = masters.assignedTo(site.id()).stream().map(User::username).sorted().toList();
        return new SiteView(site.id(), site.name(), site.hosts(), site.baseUrl(), site.defaultLocale().toLanguageTag(),
                site.locales().stream().map(Locale::toLanguageTag).toList(), site.status().name(),
                site.maintenance(), admins, protection.captchaEnabled(site.id()),
                new Limit(quota.bytes(), quota.source().name()), new Limit(ceiling.bytes(), ceiling.source().name()),
                site.id().equals(defaultSite), site.searchEngines().key(), site.consoleUrl());
    }

    private void requireReader(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.VIEW_TENANCIES, Permissions.MANAGE_SITE_HOSTS);
    }

    private Site existing(String siteId) {
        if (siteId == null || !PathSafety.isSafeId(siteId)) {
            throw notFound(siteId);
        }
        try {
            return sites.find(siteId).orElseThrow(() -> notFound(siteId));
        } catch (UncheckedIOException unreadable) {
            throw new OperationException(Kind.UNAVAILABLE, UNREADABLE, "The record of the site '" + siteId + "' "
                    + "(site.yml) cannot be read, so the site is out of service. Repair the file on the server, restore "
                    + "the site from a backup, or delete it. The server log has the reason.");
        }
    }

    /** The code for a site whose {@code site.yml} cannot be read. */
    private static final String UNREADABLE = "site.unreadable";

    private static OperationException notFound(String siteId) {
        return new OperationException(Kind.NOT_FOUND, "site.not-found", "There is no site '" + siteId + "'.");
    }

    private String requireNewId(String raw) {
        String id = raw == null ? "" : raw.trim();
        if (!PathSafety.isSafeId(id)) {
            throw new OperationException(Kind.INVALID, "site.invalid-id", "A site id is 1 to 64 lowercase letters, "
                    + "digits and '-', starting with a letter or digit.", "id", Map.of());
        }
        if (sites.exists(id)) {
            throw new OperationException(Kind.CONFLICT, "site.exists", "A site '" + id + "' already exists.", "id",
                    Map.of());
        }
        return id;
    }

    private static SiteConfigInput.Valid config(String name, String defaultLocale, List<String> locales) {
        List<String> tags = new ArrayList<>(locales == null ? List.of() : locales);
        if (defaultLocale != null && !defaultLocale.isBlank() && locales == null) {
            tags.add(defaultLocale);
        }
        try {
            return SiteConfigInput.validate(name, defaultLocale, tags);
        } catch (SiteConfigInput.Invalid invalid) {
            String field = invalid.messageKey().endsWith("blankName") ? "name"
                    : invalid.messageKey().endsWith("noDefault") ? "defaultLocale" : "locales";
            throw new OperationException(Kind.INVALID, field.equals("name") ? "site.invalid-name"
                    : "site.invalid-locales", invalid.getMessage(), field, Map.of());
        }
    }

    private List<String> checkedHosts(String siteId, List<String> requested) {
        List<String> normalized;
        try {
            normalized = SiteHosts.normalize(requested == null ? List.of() : requested);
        } catch (IllegalArgumentException invalid) {
            throw new OperationException(Kind.INVALID, "site.invalid-host", invalid.getMessage(), "hosts", Map.of());
        }
        requireFree(siteId, normalized, "hosts");
        return normalized;
    }

    private void requireFree(String siteId, List<String> hosts, String field) {
        List<String> taken = SiteHosts.claimedElsewhere(sites, siteId, hosts);
        if (!taken.isEmpty()) {
            throw new OperationException(Kind.CONFLICT, "site.host-taken", "Another site already answers on "
                    + String.join(", ", taken) + ". A host belongs to one site only.", field, Map.of("hosts", taken));
        }
    }

    private String template(String templateId) {
        if (templateId == null || templateId.isBlank() || SeedTemplateStore.DEFAULT_ID.equals(templateId.trim())) {
            return null;
        }
        String id = templateId.trim();
        if (!PathSafety.isSafeId(id) || !templates.templateExists(id)) {
            throw new OperationException(Kind.UNPROCESSABLE, "site-template.not-found", "There is no site template '"
                    + id + "'. List the site templates to see their ids.", "templateId", Map.of());
        }
        return id;
    }

    private String requireFreeUsername(String raw) {
        String username = raw == null ? "" : raw.trim();
        if (username.isEmpty()) {
            throw new OperationException(Kind.INVALID, "user.invalid-username", "The superadmin needs a username.",
                    "superadmin.username", Map.of());
        }
        if (User.reservedUsername(username)) {
            throw new OperationException(Kind.INVALID, "user.invalid-username", "A username cannot start with `api:`, "
                    + "nor be `system` or `cli`: the audit log writes API tokens and the server itself that way.", "superadmin.username", Map.of())
                    .withConsoleMessage("op.users.error.reservedName");
        }
        if (masters.findByUsername(username).isPresent()) {
            throw new OperationException(Kind.CONFLICT, "user.username-taken", "'" + username + "' is already a "
                    + "tenant superadmin username. Choose another.", "superadmin.username", Map.of());
        }
        return username;
    }

    private static String requirePassword(String password) {
        if (password == null || password.isBlank()) {
            throw new OperationException(Kind.INVALID, "user.invalid-password", "The superadmin needs a password.",
                    "superadmin.password", Map.of());
        }
        return password;
    }

    private static Long nonNegative(Long value, String field) {
        if (value != null && value < 0) {
            throw new OperationException(Kind.INVALID, "site.invalid-limit", "A size limit is a number of bytes, 0 "
                    + "for none, or null for the platform default.", field, Map.of());
        }
        return value;
    }
}
