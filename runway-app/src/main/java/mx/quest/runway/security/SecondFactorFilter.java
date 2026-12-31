package mx.quest.runway.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The code step of a realm's sign-in ({@link SecondFactorSignIn#handle}). It stands before {@link LoginProtectionFilter},
 * whose honeypot and CAPTCHA belong to the password form; the per-address lockout it checks itself. Its name is published
 * as a metric's name, like every chain filter's.
 */
public class SecondFactorFilter extends OncePerRequestFilter {

    private final SecondFactorSignIn signIn;

    SecondFactorFilter(SecondFactorSignIn signIn) {
        this.signIn = signIn;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        signIn.handle(request, response, chain);
    }
}
