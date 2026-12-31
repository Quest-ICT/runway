package mx.quest.runway.security;

import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;

/** Sessions for tests of other packages, as a sign-in through a provider leaves them. */
public final class SsoTestSessions {

    private SsoTestSessions() {
    }

    /** {@code user} signed in to {@code siteId}'s console through {@code providerId}, by the link {@code linkId}. */
    public static MockHttpSession onSite(String siteId, User user, String providerId, String linkId) {
        RunwayUserDetails person = new RunwayUserDetails(user, "", new SsoSession(providerId, linkId,
                System.currentTimeMillis() + SsoSession.LONGEST.toMillis()));
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(TenantSecurityConfig.SITE_SECURITY_CONTEXT_KEY + "::" + siteId, new SecurityContextImpl(
                UsernamePasswordAuthenticationToken.authenticated(person, null, person.getAuthorities())));
        return session;
    }
}
