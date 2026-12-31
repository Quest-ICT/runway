package mx.quest.runway.security;

import org.springframework.security.authentication.AccountStatusException;

/**
 * The password was right, but whether the account has a second factor cannot be read. The sign-in is refused: going on
 * would let a damaged file turn the second factor off.
 */
final class SecondFactorUnknownException extends AccountStatusException {

    private static final long serialVersionUID = 1L;

    SecondFactorUnknownException(Throwable cause) {
        super("the account's second factor cannot be read", cause);
    }
}
