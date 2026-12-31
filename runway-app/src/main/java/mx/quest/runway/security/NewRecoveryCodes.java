package mx.quest.runway.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.List;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.TwoFactorService;

/**
 * Recovery codes just made, kept in the session until the Account screen shows them: once, to the account they are for.
 * Encrypted there, since on a cluster the session leaves this server's memory.
 */
public final class NewRecoveryCodes {

    private static final String KEY = "RUNWAY_NEW_RECOVERY_CODES::";

    private NewRecoveryCodes() {
    }

    public static void keep(HttpServletRequest request, TwoFactorService cipher, AccountRef account, List<String> codes) {
        request.getSession(true).setAttribute(KEY + account.key(), cipher.sealForSession(String.join(" ", codes)));
    }

    /** The codes to show now, or an empty list; they are gone from the session afterwards. */
    public static List<String> take(HttpServletRequest request, TwoFactorService cipher, AccountRef account) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(KEY + account.key()) instanceof String codes)) {
            return List.of();
        }
        session.removeAttribute(KEY + account.key());
        return List.of(cipher.unseal(codes).split(" "));
    }
}
