package mx.quest.runway.spi.testkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import mx.quest.runway.spi.service.SecondFactor.Result;
import org.junit.jupiter.api.Test;

class FakeCodesTest {

    @Test
    void theSignedInPersonConfirmsWithTheRightCode() {
        FakeCodes codes = new FakeCodes();
        assertEquals(Result.NOT_ACTIVE, codes.confirm(FakeCodes.RIGHT));
        codes.activated();
        assertEquals(Result.OK, codes.confirm(FakeCodes.RIGHT));
        assertEquals(Result.WRONG, codes.confirm(FakeCodes.RIGHT), "used");
        assertEquals(Result.OK, codes.nextStep().confirm(FakeCodes.RIGHT));
        assertEquals(Result.WRONG, codes.confirm("000000"));
        assertEquals(Result.WRONG, codes.confirm(null));
        assertEquals(Result.REFUSED, codes.refusing().confirm(FakeCodes.RIGHT));
    }

    @Test
    void aPluginsCodeWorksOncePerStep() {
        FakeCodes codes = new FakeCodes();
        String sealed = codes.begin("Acme", "ana").sealedSecret();
        long step = codes.verify(sealed, FakeCodes.RIGHT, 0).orElseThrow();
        assertTrue(codes.verify(sealed, FakeCodes.RIGHT, step).isEmpty());
        assertTrue(codes.nextStep().verify(sealed, FakeCodes.RIGHT, step).isPresent());
        assertTrue(codes.verify("something else", FakeCodes.RIGHT, 0).isEmpty());
        assertEquals(codes.recoveryHash("aaaa bbbb cccc ddda"), codes.recoveryHash(codes.newRecoveryCodes().get(0)));
    }

    @Test
    void spacesInACodeAreIgnored() {
        FakeCodes codes = new FakeCodes().activated();
        assertEquals(Result.OK, codes.confirm(" 123 456 "));
        assertTrue(codes.verify(codes.begin("Acme", "ana").sealedSecret(), "123 456", 0).isPresent());
    }

    @Test
    void aServerWithoutAKeySealsAndReadsNothing() {
        FakeCodes codes = new FakeCodes();
        String sealed = codes.begin("Acme", "ana").sealedSecret();
        assertTrue(codes.available() && codes.readable(sealed));
        codes.unavailable();
        assertFalse(codes.available() || codes.readable(sealed));
        assertThrows(IllegalStateException.class, () -> codes.begin("Acme", "ana"));
        assertThrows(IllegalStateException.class, () -> codes.again(sealed, "Acme", "ana"));
        assertTrue(codes.verify(sealed, FakeCodes.RIGHT, 0).isEmpty());
    }

    @Test
    void namesMustBeThereAndFitInAQrCode() {
        FakeCodes codes = new FakeCodes();
        assertThrows(NullPointerException.class, () -> codes.begin(null, "ana"));
        assertThrows(NullPointerException.class, () -> codes.begin("Acme", null));
        assertThrows(IllegalArgumentException.class, () -> codes.begin("Acme", "a".repeat(2300)));
        assertTrue(codes.begin("Acme: north", "ana").setupUri().startsWith("otpauth://totp/Acme%20%20north:ana?secret="));
    }
}
