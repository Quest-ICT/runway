package mx.quest.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import mx.quest.demo.DemoMemberStore.Answer;
import mx.quest.runway.spi.testkit.FakeCodes;
import mx.quest.runway.spi.testkit.TempDirSiteFiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What {@code OneTimeCodes} leaves to the plugin: once per code, a limit, activation, recovery codes. */
class DemoMemberStoreTest {

    @TempDir
    Path sites;
    private final FakeCodes codes = new FakeCodes();
    private DemoMemberStore store;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(sites.resolve("acme"));
        store = new DemoMemberStore(new TempDirSiteFiles(sites, "runway-demo"), codes);
    }

    private Answer check(String code) {
        return store.check("acme", code).answer();
    }

    @Test
    void theFirstCodeActivatesAndHandsOutRecoveryCodesOnce() {
        assertEquals(Answer.NO_MEMBER, check(FakeCodes.RIGHT));
        store.start("acme", "Acme");
        assertTrue(store.setup("acme", "Acme").isPresent());
        var first = store.check("acme", FakeCodes.RIGHT);
        assertEquals(Answer.ACCEPTED, first.answer());
        assertEquals(10, first.recoveryCodes().size());
        assertTrue(store.setup("acme", "Acme").isEmpty(), "the QR code is not shown again");
        assertEquals(Answer.WRONG, check(FakeCodes.RIGHT), "a code works once");
        codes.nextStep();
        var second = store.check("acme", FakeCodes.RIGHT);
        assertEquals(Answer.ACCEPTED, second.answer());
        assertTrue(second.recoveryCodes().isEmpty());
        assertEquals(Answer.RECOVERY_USED, check(first.recoveryCodes().get(0)));
        assertEquals(Answer.WRONG, check(first.recoveryCodes().get(0)));
    }

    @Test
    void fiveWrongCodesRefuseARightOneButNotARecoveryCode() {
        store.start("acme", "Acme");
        String recovery = store.check("acme", FakeCodes.RIGHT).recoveryCodes().get(3);
        codes.nextStep();
        for (int i = 0; i < DemoMemberStore.MAX_WRONG; i++) {
            assertEquals(Answer.WRONG, check("000000"));
        }
        assertEquals(Answer.REFUSED, check(FakeCodes.RIGHT));
        assertEquals(Answer.RECOVERY_USED, check(recovery));
        assertEquals(Answer.ACCEPTED, check(FakeCodes.RIGHT));
    }

    @Test
    void aSecretOfAnotherServerIsNotAWrongCodeAndADamagedFileIsNotNoMember() throws IOException {
        Path file = sites.resolve("acme/plugins/runway-demo").resolve(DemoMemberStore.FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "sealedSecret: \"other\"\nactive: true\nlastStep: 1\nwrong: 0\nrecovery: []\n");
        for (int i = 0; i < 9; i++) {
            assertEquals(Answer.UNREADABLE, check("000000"));
        }
        assertEquals(0, store.member("acme").orElseThrow().wrong());
        Files.writeString(file, "sealedSecret: [");
        assertThrows(UncheckedIOException.class, () -> check(FakeCodes.RIGHT));
        store.remove("acme");
        assertFalse(Files.exists(file));
    }
}
