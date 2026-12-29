package mx.quest.runway.site;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import mx.quest.runway.platform.ScriptHostService;
import mx.quest.runway.web.ConsoleHostFilter;
import mx.quest.runway.web.ConsoleHostProperties;
import mx.quest.runway.web.SiteScripts;
import org.springframework.stereotype.Service;

/**
 * Where the operator's script hosts ({@link ScriptHostService}) apply. A third-party script can act as anyone signed in
 * on the origin it runs on, so it runs only where nobody can be:
 * <ul>
 *   <li>only on a site whose console has an address of its own ({@link Site#consoleUrl}), checked on every request, so
 *       that no change of the site by any path (a restore, a hand edit) brings the two together;</li>
 *   <li>only on the public hosts the site lists. The default site also answers on names nobody bound (the server's
 *       address, {@code localhost}), where the platform console answers too.</li>
 * </ul>
 * And the other way round, the platform console does not answer on a host where they apply
 * ({@link #refusesPlatformConsole}), and where it answers on a name nobody bound, the default site's pages do not
 * ({@link #keepsPagesOff}): withholding the scripts' permission is not enough there, since the pages still hold their
 * tags, which run while the policy only reports, or through a script of the site itself.
 */
@Service
public class SiteScriptHosts {

    private final ScriptHostService hosts;
    private final SiteResolver resolver;
    private final Set<String> consoleHosts;

    public SiteScriptHosts(ScriptHostService hosts, SiteResolver resolver, ConsoleHostProperties console) {
        this.hosts = hosts;
        this.resolver = resolver;
        this.consoleHosts = console.getHosts() == null ? Set.of() : console.getHosts().stream()
                .filter(java.util.Objects::nonNull).map(ConsoleHostFilter::normalize).filter(h -> !h.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /** What applies to a request for {@code site} that came in on {@code serverName}. */
    public SiteScripts on(Site site, String serverName) {
        if (!site.separateConsole() || resolver.isConsoleHost(serverName)
                || resolver.resolveExplicit(serverName).filter(s -> s.id().equals(site.id())).isEmpty()) {
            return SiteScripts.NONE;
        }
        return SiteScripts.of(hosts.assigned(site.id()));
    }

    /**
     * Whether {@code serverName} is a name no site lists that reaches the default site, on which the platform console
     * answers while that site has script hosts: only the consoles may answer there, no page of the site.
     */
    public boolean keepsPagesOff(String serverName) {
        if (resolver.resolveExplicit(serverName).isPresent()
                || !consoleHosts.isEmpty() && !consoleHosts.contains(SiteHosts.key(serverName))) {
            return false;
        }
        return resolver.resolve(serverName).map(site -> assignedTo(site.id())).orElse(false);
    }

    /** Whether the operator gave {@code siteId} any script host, whether or not they apply anywhere yet. */
    public boolean assignedTo(String siteId) {
        return !hosts.assigned(siteId).isEmpty();
    }

    /** Whether {@code serverName} is a public host of a site with script hosts, so no console may answer there. */
    public boolean refusesPlatformConsole(String serverName) {
        return resolver.resolveExplicit(serverName).map(site -> !on(site, serverName).isEmpty()).orElse(false);
    }

    /**
     * Whether the platform console keeps a name to answer on if {@code site}, as given, has script hosts. Always, with
     * {@code runway.console.hosts} unset: unbound names, and the default site's console address. With a list, one of its
     * names must stay off every public host with third-party scripts.
     */
    public boolean leavesThePlatformConsole(Site site) {
        if (consoleHosts.isEmpty()) {
            return true;
        }
        List<String> own = platformConsoleNames(site);
        return consoleHosts.stream().anyMatch(name -> !own.contains(name)
                // A name this same site has now and gives up is free: judged by the record as given, not as indexed.
                && (resolver.resolveExplicit(name).filter(now -> now.id().equals(site.id())).isPresent()
                        || !refusesPlatformConsole(name)));
    }

    /** The names of {@code runway.console.hosts} that are public hosts of {@code site}, as given. */
    public List<String> platformConsoleNames(Site site) {
        return site.hosts().stream().map(SiteHosts::key).filter(consoleHosts::contains).toList();
    }
}
