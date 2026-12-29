package mx.quest.runway.ops.platform;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.platform.EmbedHostService.Invalid;
import mx.quest.runway.platform.PlatformSettings.ScriptHost;
import mx.quest.runway.platform.ScriptHostService;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteHosts;
import mx.quest.runway.site.SiteScriptHosts;
import mx.quest.runway.site.SiteStore;
import org.springframework.stereotype.Service;

/**
 * The script hosts: which third-party hosts a site's public pages may take scripts from, and which site gets which.
 * Both are the operator's, never the site's. Shared by the console and the admin API.
 *
 * <p><b>Who may.</b> Reading the list needs {@code READ_SETTINGS} or {@code CONFIGURE_PLATFORM}. Any change needs
 * {@code CONFIGURE_PLATFORM} <b>and</b> {@code MANAGE_TENANCIES}, the list too: replacing an entry changes whose code
 * runs on every site it is assigned to.
 */
@Service
public class ScriptHostOperations {

    /** The action written to the platform activity log when a script host is added or changed. */
    public static final String SAVED = "platform.script-host-saved";
    /** The action written to the platform activity log when a script host is withdrawn. */
    public static final String REMOVED = "platform.script-host-removed";
    /** The action written to the platform activity log when a site's script hosts change. */
    public static final String ASSIGNED = "site.script-hosts-changed";

    /** The most sites an activity line names; more are counted. */
    private static final int MAX_SITES_NAMED = 20;

    private final OperationGuard guard;
    private final ScriptHostService hosts;
    private final SiteScriptHosts rules;
    private final SiteStore sites;
    private final AppActivityLog activity;

    public ScriptHostOperations(OperationGuard guard, ScriptHostService hosts, SiteScriptHosts rules, SiteStore sites,
                                AppActivityLog activity) {
        this.guard = guard;
        this.hosts = hosts;
        this.rules = rules;
        this.sites = sites;
        this.activity = activity;
    }

