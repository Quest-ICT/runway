package mx.quest.runway.ops.system;

import io.swagger.v3.oas.annotations.media.Schema;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.AuthzStoreIntegrity;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.console.DashboardCardRegistry;
import mx.quest.runway.console.RuntimeInfoService;
import mx.quest.runway.health.SiteHealth;
import mx.quest.runway.health.SiteHealthService;
import mx.quest.runway.health.StorageHealthIndicator;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.wizard.Restarter;
import mx.quest.runway.platform.KernelSettings;
import mx.quest.runway.platform.KernelSettingsService;
import mx.quest.runway.plugin.EssentialFloor;
import mx.quest.runway.plugin.PluginAdminService;
import mx.quest.runway.plugin.PluginInstallation;
import mx.quest.runway.plugin.RunningPlugins;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.web.TemplateCacheService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Service;

/**
 * The platform's System operations: what is running and how it is, the
 * dashboard's counts, clearing the template cache, and the restart. Shared by the console and the admin API; each operation checks
 * its caller itself, so neither adapter can skip a rule.
 *
 * <p>Every answer describes <b>the node that serves the call</b>: version and plugins are the same on every node of a
 * cluster, uptime, Java and the template cache are not.
 */
@Service
public class SystemOperations {

    /** The action written to the platform activity log when the template cache is cleared. */
    public static final String TEMPLATE_CACHE_CLEARED = "platform.template-cache-cleared";

    /** The action written to the platform activity log when a restart is asked for (the console's, since 0.x). */
    public static final String RESTART_REQUESTED = "platform.restart";

    private final OperationGuard guard;
    private final RuntimeInfoService info;
    private final ObjectProvider<BuildProperties> build;
    private final ObjectProvider<PluginAdminService> plugins;
    private final RunningPlugins running;
    private final KernelSettingsService kernelSettings;
    private final SiteStore sites;
    private final AppUserStore appUsers;
    private final DashboardCardRegistry cards;
    private final StorageHealthIndicator storage;
    private final EssentialFloor essentialFloor;
    private final AuthzStoreIntegrity authzIntegrity;
    private final ObjectProvider<SiteHealthService> siteHealth;
    private final TemplateCacheService templateCache;
    private final AppActivityLog activity;
    private final Restarter restarter;

    public SystemOperations(OperationGuard guard, RuntimeInfoService info, ObjectProvider<BuildProperties> build,
                            ObjectProvider<PluginAdminService> plugins, RunningPlugins running,
                            KernelSettingsService kernelSettings, SiteStore sites, AppUserStore appUsers,
                            DashboardCardRegistry cards, StorageHealthIndicator storage, EssentialFloor essentialFloor,
                            AuthzStoreIntegrity authzIntegrity, ObjectProvider<SiteHealthService> siteHealth,
                            TemplateCacheService templateCache, AppActivityLog activity, Restarter restarter) {
        this.guard = guard;
        this.info = info;
        this.build = build;
        this.plugins = plugins;
        this.running = running;
        this.kernelSettings = kernelSettings;
        this.sites = sites;
        this.appUsers = appUsers;
        this.cards = cards;
        this.storage = storage;
        this.essentialFloor = essentialFloor;
        this.authzIntegrity = authzIntegrity;
        this.siteHealth = siteHealth;
        this.templateCache = templateCache;
        this.activity = activity;
        this.restarter = restarter;
    }

    // ---- about ---------------------------------------------------------------------------------------------

