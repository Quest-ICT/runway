package mx.quest.runway.platform;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import mx.quest.runway.platform.EmbedHostService.Invalid;
import mx.quest.runway.platform.PlatformSettings.EmbedHost;
import mx.quest.runway.platform.PlatformSettings.ScriptHost;
import org.springframework.stereotype.Service;

/**
 * The hosts the operator lets a site's public pages take scripts from, and which sites get which: a catalog
 * ({@code platform.yml scriptHosts}) and the operator's assignments ({@code siteScriptHosts}). Both live with the
 * platform's settings, never in a site's folder, which the site can write through a restored backup.
 *
 * <p>An assignment names catalog ids and is read against the catalog every time, so withdrawing a host takes it from
 * every site on its next page. Where the scripts then apply is {@code SiteScriptHosts}' to say.
 *
 * <p>A source is one exact host: under a page's nonce the allowlist decides what runs, and a vendor's wildcard often
 * covers names its users control.
 */
@Service
public class ScriptHostService {

    private static final int MAX_HOSTS = 100;

    private final PlatformSettingsStore platform;

    public ScriptHostService(PlatformSettingsStore platform) {
        this.platform = platform;
    }

    /**
     * The catalog, in the order the operator added the hosts, without the entries of a file edited by hand that break the
     * rules ({@link ThirdPartyHosts}).
     */
    public List<ScriptHost> list() {
        return platform.hosts().scripts();
    }

    /** The hosts assigned to {@code siteId} that are still in the catalog, in the catalog's order. */
    public List<ScriptHost> assigned(String siteId) {
        return platform.hosts().assigned().getOrDefault(siteId, List.of());
    }

    /** The ids of the sites with at least one host of the catalog assigned. */
    public List<String> sites() {
        return platform.hosts().assigned().keySet().stream().sorted().toList();
    }

    /**
     * Adds a host to the catalog, or replaces the one with the same id: the sites it is assigned to get the new source
     * on their next page.
     *
     * @throws Invalid naming the first rule the entry breaks
     */
    public ScriptHost save(String id, String label, String source, List<String> alsoDirectives) {
        ScriptHost host = validate(id, label, source, alsoDirectives);
        platform.update(current -> current.withScriptHosts(merged(current.scriptHosts(), host)));
        return host;
    }

    /** The entry {@link #save} would store, checked against the catalog as it is now, writing nothing. */
    public ScriptHost check(String id, String label, String source, List<String> alsoDirectives) {
        ScriptHost host = validate(id, label, source, alsoDirectives);
        merged(platform.get().scriptHosts(), host);
        return host;
    }

    /** Whether {@link #remove} would find the host, one that breaks the rules included. */
    public boolean has(String id) {
        return platform.get().scriptHosts().stream().anyMatch(host -> is(host, id));
    }

    private static boolean is(ScriptHost host, String id) {
        return host.id() != null && ThirdPartyHosts.key(host.id()).equals(ThirdPartyHosts.key(id));
    }

    /** Withdraws a host from the catalog and from every site it was assigned to; {@code false} when there is none. */
    public boolean remove(String id) {
        AtomicBoolean removed = new AtomicBoolean();
        platform.update(current -> {
            List<ScriptHost> next = new ArrayList<>(current.scriptHosts());
            if (!next.removeIf(host -> is(host, id))) {
                return current;
            }
            removed.set(true);
            PlatformSettings changed = current.withScriptHosts(next);
            // Not left behind: a later host with the same id must not reach these sites by itself.
            for (var entry : current.siteScriptHosts().entrySet()) {
                changed = changed.withSiteScriptHosts(entry.getKey(),
                        entry.getValue().stream().filter(assigned -> !ThirdPartyHosts.key(assigned).equals(ThirdPartyHosts.key(id))).toList());
            }
            return changed;
        });
        return removed.get();
    }

    /** Assigns exactly these hosts to {@code siteId}; ids the catalog does not have are left out. */
    public void assign(String siteId, List<String> ids) {
        assign(siteId, ids, () -> true);
    }

    /**
     * {@link #assign(String, List)} while the site exists: a site deleted meanwhile took its assignment with it, and
     * putting that back would give the hosts to the next site of the same id.
     *
     * @param exists whether the site is still there, asked when nothing else can change the settings
     * @return {@code false}, and nothing assigned, when it is not
     */
    public boolean assign(String siteId, List<String> ids, BooleanSupplier exists) {
        AtomicBoolean there = new AtomicBoolean();
        platform.update(current -> {
            there.set(exists.getAsBoolean());
            return !there.get() ? current : current.withSiteScriptHosts(siteId,
                    ThirdPartyHosts.of(current, problem -> { }).scripts().stream().map(ScriptHost::id)
                            .filter(ids::contains).toList());
        });
        return there.get();
    }

    /** The entry as it is stored: checked and normalized. */
    static ScriptHost validate(String id, String label, String source, List<String> alsoDirectives) {
        EmbedHost entry = EmbedHostService.entry(id, label, source, alsoDirectives);
        if (entry.source().contains("*")) {
            throw new Invalid("wildcard", "a script source is one exact host: a wildcard can cover names other people "
                    + "control");
        }
        return new ScriptHost(entry.id(), entry.label(), entry.source(), entry.directives());
    }

    private static List<ScriptHost> merged(List<ScriptHost> catalog, ScriptHost host) {
        List<ScriptHost> next = new ArrayList<>();
        boolean replaced = false;
        for (ScriptHost existing : catalog) { // as stored: an entry that breaks the rules may lack its id or source
            if (is(existing, host.id())) {
                if (!replaced) {
                    next.add(host);
                }
                replaced = true;
            } else {
                if (existing.id() != null && host.source().equals(existing.source())) {
                    throw new Invalid("duplicate", "that source is already in the list as '" + existing.id() + "'");
                }
                next.add(existing);
            }
        }
        if (!replaced) {
            if (next.size() >= MAX_HOSTS) {
                throw new Invalid("tooMany", "at most " + MAX_HOSTS + " script hosts can be listed");
            }
            next.add(host);
        }
        return next;
    }
}
