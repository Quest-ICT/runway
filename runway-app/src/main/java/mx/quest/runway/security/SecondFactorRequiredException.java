package mx.quest.runway.security;

import org.springframework.security.authentication.AccountStatusException;

/**
 * The password was right and the sign-in is not complete: a code is still needed. Raised instead of returning an
 * authentication, so that nothing in Spring Security takes the person for signed in: no context is saved, and no success
 * is published, which would clear the address's failed attempts. It publishes no failure either, since no event is mapped
 * to this class.
 *
 * <p>An {@link AccountStatusException} because the provider manager passes that kind on at once; any other kind it would
 * remember while it asks further providers.
 */
final class SecondFactorRequiredException extends AccountStatusException {

    private static final long serialVersionUID = 1L;

    private final transient User user;

    SecondFactorRequiredException(User user) {
        super("a second factor is required");
        this.user = user;
    }

    User user() {
        return user;
    }
}
