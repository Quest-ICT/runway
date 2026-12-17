package mx.quest.runway.console;

import mx.quest.runway.ops.Caller;
import mx.quest.runway.security.RunwayUserDetails;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;

/**
 * The console's side of the operations layer: the signed-in person as an operation's
 * {@link Caller}. A console adapter builds the caller here, calls the operation, and shows an
 * {@link mx.quest.runway.ops.OperationException}'s message as its error flash.
 */
public final class ConsoleCallers {

    private ConsoleCallers() {
    }

    /**
     * The signed-in person, acting for {@code siteId} in the site realm ({@code null} in the platform realm). Fails
     * closed with {@code 403} when the request carries no person, which the console chains never let happen.
     */
    public static Caller.Person person(Authentication authentication, String siteId) {
        if (authentication != null && authentication.getPrincipal() instanceof RunwayUserDetails user) {
            return Caller.person(user, siteId);
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "no signed-in person");
    }

    /**
     * What the console shows for a refused operation: its console message in the operator's language when it names
     * one, else its English message.
     */
    public static String message(org.springframework.context.MessageSource messages,
                                 mx.quest.runway.ops.OperationException refused) {
        if (refused.consoleKey() == null) {
            return refused.getMessage();
        }
        return messages.getMessage(refused.consoleKey(), refused.consoleArgs(), refused.getMessage(),
                org.springframework.context.i18n.LocaleContextHolder.getLocale());
    }

    /** The signed-in platform operator. */
    public static Caller.Person platform(Authentication authentication) {
        return person(authentication, null);
    }
}
