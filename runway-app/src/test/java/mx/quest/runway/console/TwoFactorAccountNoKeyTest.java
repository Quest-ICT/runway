package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.List;
import java.util.Set;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SecondFactorConfirmation;
import mx.quest.runway.security.SignInNotices;
import mx.quest.runway.security.User;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.support.RedirectAttributesModelMap;

/** While the server has no secret key people live on their recovery codes: nothing on Account may use those up in vain. */
class TwoFactorAccountNoKeyTest {

    @Test
    void newCodesAndAnotherPhoneAreRefusedBeforeAnythingIsUsedUp() {
        TwoFactorService twoFactor = mock(TwoFactorService.class); // available() is false
        SecondFactorConfirmation confirmation = mock(SecondFactorConfirmation.class);
        TwoFactorAccount account = new TwoFactorAccount(twoFactor, confirmation, mock(SignInSettingsStore.class),
                mock(SignInNotices.class), mock(SiteResolver.class), new StaticMessageSource());
        RunwayUserDetails person = new RunwayUserDetails(new User("ana", "ana", "x", "", "", true, false,
                Realm.APPLICATION, Set.of(Roles.SYSTEM_ADMIN), List.of()), "enrolment");
        for (int change = 0; change < 3; change++) {
            RedirectAttributesModelMap redirect = new RedirectAttributesModelMap();
            switch (change) {
                case 0 -> account.newCodes(person, "AAAA-BBBB-CCCC-DDDD", new MockHttpServletRequest(), redirect);
                case 1 -> account.move(person, "AAAA-BBBB-CCCC-DDDD", new MockHttpServletRequest(), redirect);
                default -> account.start(person, new MockHttpServletRequest(), redirect);
            }
            assertThat(redirect.getFlashAttributes().get("error")).isEqualTo("op.twoFactor.noKey");
        }
        verifyNoInteractions(confirmation);
        verify(twoFactor, never()).newRecoveryCodes(any());
    }
}
