package mx.quest.runway.spi.testkit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import mx.quest.runway.spi.model.ExternalIdentity;
import mx.quest.runway.spi.model.SignInResult;
import mx.quest.runway.spi.model.SignInResult.Outcome;
import mx.quest.runway.spi.model.SignInStart;
import org.junit.jupiter.api.Test;

class FakeSignInTest {

    private static final ExternalIdentity ANA = new ExternalIdentity("https://idp.test", "1", "Ana", "ana", "", false);
    private static final String BACK = "https://acme.test/back";

    private final FakeSignIn signIn = new FakeSignIn().offering("idp", "Example").offering("two", "Another").as(ANA);

    private static Map<String, List<String>> with(Map<String, List<String>> query, String name, String... values) {
        Map<String, List<String>> changed = new HashMap<>(query);
        changed.put(name, List.of(values));
        return changed;
    }

    @Test
    void onlyTheSameStartOnTheSameSiteIsAccepted() {
        SignInStart start = signIn.begin("acme", "idp", BACK);
        SignInStart other = signIn.begin("acme", "idp", BACK);
        assertEquals(SignInResult.of(ANA), signIn.finish("acme", start.sealedState(), FakeSignIn.answer(start)));
        assertEquals(Outcome.EXPIRED, signIn.finish("acme", other.sealedState(), FakeSignIn.answer(start)).outcome());
        assertEquals(Outcome.EXPIRED, signIn.finish("beta", start.sealedState(), FakeSignIn.answer(start)).outcome());
        assertEquals(Outcome.EXPIRED, signIn.finish("acme", null, FakeSignIn.answer(start)).outcome());
        assertEquals(Outcome.EXPIRED, signIn.finish("acme", start.sealedState(), null).outcome());
        assertThrows(IllegalStateException.class, () -> signIn.begin("acme", "nobody", BACK));
    }

    @Test
    void eachProviderHasAReturnAddressOfItsOwn() {
        SignInStart start = signIn.begin("acme", "idp", BACK);
        assertTrue(URLDecoder.decode(start.address(), StandardCharsets.UTF_8).contains(BACK + "?sso=idp"), start.address());
        Map<String, List<String>> answer = FakeSignIn.answer(start);
        assertEquals(List.of("idp"), answer.get("sso"));
        assertEquals(Outcome.EXPIRED, signIn.finish("acme", start.sealedState(), with(answer, "sso", "two")).outcome());
        assertEquals(Outcome.EXPIRED, signIn.finish("acme", start.sealedState(), with(answer, "sso")).outcome());
        assertEquals(Outcome.EXPIRED, signIn.finish("acme", start.sealedState(), with(answer, "sso", "idp", "idp")).outcome());
    }

    @Test
    void withoutOneCodeThePersonSaidNo() {
        SignInStart start = signIn.begin("acme", "idp", BACK);
        assertEquals(Outcome.DENIED, signIn.finish("acme", start.sealedState(), FakeSignIn.refusal(start)).outcome());
        assertEquals(Outcome.DENIED, signIn.finish("acme", start.sealedState(),
                with(FakeSignIn.answer(start), "code", "a", "b")).outcome());
    }

    @Test
    void theReturnAddressIsCheckedAsTheHostDoes() {
        for (String refused : new String[] {null, "", "/back", "ftp://acme.test/", "https://u@acme.test/", "https:///back",
                "https://acme.test/?x=1", "https://acme.test/#x", "https://acme.test/a b", "javascript:alert(1)"}) {
            assertThrows(IllegalArgumentException.class, () -> signIn.begin("acme", "idp", refused), refused);
        }
        assertDoesNotThrow(() -> signIn.begin("acme", "idp", "HTTPS://acme.test/back"));
        assertDoesNotThrow(() -> signIn.begin("acme", "idp", "https://elsewhere.test/back"), "the hosts are not known");
        signIn.onHosts("acme.test");
        assertDoesNotThrow(() -> signIn.begin("acme", "idp", "https://ACME.test:8443/back"));
        assertThrows(IllegalArgumentException.class, () -> signIn.begin("acme", "idp", "https://elsewhere.test/back"));
        signIn.onHosts();
        assertThrows(IllegalArgumentException.class, () -> signIn.begin("acme", "idp", BACK), "a site without hosts");
    }

    @Test
    void aProviderThatDoesNotAnswer() {
        SignInStart start = signIn.begin("acme", "idp", BACK);
        signIn.unreachable();
        assertEquals(2, signIn.providers("acme").size(), "still offered");
        assertThrows(IllegalStateException.class, () -> signIn.begin("acme", "idp", BACK));
        assertEquals(Outcome.UNAVAILABLE, signIn.finish("acme", start.sealedState(), FakeSignIn.answer(start)).outcome());
        signIn.failing(Outcome.FAILED);
        assertEquals(Outcome.FAILED, signIn.finish("acme", start.sealedState(), FakeSignIn.answer(start)).outcome());
        assertDoesNotThrow(() -> signIn.begin("acme", "idp", BACK));
    }

    /** A plugin that puts the state into a cookie or an address as it is must fail with the fake too. */
    @Test
    void theSealedStateMustBeEncodedLikeTheHosts() {
        String sealed = signIn.begin("acme", "idp", BACK).sealedState();
        assertTrue(sealed.matches("ENC\\([A-Za-z0-9+/]+=+\\)") && sealed.contains("+") && sealed.contains("/"), sealed);
        assertTrue(sealed.length() > 900 && sealed.length() < 1500, sealed.length() + " characters");
        assertNotEquals(sealed, URLDecoder.decode(sealed, StandardCharsets.UTF_8));
    }
}
