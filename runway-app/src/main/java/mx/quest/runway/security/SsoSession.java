package mx.quest.runway.security;

import java.io.Serializable;
import java.time.Duration;

/**
 * That a session was signed in through a provider. {@link AccountStateFilter} ends it when its time is up, or the link or the
 * provider's use on this console is gone; otherwise somebody removed at the provider would stay in for as long as they click.
 *
 * @param until in milliseconds
 */
record SsoSession(String providerId, String linkId, long until) implements Serializable {

    private static final long serialVersionUID = 1L;

    static final Duration LONGEST = Duration.ofHours(12);
}