    /**
     * What is running: version, build, node, uptime, Java, each installed plugin's state, and whether a restart is
     * pending. Any platform caller may read it, as any operator may open the console's About screen; it holds no
     * secret. Plugin texts (error messages, malformed descriptors) are left out, since a plugin wrote them.
     */
    public About about(Caller caller) {
        guard.requirePlatform(caller);
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        BuildProperties bp = build.getIfAvailable();
        List<PluginState> pluginStates = new ArrayList<>();
        PluginAdminService admin = plugins.getIfAvailable();
        boolean pluginDrift = false;
        if (admin != null) {
            for (PluginInstallation row : admin.list()) {
                pluginStates.add(new PluginState(row.id(), row.name(), row.version(), row.status().name(),
                        row.loaded(), row.drift(), row.essential(), row.failures(), row.blockedReason()));
            }
            pluginDrift = admin.restartRequired();
        } else {
            running.installed().forEach(p -> pluginStates.add(new PluginState(p.id(), p.id(),
                    p.descriptor().version(), "LOADED", true, false, false, 0, null)));
        }
        List<String> pendingSettings = new ArrayList<>();
        for (String screen : KernelSettings.screens()) {
            pendingSettings.addAll(kernelSettings.pendingKeys(screen));
        }
        return new About(info.version(), bp == null ? null : bp.getTime(), info.nodeName(),
                Instant.ofEpochMilli(runtime.getStartTime()), runtime.getUptime() / 1000,
                new JavaRuntime(System.getProperty("java.version"), System.getProperty("java.vendor"),
                        System.getProperty("java.vm.name") + " " + System.getProperty("java.vm.version")),
                List.copyOf(pluginStates),
                new RestartPending(pluginDrift || !pendingSettings.isEmpty(), pluginDrift,
                        List.copyOf(pendingSettings)));
    }

    /**
     * @param version    the running version
     * @param buildTime  when it was built, or {@code null} for a development build
     * @param node       the node's name (Platform settings, {@code runway.node.name}, or the host name)
     * @param startedAt  when this node's process started
     * @param uptimeSeconds how long it has run, in seconds
     * @param java       the Java runtime
     * @param plugins    every installed plugin with its state
     * @param restart    what a restart would apply
     */
    public record About(
            @Schema(description = "The running version.") String version,
            @Schema(description = "When it was built, or `null` for a development build.",
                    nullable = true) Instant buildTime,
            @Schema(description = "The node's name (Platform settings, `runway.node.name`, or the host name).")
                    String node,
            @Schema(description = "When this node's process started.") Instant startedAt,
            @Schema(description = "How long it has run, in seconds.") long uptimeSeconds,
            @Schema(description = "The Java runtime.") JavaRuntime java,
            @Schema(description = "Every installed plugin with its state.") List<PluginState> plugins,
            @Schema(description = "What a restart would apply.") RestartPending restart) {
    }

    /** The Java runtime: version, vendor and virtual machine. */
    public record JavaRuntime(
            @Schema(description = "The Java version the server runs on, for example `25.0.1`.") String version,
            @Schema(description = "Who built that Java runtime.") String vendor,
            @Schema(description = "The Java virtual machine's name.") String vm) {
    }

    /**
     * One installed plugin.
     *
     * @param id            the plugin id
     * @param name          its display name
     * @param version       its descriptor version ({@code ?} when the descriptor cannot be read)
     * @param status        {@code LOADED}, {@code PENDING} (a restart changes whether it runs), {@code BLOCKED},
     *                      {@code DISABLED} or {@code MALFORMED}
     * @param running       it runs now
     * @param restartChanges a restart would change whether it runs
     * @param essential     it is a security-floor plugin
     * @param failures      contained failures of its contributions since start
     * @param blockedReason why the next start would not load it, or {@code null}
     */
    public record PluginState(
            @Schema(description = "The plugin id.") String id,
            @Schema(description = "Its display name.") String name,
            @Schema(description = "Its descriptor version (`?` when the descriptor cannot be read).") String version,
            @Schema(description = "`LOADED`, `PENDING` (a restart changes whether it runs), `BLOCKED`, `DISABLED` or "
                    + "`MALFORMED`.") String status,
            @Schema(description = "It runs now.") boolean running,
            @Schema(description = "A restart would change whether it runs.") boolean restartChanges,
            @Schema(description = "It is a security-floor plugin.") boolean essential,
            @Schema(description = "Contained failures of its contributions since start.") long failures,
            @Schema(description = "Why the next start would not load it, or `null`.",
                    nullable = true) String blockedReason) {
    }

