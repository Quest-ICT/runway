package mx.quest.runway.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

/** A realm's sign-in through a provider ({@link SsoSignIn#handle}). Its name is published as a metric's name. */
public class SsoFilter extends OncePerRequestFilter {

    private final SsoSignIn signIn;

    SsoFilter(SsoSignIn signIn) {
        this.signIn = signIn;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        signIn.handle(request, response, chain);
    }
}