    /** The hosts, in the order they were added, each with the sites it is assigned to, as embed hosts are listed. */
    public List<ScriptHostView> list(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM);
        Map<String, List<String>> usage = usage();
        boolean named = guard.mayListSites(caller);
        return hosts.list().stream().map(host -> {
            List<String> using = usage.getOrDefault(host.id(), List.of());
            return view(host, named ? using : List.of(), using.size());
        }).toList();
    }

    private Map<String, List<String>> usage() {
        Map<String, List<String>> usage = new LinkedHashMap<>();
        for (String site : hosts.sites()) {
            for (ScriptHost host : hosts.assigned(site)) {
                usage.computeIfAbsent(host.id(), k -> new ArrayList<>()).add(site);
            }
        }
        return usage;
    }

    /**
     * Adds a host, or replaces the entry with the same id. Applied, it writes {@value #SAVED} unless nothing changed:
     * with the source it had, and the sites that run its scripts from now on.
     *
     * @throws OperationException {@code script-host.invalid} (400, naming the field), {@code script-host.duplicate} or
     *                            {@code script-host.too-many} (409); the cause carries the console's message code
     */
    public ScriptHostView save(Caller caller, String id, String label, String source, List<String> alsoDirectives,
                               Mode mode) {
        requireChanger(caller);
        String wanted = id == null ? "" : id.strip();
        ScriptHost before = hosts.list().stream().filter(host -> host.id().equalsIgnoreCase(wanted)).findFirst()
                .orElse(null);
        ScriptHost saved;
        try {
            saved = mode.applies() ? hosts.save(id, label, source, alsoDirectives)
                    : hosts.check(id, label, source, alsoDirectives);
        } catch (Invalid invalid) {
            throw refusal(invalid);
        }
        List<String> reached = usage().getOrDefault(saved.id(), List.of());
        if (mode.applies() && !saved.equals(before)) {
            activity.record(caller.auditActor(), SAVED, caller.withAuditDetail(saved.id() + " " + saved.source()
                    + (saved.alsoDirectives().isEmpty() ? "" : " " + String.join(",", saved.alsoDirectives()))
                    + (before == null || before.source().equals(saved.source()) ? "" : " was=" + before.source())
                    + (reached.isEmpty() ? "" : " sites=" + (reached.size() > MAX_SITES_NAMED ? reached.size()
                            : String.join(",", reached)))));
        }
        return view(saved, List.of(), reached.size());
    }

    /**
     * Withdraws a host: every site it was assigned to loses it on its next page. Applied, it writes {@value #REMOVED}.
     *
     * @throws OperationException {@code script-host.not-found} (404)
     */
    public WithdrawnScriptHost remove(Caller caller, String id, Mode mode) {
        requireChanger(caller);
        boolean present = hosts.has(id);
        if (!(mode.applies() ? hosts.remove(id) : present)) {
            throw new OperationException(Kind.NOT_FOUND, "script-host.not-found",
                    "No script host has the id '" + id + "'.");
        }
        if (mode.applies()) {
            activity.record(caller.auditActor(), REMOVED, caller.withAuditDetail(id));
        }
        return new WithdrawnScriptHost(id, mode.applies());
    }

    /** The script hosts assigned to a site. Needs {@code VIEW_TENANCIES} or {@code MANAGE_SITE_HOSTS}. */
    public SiteScriptHostsView of(Caller caller, String siteId) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.VIEW_TENANCIES, Permissions.MANAGE_SITE_HOSTS);
        return view(existing(siteId).id());
    }

    /**
     * Assigns exactly these hosts to a site; empty takes them all away. They apply on the next page, on the public hosts
     * the site lists. Applied, it writes {@value #ASSIGNED}.
     *
     * @throws OperationException {@code script-host.unknown} (400) for an id that is not listed;
     *                            {@code site.console-url-required} (409) when the site's console has no address of its
     *                            own; {@code site.public-host-required} (409) when the site lists no host, so they
     *                            would apply nowhere; {@code site.platform-console-unreachable} (409) when no name of
     *                            {@code runway.console.hosts} would be left for the platform console
     */
    public SiteScriptHostsView assign(Caller caller, String siteId, List<String> ids, Mode mode) {
        requireChanger(caller);
        List<String> wanted = ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
        // Taking the hosts away must work for a site whose record cannot be read: that is the way to restore it.
        if (wanted.isEmpty() && !sites.exists(siteId)) {
            throw notFound(siteId);
        }
        List<String> listed = hosts.list().stream().map(ScriptHost::id).toList();
        List<String> unknown = wanted.stream().filter(id -> !listed.contains(id)).toList();
        if (!unknown.isEmpty()) {
            throw new OperationException(Kind.INVALID, "script-host.unknown", "No script host has the id "
                    + String.join(", ", unknown) + ". Add it to the script hosts first.", "hosts",
                    Map.of("hosts", unknown)).withConsoleMessage("op.scripts.unknown", String.join(", ", unknown));
        }
        if (!mode.applies()) {
            if (!wanted.isEmpty()) {
                Site site = existing(siteId);
                requirePublicHost(site);
                requireRoom(rules, site);
            }
            return new SiteScriptHostsView(siteId, listed.stream().filter(wanted::contains).toList());
        }
        List<String> before;
        SiteScriptHostsView after;
        // Under the hold every change of a site's addresses takes: one that removes the console address meanwhile either
        // is seen here or sees this assignment.
        synchronized (SiteHosts.CLAIMS) {
            if (!wanted.isEmpty()) {
                Site now = existing(siteId);
                requirePublicHost(now);
                requireRoom(rules, now);
            }
            before = hosts.assigned(siteId).stream().map(ScriptHost::id).toList();
            if (!hosts.assign(siteId, wanted, () -> sites.exists(siteId))) {
                throw notFound(siteId);
            }
            after = view(siteId);
        }
        if (!after.hosts().equals(before)) {
            activity.record(caller.auditActor(), ASSIGNED, caller.withAuditDetail(siteId + " hosts="
                    + (after.hosts().isEmpty() ? "-" : String.join(",", after.hosts()))));
        }
        return after;
    }

    /**
     * Refuses script hosts for a {@code site} that lists no public host. They apply only on the hosts a site lists; the
     * default site's pages also stop answering on the names nobody lists where the platform console answers, so without
     * one it would answer nowhere.
     */
    public static void requirePublicHost(Site site) {
        if (site.hosts().isEmpty()) {
            throw new OperationException(Kind.CONFLICT, "site.public-host-required", "Script hosts apply only on the "
                    + "public hosts a site lists, and this one lists none. Give it a host first; to take its last host "
                    + "away, take the script hosts away first.", "hosts", Map.of())
                    .withConsoleMessage("op.scripts.hostRequired");
        }
    }

    /** Refuses a {@code site} with script hosts whose console, or the platform's, would share their origin. */
    public static void requireRoom(SiteScriptHosts rules, Site site) {
        if (!site.separateConsole()) {
            throw new OperationException(Kind.CONFLICT, "site.console-url-required", "A site with script hosts needs a "
                    + "console address of its own, so that their scripts cannot act as a signed-in site manager. Set "
                    + "the site's `consoleUrl` first, together with its `hosts`; to remove it, take the script hosts away first.", "consoleUrl",
                    Map.of()).withConsoleMessage("op.scripts.consoleRequired");
        }
        if (!rules.leavesThePlatformConsole(site)) {
            throw new OperationException(Kind.CONFLICT, "site.platform-console-unreachable", "Every name in "
                    + "`runway.console.hosts` would be a public host of a site with script hosts, where the platform "
                    + "console does not answer. Add a name to that list that serves no such site.", "hosts", Map.of())
                    .withConsoleMessage("op.scripts.platformConsole");
        }
    }

    private void requireChanger(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        guard.requireAny(caller, Permissions.MANAGE_TENANCIES);
    }

    private Site existing(String siteId) {
        return sites.find(siteId).orElseThrow(() -> notFound(siteId));
    }

    private static OperationException notFound(String siteId) {
        return new OperationException(Kind.NOT_FOUND, "site.not-found", "There is no site '" + siteId + "'.");
    }

    private static OperationException refusal(Invalid invalid) {
        String code = invalid.code();
        String sentence = Character.toUpperCase(invalid.getMessage().charAt(0)) + invalid.getMessage().substring(1) + ".";
        OperationException refused = switch (code) {
            case "duplicate" -> new OperationException(Kind.CONFLICT, "script-host.duplicate", sentence, "source",
                    Map.of());
            case "tooMany" -> new OperationException(Kind.CONFLICT, "script-host.too-many", sentence);
            default -> new OperationException(Kind.INVALID, "script-host.invalid", sentence, switch (code) {
                case "badId" -> "id";
                case "badLabel" -> "label";
                case "badSource", "wildcard" -> "source";
                default -> "alsoDirectives";
            }, Map.of());
        };
        refused.initCause(invalid);
        return refused;
    }

    private SiteScriptHostsView view(String siteId) {
        return new SiteScriptHostsView(siteId, hosts.assigned(siteId).stream().map(ScriptHost::id).toList());
    }

    private static ScriptHostView view(ScriptHost host, List<String> sites, int siteCount) {
        return new ScriptHostView(host.id(), host.label(), host.source(), host.alsoDirectives(), List.copyOf(sites),
                siteCount);
    }

    /** A script host. */
    public record ScriptHostView(
            @Schema(description = "Its id: lowercase letters, digits and dashes, such as `google-tag`.") String id,
            @Schema(description = "Its name on the console.") String label,
            @Schema(description = "The source scripts may come from: exactly `https://` and a host, such as "
                    + "`https://www.googletagmanager.com`.") String source,
            @Schema(description = "The other directives the source joins on the same sites (`connect-src`, "
                    + "`img-src`, …).") List<String> alsoDirectives,
            @Schema(description = "The sites it is assigned to. Empty in the answer to a change, and for a caller "
                    + "without `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`: `siteCount` always tells how many.")
            List<String> sites,
            @Schema(description = "How many sites it is assigned to, whether or not their ids are shown.")
            int siteCount) {
    }

    /** A site's script hosts. */
    public record SiteScriptHostsView(
            @Schema(description = "The site.") String siteId,
            @Schema(description = "The ids of the script hosts assigned to it, in the list's order.")
            List<String> hosts) {
    }

    /**
     * @param id      the withdrawn host
     * @param applied {@code false} for a dry run
     */
    public record WithdrawnScriptHost(
            @Schema(description = "The withdrawn host.") String id,
            @Schema(description = "`false` for a dry run.") boolean applied) {
    }
}