    /**
     * @param required        a restart would change something
     * @param plugins         a restart would change which plugins run
     * @param settings        kernel settings saved since start, which apply on restart
     */
    public record RestartPending(
            @Schema(description = "A restart would change something.") boolean required,
            @Schema(description = "A restart would change which plugins run.") boolean plugins,
            @Schema(description = "Kernel settings saved since start, which apply on restart.") List<String> settings) {
    }

    // ---- health --------------------------------------------------------------------------------------------

    /**
     * How the platform is: storage, the essential plugins, the role stores, and, for a caller holding
     * {@code VIEW_TENANCIES}, each site's health as its {@code /__health} probe reports it. The overall status is
     * {@code DOWN} when storage is unusable, {@code DEGRADED} when an essential plugin failed to load (public pages
     * answer 503), a site's role store is quarantined or a site's record cannot be read, else {@code UP}.
     */
    public Health health(Caller caller) {
        guard.requirePlatform(caller);
        var storageHealth = storage.health();
        boolean storageUp = storageHealth.getStatus().equals(Status.UP);
        Map<String, Object> details = storageHealth.getDetails();
        boolean writable = Boolean.TRUE.equals(details.get("writable"));
        boolean floorFailed = essentialFloor.failed();
        List<String> quarantined = authzIntegrity.quarantined().stream().sorted().toList();
        List<SiteState> siteStates = null;
        SiteHealthService service = siteHealth.getIfAvailable();
        if (service != null && guard.may(caller, Permissions.VIEW_TENANCIES)) {
            siteStates = new ArrayList<>();
            for (Site site : sites.findAll()) {
                SiteHealth h = service.evaluate(site);
                siteStates.add(new SiteState(site.id(), h.status().name(), h.state().name(), h.content().name(),
                        h.admin().name()));
            }
            siteStates = List.copyOf(siteStates);
        }
        sites.findAll(); // looks at every record, so that the next line is about now
        List<String> unreadable = List.copyOf(sites.unreadable());
        String status = !storageUp ? "DOWN"
                : floorFailed || !quarantined.isEmpty() || !unreadable.isEmpty() ? "DEGRADED" : "UP";
        boolean named = guard.mayListSites(caller);
        return new Health(status, info.nodeName(), new StorageState(storageUp, writable), !floorFailed,
                named ? quarantined : List.of(), siteStates, quarantined.size(), named ? unreadable : List.of(),
                unreadable.size());
    }

    /**
     * @param status            {@code UP}, {@code DEGRADED} or {@code DOWN}
     * @param node              the node that answered
     * @param storage           the data directory's state
     * @param essentialPluginsOk every essential plugin loaded; when not, public pages answer 503
     * @param quarantinedSites  sites whose role store failed its startup check (their site console answers 503);
     *                          empty for a caller who may not list sites
     * @param sites             each site's health, or {@code null} when the caller lacks {@code VIEW_TENANCIES}
     * @param quarantinedSiteCount how many sites are quarantined, for every caller
     * @param unreadableSites   sites whose {@code site.yml} cannot be read; empty for a caller who may not list sites
     * @param unreadableSiteCount how many, for every caller
     */
    public record Health(
            @Schema(description = "`UP`, `DEGRADED` or `DOWN`.") String status,
            @Schema(description = "The node that answered.") String node,
            @Schema(description = "The data directory's state.") StorageState storage,
            @Schema(description = "Every essential plugin loaded; when not, public pages answer 503.")
                    boolean essentialPluginsOk,
            @Schema(description = "Sites whose role store failed its startup check (their site console answers 503). "
                    + "Empty for a caller without `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`: see "
                    + "`quarantinedSiteCount`.") List<String> quarantinedSites,
            @Schema(description = "Each site's health, or `null` when the caller lacks `VIEW_TENANCIES`.",
                    nullable = true)
                    List<SiteState> sites,
            @Schema(description = "How many sites are quarantined, for every caller.") int quarantinedSiteCount,
            @Schema(description = "Sites whose record (`site.yml`) cannot be read: they are in no list, and their "
                    + "hosts answer as if they were no site's, until the file is repaired, or the site restored or deleted. Empty for a caller without "
                    + "`VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`: see `unreadableSiteCount`.")
                    List<String> unreadableSites,
            @Schema(description = "How many sites have a record that cannot be read, for every caller.")
                    int unreadableSiteCount) {
    }

