package mx.quest.runway.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import mx.quest.runway.platform.PlatformSettings.ScriptHost;

/**
 * The script hosts that apply to one request: read once, when the site is bound, and carried on the request
 * ({@link #ATTRIBUTE}). The page's ETag, the scripts stamped in its body and its policy all use this one reading, so an
 * operator's change in between can never pair one version's ETag with another's body.
 *
 * @param sources    the script sources, in the catalog's order
 * @param additions  directive to the sources it also gets ({@code connect-src}, {@code img-src}, …)
 */
public record SiteScripts(List<String> sources, Map<String, List<String>> additions) {

    /** Request attribute holding the {@code SiteScripts} of a request that has any; absent otherwise. */
    public static final String ATTRIBUTE = "runway.siteScripts";

    /** No script host: the site's policy as if the feature did not exist. */
    public static final SiteScripts NONE = new SiteScripts(List.of(), Map.of());

    public SiteScripts {
        sources = List.copyOf(sources);
        additions = Map.copyOf(additions);
    }

    /** What {@code hosts} add to a page's policy. */
    public static SiteScripts of(List<ScriptHost> hosts) {
        if (hosts.isEmpty()) {
            return NONE;
        }
        Map<String, List<String>> additions = new LinkedHashMap<>();
        for (ScriptHost host : hosts) {
            for (String directive : host.alsoDirectives()) {
                additions.computeIfAbsent(directive, d -> new ArrayList<>()).add(host.source());
            }
        }
        return new SiteScripts(hosts.stream().map(ScriptHost::source).toList(), additions);
    }

    /** The request's, or {@link #NONE}. */
    public static SiteScripts of(jakarta.servlet.http.HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof SiteScripts scripts ? scripts : NONE;
    }

    public boolean isEmpty() {
        return sources.isEmpty();
    }

    /** The sources as a policy writes them. */
    public String sourceList() {
        return String.join(" ", sources);
    }
}
