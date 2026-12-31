package mx.quest.runway.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import mx.quest.runway.twofactor.TwoFactorService;

/**
 * What the sign-in page asks for once the password was right: a code, or setting up the second factor this console
 * requires. {@link SecondFactorFilter} leaves it on the request, and the realm's sign-in controller shows
 * {@link #VIEW} instead of the password form.
 *
 * @param username     whose sign-in it is
 * @param setup        the QR code and secret to set up the app, or {@code null} when a code is asked
 * @param rememberDays the days offered for not asking again on this browser; 0 = not offered
 */
public record SignInPrompt(String username, TwoFactorService.Setup setup, int rememberDays) {

    public static final String VIEW = "operator/login-code";
    static final String ATTRIBUTE = SignInPrompt.class.getName();

    public static Optional<SignInPrompt> of(HttpServletRequest request) {
        return Optional.ofNullable((SignInPrompt) request.getAttribute(ATTRIBUTE));
    }
}
