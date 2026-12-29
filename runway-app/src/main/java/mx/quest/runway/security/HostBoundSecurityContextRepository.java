package mx.quest.runway.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;
import java.util.function.Predicate;
import org.springframework.security.core.context.DeferredSecurityContext;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpRequestResponseHolder;
import org.springframework.security.web.context.SecurityContextRepository;

/**
 * A realm's {@link SecurityContextRepository} that honours a sign-in only on a host where the realm's console answers.
 *
 * <h2>Why</h2>
 * A console can be taken off a host while someone is signed in there: the operator gives a site a console address of its
 * own, or script hosts to the default site. The session cookie stays in the browser, and refusing the console's pages
 * does not reach everything a sign-in opens on that host: a plugin's route is told who is asking, and {@code /actuator}
 * accepts an operator's session. A script on the public page, which is why the console was moved, could go on using
 * both. So on such a host nobody is signed in.
 *
 * <p>The sign-in is ignored, not removed. With a session cookie shared across names
 * ({@code server.servlet.session.cookie.domain}) the session is the console's own, and removing it would sign a manager
 * out of the console each time they looked at a public page.
 */
final class HostBoundSecurityContextRepository implements SecurityContextRepository {

    private final SecurityContextRepository delegate;
    private final Predicate<HttpServletRequest> consoleHere;

    /**
     * @param delegate    the realm's own repository
     * @param consoleHere whether the realm's console answers on the request's host
     */
    HostBoundSecurityContextRepository(SecurityContextRepository delegate, Predicate<HttpServletRequest> consoleHere) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.consoleHere = Objects.requireNonNull(consoleHere, "consoleHere");
    }

    @Override
    @SuppressWarnings("deprecation")
    public SecurityContext loadContext(HttpRequestResponseHolder holder) {
        return consoleHere.test(holder.getRequest()) ? delegate.loadContext(holder) : nobody();
    }

    @Override
    public DeferredSecurityContext loadDeferredContext(HttpServletRequest request) {
        if (consoleHere.test(request)) {
            return delegate.loadDeferredContext(request);
        }
        SecurityContext nobody = nobody();
        return new DeferredSecurityContext() {
            @Override
            public SecurityContext get() {
                return nobody;
            }

            @Override
            public boolean isGenerated() {
                return true;
            }
        };
    }

    private static SecurityContext nobody() {
        return SecurityContextHolder.getContextHolderStrategy().createEmptyContext();
    }

    @Override
    public void saveContext(SecurityContext context, HttpServletRequest request, HttpServletResponse response) {
        delegate.saveContext(context, request, response);
    }

    @Override
    public boolean containsContext(HttpServletRequest request) {
        return consoleHere.test(request) && delegate.containsContext(request);
    }
}
