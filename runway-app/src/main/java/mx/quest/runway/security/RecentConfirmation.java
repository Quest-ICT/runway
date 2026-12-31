package mx.quest.runway.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.time.Duration;

/**
 * Remembers in the session that its person gave a code a short while ago, so that a row of serious changes asks once. A
 * sign-in with a code counts; one from a remembered browser does not, since no code was given.
 *
 * <p>Kept under the id of the second factor the code was for, a random one that only this server knows. A principal id would
 * not do: one session can hold sign-ins to several consoles, and a site's file decides its users' ids.
 */
public final class RecentConfirmation {

    public static final Duration LASTS = Duration.ofMinutes(15);
    /** From here on a screen asks again already, so that a long form is not sent just after the time is up. */
    static final Duration FRESH = Duration.ofMinutes(10);
    private static final String KEY = "RUNWAY_CODE_GIVEN_AT::";

    private RecentConfirmation() {
    }

    /** @param secondFactorId the enrolment the code was for ({@code TwoFactorService.enrolmentId}) */
    public static void record(HttpServletRequest request, String secondFactorId) {
        if (!secondFactorId.isEmpty()) {
            request.getSession(true).setAttribute(KEY + secondFactorId, System.currentTimeMillis());
        }
    }

    /** Forgets it, for a new sign-in without a code. */
    static void clear(HttpServletRequest request, String secondFactorId) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(KEY + secondFactorId);
        }
    }

    /** Whether {@code person} may make a guarded change now. */
    public static boolean given(HttpServletRequest request, RunwayUserDetails person) {
        return within(request, person, LASTS);
    }

    /** Whether a screen need not ask yet. */
    public static boolean fresh(HttpServletRequest request, RunwayUserDetails person) {
        return within(request, person, FRESH);
    }

    private static boolean within(HttpServletRequest request, RunwayUserDetails person, Duration time) {
        HttpSession session = request.getSession(false);
        return session != null && session.getAttribute(KEY + person.secondFactorId()) instanceof Long at
                && Math.abs(System.currentTimeMillis() - at) < time.toMillis();
    }
}
