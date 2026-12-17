package mx.quest.runway.api;

import java.util.Optional;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.web.AppRealmPaths;

/**
 * The one definition of the admin API's paths. The API lives under the kernel prefix {@code /__api}, like
 * {@code /__app} and {@code /__admin}, so no page or plugin route can ever be served there and nothing a site
 * publishes is shadowed by it.
 *
 * <ul>
 *   <li>{@code /__api/v1/app/…}: the platform (application) realm. No site is bound.</li>
 *   <li>{@code /__api/v1/sites/{siteId}/…}: one site's realm. The site is bound from the path by exact id, never
 *       from the Host header and never by falling back to the default site.</li>
 * </ul>
 *
 * <p>The predicates take a <b>decoded</b> path ({@code RequestPaths.normalized}), like {@link AppRealmPaths}.
 */
public final class ApiPaths {

    /** The API's namespace: the path itself and everything under it. */
    public static final String PREFIX = "/__api";

    /** Version 1 of the API. */
    public static final String V1 = PREFIX + "/v1";

    /** The platform realm under version 1. */
    public static final String APP = V1 + "/app";

    /** The site realm under version 1; a site id follows. */
    public static final String SITES = V1 + "/sites";

    private ApiPaths() {
    }

    /** Whether the decoded {@code path} is the API's ({@code /__api} or under it, never {@code /__apiX}). */
    public static boolean isApi(String path) {
        return AppRealmPaths.inNamespace(path, PREFIX);
    }

    /** Whether the decoded {@code path} is in the platform realm of version 1. */
    public static boolean isPlatform(String path) {
        return AppRealmPaths.inNamespace(path, APP);
    }

    /**
     * The site id a decoded site-realm path names ({@code /__api/v1/sites/{siteId}} or under it), if the segment is
     * a safe identifier ({@link PathSafety#isSafeId}, the site store's own rule). Empty for every other path,
     * including {@code /__api/v1/sites} itself.
     */
    public static Optional<String> siteId(String path) {
        if (path == null || !path.startsWith(SITES + "/")) {
            return Optional.empty();
        }
        String rest = path.substring(SITES.length() + 1);
        int slash = rest.indexOf('/');
        String id = slash < 0 ? rest : rest.substring(0, slash);
        return PathSafety.isSafeId(id) ? Optional.of(id) : Optional.empty();
    }
}