    /** The data directory: usable at all, and writable. */
    public record StorageState(
            @Schema(description = "Whether the data directory can be read.") boolean up,
            @Schema(description = "Whether the server can write to it; when not, every change fails.") boolean writable) {
    }

    /**
     * One site's health, as its {@code /__health} probe reports it.
     *
     * @param id      the site id
     * @param status  {@code UP}, {@code DEGRADED} or {@code DOWN}
     * @param state   what a visitor meets: {@code ACTIVE}, {@code SUSPENDED}, {@code PLATFORM_DEGRADED},
     *                {@code MAINTENANCE} or {@code OVER_QUOTA}
     * @param content whether the site's templates are intact
     * @param admin   whether its role store passed the startup check
     */
    public record SiteState(
            @Schema(description = "The site id.") String id,
            @Schema(description = "`UP`, `DEGRADED` or `DOWN`.") String status,
            @Schema(description = "What a visitor meets: `ACTIVE`, `SUSPENDED`, `PLATFORM_DEGRADED`, `MAINTENANCE` or "
                    + "`OVER_QUOTA`.") String state,
            @Schema(description = "Whether the site's templates are intact.") String content,
            @Schema(description = "Whether its role store passed the startup check.") String admin) {
    }

    // ---- dashboard -----------------------------------------------------------------------------------------

