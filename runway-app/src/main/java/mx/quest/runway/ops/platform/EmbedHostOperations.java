package mx.quest.runway.ops.platform;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.platform.EmbedHostService;
import mx.quest.runway.platform.PlatformSettings.EmbedHost;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteCspService;
import mx.quest.runway.site.SiteStore;
import org.springframework.stereotype.Service;

/**
 * The hosts the operator approves for embedding (Settings → Embed hosts): each one a source that a site may switch
 * on for its own public pages' Content Security Policy, limited to the directives approved here. Shared by the
 * console and the admin API; each operation checks its caller itself.
 *
 * <p>Reading needs {@code READ_SETTINGS} or {@code CONFIGURE_PLATFORM}; approving and withdrawing need
 * {@code CONFIGURE_PLATFORM}. A withdrawal applies to every site that had switched the host on, from its next page.
 */
@Service
public class EmbedHostOperations {

    /** The action written to the platform activity log when a host is approved or changed. */
    public static final String SAVED = "platform.embed-host-saved";
    /** The action written to the platform activity log when a host is withdrawn. */
    public static final String REMOVED = "platform.embed-host-removed";

    private final OperationGuard guard;
    private final EmbedHostService hosts;
    private final SiteStore sites;
    private final SiteCspService siteCsp;
    private final AppActivityLog activity;

    public EmbedHostOperations(OperationGuard guard, EmbedHostService hosts, SiteStore sites, SiteCspService siteCsp,
                               AppActivityLog activity) {
        this.guard = guard;
        this.hosts = hosts;
        this.sites = sites;
        this.siteCsp = siteCsp;
        this.activity = activity;
    }

    /**
     * The approved hosts, in the order they were added, each with how many sites switched it on and, for a caller who
     * may list sites ({@code VIEW_TENANCIES} or {@code MANAGE_SITE_HOSTS}), which ones.
     */
    public List<EmbedHostView> list(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM);
        Map<String, List<String>> usage = usage();
        boolean named = guard.mayListSites(caller);
        return hosts.list().stream().map(host -> {
            List<String> using = usage.getOrDefault(host.id(), List.of());
            return view(host, named ? using : List.of(), using.size());
        }).toList();
    }

    /** The ids of the sites that switched each host on, by host id. */
    private Map<String, List<String>> usage() {
        Map<String, List<String>> usage = new LinkedHashMap<>();
        for (Site site : sites.findAll()) {
            for (String id : new LinkedHashSet<>(siteCsp.chosen(site.id()))) {
                usage.computeIfAbsent(id, k -> new ArrayList<>()).add(site.id());
            }
        }
        return usage;
    }

    /**
     * Approves a host, or replaces the entry with the same id. Applied, it writes {@value #SAVED} with the id, source
     * and directives. A dry run checks it against the list as it is now and writes nothing.
     *
     * @throws OperationException {@code embed-host.invalid} (400, naming the field), {@code embed-host.duplicate} or
     *                            {@code embed-host.too-many} (409); the cause carries the console's message code
     */
    public EmbedHostView save(Caller caller, String id, String label, String source, List<String> directives,
                              Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        EmbedHost saved;
        try {
            saved = mode.applies() ? hosts.save(id, label, source, directives)
                    : hosts.check(id, label, source, directives);
        } catch (EmbedHostService.Invalid invalid) {
            throw refusal(invalid);
        }
        if (mode.applies()) {
            activity.record(caller.auditActor(), SAVED, caller.withAuditDetail(
                    saved.id() + " " + saved.source() + " " + String.join(",", saved.directives())));
        }
        return view(saved, List.of(), usage().getOrDefault(saved.id(), List.of()).size());
    }

    /**
     * Withdraws a host: every site that had switched it on stops getting it on its next page. Applied, it writes
     * {@value #REMOVED}. A dry run checks that the host exists and writes nothing.
     *
     * @throws OperationException {@code embed-host.not-found} (404)
     */
    public Removed remove(Caller caller, String id, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        boolean present = hosts.list().stream().anyMatch(host -> host.id().equals(id));
        boolean removed = mode.applies() ? hosts.remove(id) : present;
        if (!removed) {
            throw new OperationException(OperationException.Kind.NOT_FOUND, "embed-host.not-found",
                    "No approved embed host has the id '" + id + "'.");
        }
        if (mode.applies()) {
            activity.record(caller.auditActor(), REMOVED, caller.withAuditDetail(id));
        }
        return new Removed(id, mode.applies());
    }

    private static OperationException refusal(EmbedHostService.Invalid invalid) {
        String code = invalid.code();
        OperationException refused = switch (code) {
            case "duplicate" -> new OperationException(OperationException.Kind.CONFLICT, "embed-host.duplicate",
                    "This source is already approved: " + invalid.getMessage() + ".", "source", Map.of());
            case "tooMany" -> new OperationException(OperationException.Kind.CONFLICT, "embed-host.too-many",
                    "No more hosts can be approved: " + invalid.getMessage() + ". Withdraw one first.");
            default -> new OperationException(OperationException.Kind.INVALID, "embed-host.invalid",
                    capitalized(invalid.getMessage()) + ".", field(code), Map.of());
        };
        refused.initCause(invalid);
        return refused;
    }

    private static String field(String code) {
        return switch (code) {
            case "badId" -> "id";
            case "badLabel" -> "label";
            case "badSource" -> "source";
            default -> "directives";
        };
    }

    private static String capitalized(String text) {
        return text == null || text.isEmpty() ? "" : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private static EmbedHostView view(EmbedHost host, List<String> sites, int siteCount) {
        return new EmbedHostView(host.id(), host.label(), host.source(), host.directives(), List.copyOf(sites),
                siteCount);
    }

    /** An approved host. */
    public record EmbedHostView(
            @Schema(description = "Its id: lowercase letters, digits and dashes, such as `youtube`.") String id,
            @Schema(description = "Its name on the console.") String label,
            @Schema(description = "The source added to the policy: `https://` and a host, such as "
                    + "`https://www.youtube-nocookie.com`.") String source,
            @Schema(description = "The directives it may join (`frame-src`, `img-src`, …).") List<String> directives,
            @Schema(description = "The sites that switched it on. Empty in the answer to an approval, and for a "
                    + "caller without `VIEW_TENANCIES` or `MANAGE_SITE_HOSTS`: `siteCount` always tells how many.")
            List<String> sites,
            @Schema(description = "How many sites switched it on, whether or not their ids are shown.")
            int siteCount) {
    }

    /**
     * @param id      the withdrawn host
     * @param applied {@code false} for a dry run
     */
    public record Removed(
            @Schema(description = "The withdrawn host.") String id,
            @Schema(description = "`false` for a dry run.") boolean applied) {
    }
}
