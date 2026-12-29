package mx.quest.runway.site;

import java.net.URI;
import java.util.Optional;

/**
 * The rule for a site's {@link Site#consoleUrl}: an origin like the base URL ({@link SiteBaseUrl}), whose host is a DNS
 * name that is not one the site's public pages use. Whether another site has the name is {@link SiteHosts}' to say.
 */
public final class SiteConsoleUrl {

    private SiteConsoleUrl() {
    }

    /**
     * {@code text} in its stored form, or {@code null} for blank (no address of its own).
     *
     * @throws IllegalArgumentException naming what is wrong
     */
    public static String normalize(String text) {
        String origin;
        try {
            origin = SiteBaseUrl.normalize(text);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(invalid.getMessage().replace("the base URL", "the console address"));
        }
        if (origin != null && !SiteHosts.isValid(URI.create(origin).getHost())) {
            throw new IllegalArgumentException("the console address needs a host name, such as "
                    + "https://admin.example.com");
        }
        return origin;
    }

    /** The host of {@code site}'s console address, or empty when it has none or it cannot be read. */
    public static Optional<String> host(Site site) {
        if (!site.separateConsole()) {
            return Optional.empty();
        }
        try {
            return Optional.of(URI.create(normalize(site.consoleUrl())).getHost());
        } catch (IllegalArgumentException unreadable) {
            return Optional.empty();
        }
    }

    /**
     * Rejects a console address on a host the site's public pages answer on or link to: the two would share an origin
     * (or the pages' own links would lead to the console).
     *
     * @throws IllegalArgumentException naming the host
     */
    public static void requireApart(Site site) {
        String host = host(site).orElse(null);
        if (host == null) {
            return;
        }
        boolean publicHost = site.hosts().stream().anyMatch(h -> SiteHosts.key(h).equals(SiteHosts.key(host)));
        if (publicHost || SiteHosts.key(host).equals(SiteHosts.key(baseHost(site)))) {
            throw new IllegalArgumentException("the console address cannot use '" + host + "': the site's public pages "
                    + "are on it. Give the console a host name of its own");
        }
    }

    /** The host of {@code site}'s base URL, or {@code null} when it has none or it cannot be read. */
    public static String baseHost(Site site) {
        try {
            return site.baseUrl() == null ? null : URI.create(site.baseUrl().trim()).getHost();
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
    }
}
