package mx.quest.runway.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import mx.quest.runway.spi.service.SecondFactor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** The host's {@link SecondFactor}: the person of the current request, through {@link SecondFactorConfirmation}. */
@Component
class SecondFactorSpi implements SecondFactor {

    private static final Logger log = LoggerFactory.getLogger(SecondFactorSpi.class);

    private final SecondFactorConfirmation confirmation;

    SecondFactorSpi(SecondFactorConfirmation confirmation) {
        this.confirmation = confirmation;
    }

    @Override
    public boolean active() {
        try {
            return person().map(confirmation::active).orElse(false);
        } catch (RuntimeException unreadable) {
            log.error("whether the signed-in person has a second factor cannot be read", unreadable);
            return true; // so that the screen asks, and confirm refuses
        }
    }

    @Override
    public Result confirm(String code) {
        Optional<RunwayUserDetails> person = person();
        if (person.isEmpty() || !(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes now)) {
            return Result.REFUSED;
        }
        HttpServletRequest request = now.getRequest();
        try {
            return switch (confirmation.confirm(person.get(), code, request)) {
                case OK -> Result.OK;
                case WRONG -> Result.WRONG;
                case REFUSED, LOCKED, UNREADABLE -> Result.REFUSED;
                case NOT_ACTIVE -> Result.NOT_ACTIVE;
            };
        } catch (RuntimeException unreadable) {
            log.error("a code could not be checked", unreadable);
            return Result.REFUSED;
        }
    }

    private static Optional<RunwayUserDetails> person() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof RunwayUserDetails person ? Optional.of(person) : Optional.empty();
    }
}