    /**
     * The platform dashboard's counts and the plugin cards the caller may see. Needs {@code VIEW_APP_DASHBOARD}.
     * A card is listed by plugin and fragment; its content is a console fragment, not data. How many sites are hidden
     * from search engines is for everyone who may see the dashboard; which ones, only for a caller who may list sites
     * ({@code VIEW_TENANCIES} or {@code MANAGE_SITE_HOSTS}), since those are often the unannounced ones.
     */
    public Dashboard dashboard(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.VIEW_APP_DASHBOARD);
        List<CardRef> visible = cards.cardsFor(Realm.APPLICATION, permission -> guard.may(caller, permission, null))
                .stream().map(card -> new CardRef(card.pluginId(), card.template(), card.order())).toList();
        List<Site> all = sites.findAll();
        List<String> hidden = all.stream().filter(Site::hiddenFromSearchEngines).map(Site::id).sorted().toList();
        return new Dashboard(all.size(), appUsers.list().size(), running.installed().size(), visible,
                guard.mayListSites(caller) ? hidden : List.of(), hidden.size());
    }

    /**
     * @param sites   how many sites exist
     * @param appUsers how many platform users exist
     * @param plugins how many plugins run
     * @param cards   the plugin cards the caller may see, in display order
     * @param hiddenFromSearchEngines the ids of the sites search engines are asked not to index, sorted; empty for a
     *                                caller who may not list sites
     * @param hiddenFromSearchEnginesCount how many sites search engines are asked not to index, for every caller
     */
    public record Dashboard(
            @Schema(description = "How many sites exist.") int sites,
            @Schema(description = "How many platform users exist.") int appUsers,
            @Schema(description = "How many plugins run.") int plugins,
            @Schema(description = "The plugin cards the caller may see, in display order.") List<CardRef> cards,
            @Schema(description = "The ids of the sites hidden from search engines (search engines are asked not "
                    + "to index them), sorted. Empty when every site may be indexed, and for a caller without "
                    + "`VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`: `hiddenFromSearchEnginesCount` tells the two apart.")
                    List<String> hiddenFromSearchEngines,
            @Schema(description = "How many sites are hidden from search engines, whether or not their ids are shown.")
                    int hiddenFromSearchEnginesCount) {
    }

    /**
     * A plugin's dashboard card.
     *
     * @param pluginId the contributing plugin
     * @param template the console template the card renders
     * @param order    its place on the dashboard
     */
    public record CardRef(
            @Schema(description = "The contributing plugin.") String pluginId,
            @Schema(description = "The console template the card renders.") String template,
            @Schema(description = "Its place on the dashboard.") int order) {
    }

    // ---- template cache ------------------------------------------------------------------------------------

    /**
     * Clears the parsed-template cache of the node that serves the call. Needs {@code CONFIGURE_PLATFORM}. Harmless:
     * each page re-reads its template on its next request; Runway evicts precisely on every edit, so this is a
     * backstop. On a cluster each node has its own cache, so the call clears only one. A dry run checks the caller
     * and reports without clearing; an applied call writes {@value #TEMPLATE_CACHE_CLEARED} to the activity log.
     */
    public TemplateCacheCleared clearTemplateCache(Caller caller, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        if (mode.applies()) {
            templateCache.evictAll();
            activity.record(caller.auditActor(), TEMPLATE_CACHE_CLEARED, caller.withAuditDetail(""));
        }
        return new TemplateCacheCleared(info.nodeName(), mode.applies());
    }

    /**
     * @param node    the node whose cache this was
     * @param cleared {@code true} when cleared; {@code false} for a dry run
     */
    @Schema(description = "The outcome of clearing a node's template cache.")
    public record TemplateCacheCleared(
            @Schema(description = "The node whose cache this was; on a cluster, the only node cleared.") String node,
            @Schema(description = "`true` when cleared; `false` for a dry run, which clears nothing.")
            boolean cleared) {
    }

    // ---- restart -------------------------------------------------------------------------------------------

    /**
     * Checks that {@code caller} may restart the node: the platform realm and {@code RESTART} (for a person, the
     * application master or a wildcard administrator, as on the console). Changes nothing; the API calls it before
     * it queues the restart job, so a refusal is an immediate {@code 403} rather than a failed job.
     */
    public void checkRestart(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.RESTART);
    }

    /**
     * Restarts the node that serves the call, to apply what only a start reads: plugin installs, upgrades and
     * removals, and kernel settings saved as pending. The context closes gracefully and the process exits with the
     * relaunch code, which the service manager (or the launcher's own loop) turns into a fresh start; without a
     * supervisor the process simply stops. Running admin API jobs finish first, since shutdown never interrupts one;
     * queued ones do not start.
     *
     * <p>Applied, it writes {@value #RESTART_REQUESTED} to the platform activity log and returns at once: the exit
     * follows on a background thread a moment later, so the answer reaches the caller. A dry run checks the caller and
     * restarts nothing. On a cluster it restarts this node only.
     *
     * @return the node, when its current process started (a caller polls {@code about} until {@code startedAt}
     *         changes), and whether a restart was asked for
     */
    public RestartRequested restart(Caller caller, Mode mode) {
        checkRestart(caller);
        Instant startedAt = Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime());
        if (mode.applies()) {
            activity.record(caller.auditActor(), RESTART_REQUESTED, caller.withAuditDetail(""));
            restarter.restart();
        }
        return new RestartRequested(info.nodeName(), startedAt, mode.applies());
    }

    /**
     * @param node       the node that restarts
     * @param startedAt  when its current process started; a different value from {@code about} means the restart
     *                   is done
     * @param restarting {@code true} when the restart was asked for; {@code false} for a dry run
     */
    public record RestartRequested(
            @Schema(description = "The node that restarts.") String node,
            @Schema(description = "When its current process started. Once `GET /__api/v1/app/about` reports a "
                    + "different `startedAt`, the restart is done.") Instant startedAt,
            @Schema(description = "`true` when the restart was asked for; `false` for a dry run.") boolean restarting) {
    }
}
