package mx.quest.runway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.spi.service.SecondFactor.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** What a plugin is told: only about the person signed in to this request, and never "yes" when it cannot be known. */
class SecondFactorSpiTest {

    private final SecondFactorConfirmation confirmation = mock(SecondFactorConfirmation.class);
    private final SecondFactorSpi spi = new SecondFactorSpi(confirmation);
    private final RunwayUserDetails ana = new RunwayUserDetails(new User("ana", "ana", "x", "", "", true, false,
            Realm.TENANT, Set.of(Roles.ADMIN), List.of()));

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
    }

    private void signIn(Object principal) {
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
    }

    @Test
    void withNobodySignedInNothingIsConfirmed() {
        assertThat(spi.active()).isFalse();
        assertThat(spi.confirm("123456")).isEqualTo(Result.REFUSED);
        signIn("anonymousUser");
        assertThat(spi.active()).isFalse();
        assertThat(spi.confirm("123456")).isEqualTo(Result.REFUSED);
        verifyNoInteractions(confirmation);
    }

    @Test
    void theAnswerIsTheHosts() {
        signIn(ana);
        for (SecondFactorConfirmation.Answer answer : SecondFactorConfirmation.Answer.values()) {
            when(confirmation.confirm(eq(ana), eq("123456"), any())).thenReturn(answer);
            assertThat(spi.confirm("123456")).isEqualTo(switch (answer) {
                case OK -> Result.OK;
                case WRONG -> Result.WRONG;
                case NOT_ACTIVE -> Result.NOT_ACTIVE;
                case REFUSED, LOCKED, UNREADABLE -> Result.REFUSED;
            });
        }
    }

    @Test
    void whatCannotBeReadIsAskedForAndRefused() {
        signIn(ana);
        when(confirmation.active(ana)).thenThrow(new UncheckedIOException(new IOException("damaged")));
        when(confirmation.confirm(any(), any(), any())).thenThrow(new UncheckedIOException(new IOException("damaged")));
        assertThat(spi.active()).isTrue();
        assertThat(spi.confirm("123456")).isEqualTo(Result.REFUSED);
    }
}
