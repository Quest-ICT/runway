package mx.quest.runway.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import mx.quest.runway.site.SiteCspService;

/**
 * The Content Security Policy for one site's public pages: the platform's, or the site's own strict one
 * ({@link SiteCspService#strict}, {@link RunwayCspProperties#forStrictSite}), plus the approved embed hosts the site
 * switched on ({@link SiteCspService#additions}); {@code null} when the platform policy applies unchanged.
 *
 * <p>Built templates are cached by their content, not by site, so sites with the same choices share one and a
 * change in either the operator's list or a site's choice simply produces a different key. The cache is cleared if
 * it ever grows past {@link #MAX_CACHED} distinct combinations.
 */
public final class SiteCspPolicies implements BiFunction<String, SiteScripts, SiteCspPolicies.SitePolicy> {

    static final int MAX_CACHED = 1000;

    /**
     * One site's policy.
     *
     * @param template the policy, with the placeholders {@link CspFilter} fills in
     * @param enforced whether browsers must block what it does not allow even where the platform's policy only reports
     */
    public record SitePolicy(String template, boolean enforced) {
    }

    private record Key(boolean strict, Map<String, List<String>> additions) { // script-src: the site's script hosts
    }

    private final RunwayCspProperties properties;
    private final RunwayCspProperties strictProperties;
    private final List<String> pluginHosts;
    private final SiteCspService sites;
    private final Map<Key, SitePolicy> built = new ConcurrentHashMap<>();

    public SiteCspPolicies(RunwayCspProperties properties, List<String> pluginHosts, SiteCspService sites) {
        this.properties = properties;
        this.strictProperties = properties.forStrictSite();
        this.pluginHosts = List.copyOf(pluginHosts);
        this.sites = sites;
    }

    /**
     * The policy of {@code siteId}'s public pages, or {@code null} for the platform policy.
     *
     * @param scripts the script hosts that apply to the request, valid under the strict policy too
     */
    @Override
    public SitePolicy apply(String siteId, SiteScripts scripts) {
        Map<String, List<String>> additions = sites.additions(siteId);
        if (!scripts.isEmpty()) {
            additions = new LinkedHashMap<>(additions);
            additions.put("script-src", scripts.sources());
            for (var also : scripts.additions().entrySet()) {
                additions.merge(also.getKey(), also.getValue(),
                        (own, more) -> Stream.concat(own.stream(), more.stream()).distinct().toList());
            }
        }
        Key key = new Key(sites.strict(siteId), Map.copyOf(additions));
        if (!key.strict() && key.additions().isEmpty()) {
            return null;
        }
        if (built.size() > MAX_CACHED) {
            built.clear();
        }
        return built.computeIfAbsent(key, k -> k.strict()
                ? new SitePolicy(strictProperties.buildPolicy(List.of(), k.additions()), true)
                : new SitePolicy(properties.buildPolicy(pluginHosts, k.additions()), false));
    }
}
