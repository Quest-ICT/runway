package mx.quest.runway.site;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;
import java.util.Optional;
import mx.quest.runway.web.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Whether search engines are asked to index a site: the {@code searchEngines} key of its {@code site.yml}.
 *
 * <p>A site that is {@link #HIDDEN} answers every request on its hosts with {@code X-Robots-Tag: noindex, nofollow},
 * serves a {@code robots.txt} that disallows everything, and answers {@code 404} for the sitemap, {@code llms.txt}
 * and the IndexNow key file ({@link SearchEnginesFilter}). It is for a staging or development copy of a public site,
 * and for a site that is not ready to be found: the pages stay reachable to anyone who has the address.
 *
 * <p>A {@code site.yml} without the key reads as {@link #VISIBLE}, so every site written before the setting existed
 * keeps being indexed exactly as before.
 */
public enum SearchEngines {

    /** Search engines may index the site (default). */
    VISIBLE,
    /** Search engines are asked not to index the site, and the discovery files are withheld. */
    HIDDEN;

    private static final Logger log = LoggerFactory.getLogger(SearchEngines.class);

    /** The stored (and form and API) key: the lower-case name. */
    @JsonValue
    public String key() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Whether the site is hidden from search engines. */
    public boolean hidden() {
        return this == HIDDEN;
    }

    /**
     * Parses a stored key, case-insensitively. {@code null} or blank is {@link #VISIBLE} (a {@code site.yml} that
     * predates the setting). An unknown value is {@link #HIDDEN}, logged: the only reason to write the key by hand is
     * to hide a site, so a typo in it must not publish a staging copy to search engines. The console's dashboard
     * shows the state, so an unintended {@code hidden} is visible to the operator at once.
     */
    @JsonCreator
    public static SearchEngines fromKey(String key) {
        if (key == null || key.isBlank()) {
            return VISIBLE;
        }
        return parseStrict(key).orElseGet(() -> {
            log.warn("unknown searchEngines value '{}' in a site.yml — treating the site as hidden from search "
                    + "engines; write 'visible' or 'hidden'", LogSafe.value(key, 40));
            return HIDDEN;
        });
    }

    /** Parses a submitted value strictly: empty for anything that is not {@code visible} or {@code hidden}. */
    public static Optional<SearchEngines> parseStrict(String key) {
        if (key == null) {
            return Optional.empty();
        }
        String wanted = key.strip().toLowerCase(Locale.ROOT);
        for (SearchEngines value : values()) {
            if (value.key().equals(wanted)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }
}
