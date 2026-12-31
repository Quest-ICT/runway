package mx.quest.runway.twofactor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import mx.quest.runway.crypto.AesGcmSecretCipher;
import mx.quest.runway.security.RunwaySecurityProperties;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.twofactor.TwoFactorService.Outcome;
import mx.quest.runway.twofactor.TwoFactorService.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The rules of a second factor against a real store: used once, limited, fail-closed, and apart per account. */
class TwoFactorServiceTest {

    private static final AccountRef ANA = AccountRef.platform("ana");

    @TempDir
    Path root;
    private final MovableClock clock = new MovableClock();
    private TwoFactorStore store;
    private TwoFactorService service;

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(root);
        store = new TwoFactorStore(StorageLayout.from(props), new YamlStore());
        service = service("a long platform key for the tests");
    }

    private TwoFactorService service(String key) {
        RunwaySecurityProperties security = new RunwaySecurityProperties();
        security.setSecretKey(key);
        return new TwoFactorService(store, new AesGcmSecretCipher(security), ClusterGuard.singleNode(), clock);
    }

    private String secret;

    private List<String> enrol(AccountRef account) {
        secret = service.begin("Runway", account.principalId()).secret();
        List<String> codes = service.enable(account, secret, code(0)).orElseThrow();
        clock.forward(Duration.ofSeconds(30)); // the enrolment used its code up
        return codes;
    }

    private String code(int offset) {
        return Totp.code(secret, Totp.stepAt(clock.millis()) + offset);
    }

    private String wrongCode() {
        String wrong = "000000";
        while (List.of(code(-1), code(0), code(1)).contains(wrong)) {
            wrong = "%06d".formatted(Integer.parseInt(wrong) + 1);
        }
        return wrong;
    }

    @Test
    void aWrongFirstCodeStoresNothing() {
        secret = service.begin("Runway", "ana").secret();
        assertThat(service.enable(ANA, secret, wrongCode())).isEmpty();
        assertThat(service.status(ANA)).isEmpty();
        assertThat(service.verify(ANA, code(0)).result()).isEqualTo(Result.NOT_ENROLLED);
        assertThat(root.resolve(TwoFactorStore.FILE)).doesNotExist();
    }

    @Test
    void theFileHoldsNeitherTheSecretNorARecoveryCode() throws Exception {
        List<String> codes = enrol(ANA);
        String file = Files.readString(root.resolve(TwoFactorStore.FILE));
        assertThat(file).contains("ENC(").doesNotContain(secret);
        assertThat(codes).noneMatch(file::contains).noneMatch(c -> file.contains(c.replace("-", "")));
        assertThat(store.find(ANA).orElseThrow().toString()).doesNotContain("ENC(");
    }

    @Test
    void aCodeIsAcceptedOnceAndTheEnrolmentCodeNotAgain() {
        secret = service.begin("Runway", "ana").secret();
        String first = code(0);
        service.enable(ANA, secret, first).orElseThrow();
        assertThat(service.verify(ANA, first).result()).isEqualTo(Result.WRONG);
        clock.forward(Duration.ofSeconds(30));
        String next = code(0);
        assertThat(service.verify(ANA, next).result()).isEqualTo(Result.ACCEPTED);
        assertThat(service.verify(ANA, next).result()).isEqualTo(Result.WRONG);
    }

    @Test
    void ofOneCodeSentManyTimesAtOnceOneIsAccepted() throws Exception {
        enrol(ANA);
        String code = code(0);
        try (var pool = Executors.newFixedThreadPool(8)) {
            Callable<Outcome> send = () -> service.verify(ANA, code);
            long accepted = 0;
            for (var answer : pool.invokeAll(java.util.Collections.nCopies(8, send))) {
                accepted += answer.get().result() == Result.ACCEPTED ? 1 : 0;
            }
            assertThat(accepted).isEqualTo(1);
        }
    }

    @Test
    void aClaimLostToAnotherNodeRefusesTheCode() {
        enrol(ANA);
        RunwaySecurityProperties security = new RunwaySecurityProperties();
        security.setSecretKey("a long platform key for the tests");
        TwoFactorService late = new TwoFactorService(store, new AesGcmSecretCipher(security), new ClusterGuard() {
            @Override
            public Held hold(String name) {
                return () -> { };
            }

            @Override
            public boolean claim(String key) {
                return false;
            }
        }, clock);
        assertThat(late.verify(ANA, code(0)).result()).isEqualTo(Result.WRONG);
    }

    @Test
    void aRecoveryCodeWorksOnce() {
        List<String> codes = enrol(ANA);
        assertThat(service.verify(ANA, codes.get(3).toLowerCase())).isEqualTo(new Outcome(Result.RECOVERY_USED, false, false, 9));
        assertThat(service.verify(ANA, codes.get(3)).result()).isEqualTo(Result.WRONG);
        List<String> fresh = service.newRecoveryCodes(ANA).orElseThrow();
        assertThat(service.verify(ANA, codes.get(4)).result()).isEqualTo(Result.WRONG);
        assertThat(service.verify(ANA, fresh.get(4)).result()).isEqualTo(Result.RECOVERY_USED);
    }

    @Test
    void tenWrongCodesRefuseEvenARightOneForAWhileButNotARecoveryCode() {
        List<String> codes = enrol(ANA);
        for (int i = 1; i <= 10; i++) {
            Outcome outcome = service.verify(ANA, wrongCode());
            assertThat(outcome.result()).isEqualTo(Result.WRONG);
            assertThat(outcome.refusalBegan()).isEqualTo(i == 10);
        }
        assertThat(service.verify(ANA, code(0)).result()).isEqualTo(Result.REFUSED);
        clock.forward(Duration.ofMinutes(16));
        assertThat(service.verify(ANA, code(0)).result()).isEqualTo(Result.ACCEPTED);
        for (int i = 1; i <= 10; i++) {
            service.verify(ANA, wrongCode());
        }
        assertThat(service.verify(ANA, codes.get(0)).result()).isEqualTo(Result.RECOVERY_USED);
        clock.forward(Duration.ofSeconds(30));
        assertThat(service.verify(ANA, code(0)).result()).as("the owner is in: codes work again").isEqualTo(Result.ACCEPTED);
    }

    @Test
    void refusalsDoubleUpToADay() {
        assertThat(TwoFactorService.refusal(1)).isEqualTo(Duration.ofMinutes(15));
        assertThat(TwoFactorService.refusal(2)).isEqualTo(Duration.ofMinutes(30));
        assertThat(TwoFactorService.refusal(7)).isEqualTo(Duration.ofHours(16));
        assertThat(TwoFactorService.refusal(8)).isEqualTo(Duration.ofHours(24));
        assertThat(TwoFactorService.refusal(1_000_000)).isEqualTo(Duration.ofHours(24));
    }

    @Test
    void whatIsNotACodeIsNotCountedAsAGuess() {
        enrol(ANA);
        for (int i = 0; i < 30; i++) {
            assertThat(service.verify(ANA, "hello").result()).isEqualTo(Result.WRONG);
        }
        assertThat(service.verify(ANA, code(0)).result()).isEqualTo(Result.ACCEPTED);
    }

    @Test
    void withAnotherPlatformKeyCodesAreRefusedAndRecoveryCodesWork() {
        List<String> codes = enrol(ANA);
        for (String key : new String[] {"another key", null}) {
            TwoFactorService other = service(key);
            assertThat(other.status(ANA)).as("still on").isPresent();
            assertThat(other.verify(ANA, code(0)).result()).isEqualTo(Result.UNREADABLE);
        }
        assertThat(service("another key").verify(ANA, codes.get(0)).result()).isEqualTo(Result.RECOVERY_USED);
        assertThat(service(null).available()).isFalse();
    }

    /** As someone may leave it after editing by hand. A file that is not there at all is the only "nobody has one". */
    @ParameterizedTest
    @ValueSource(strings = {"accounts: [{", "", "# nothing", "---\n", "--- null\n", "accounts:\n", "{}\n", "acounts: []\n",
            "accounts:\n- principalId: \"ana\"\n  secret: \"x\"\n", "accounts:\n-\n"})
    void aDamagedFileIsAnErrorAndNeverNoSecondFactor(String content) throws Exception {
        enrol(ANA);
        assertThat(service.enrolmentId(ANA)).isNotEmpty();
        Files.writeString(root.resolve(TwoFactorStore.FILE), content);
        assertThatThrownBy(() -> service.status(ANA)).isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> service.enrolmentId(ANA)).isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> service.verify(ANA, code(0))).isInstanceOf(UncheckedIOException.class);
        assertThatThrownBy(() -> service.remove(ANA)).isInstanceOf(UncheckedIOException.class);
        assertThat(root.resolve(TwoFactorStore.FILE)).hasContent(content);
    }

    @Test
    void theLastRemovalLeavesAReadableFile() {
        enrol(ANA);
        service.remove(ANA);
        assertThat(service.status(ANA)).isEmpty();
        assertThat(service.enrolmentId(ANA)).isEmpty();
    }

    @Test
    void aSecretMovedToAnotherAccountIsRefused() {
        enrol(ANA);
        Enrolment anas = store.find(ANA).orElseThrow();
        AccountRef ben = AccountRef.platform("ben");
        store.update(ben, none -> new Enrolment("ben", "x", anas.secret(), List.of(), 1, 0, 0, 0, List.of()));
        assertThat(service.verify(ben, code(0)).result()).isEqualTo(Result.UNREADABLE);
        assertThat(service.verify(ANA, code(0)).result()).isEqualTo(Result.ACCEPTED);
    }

    @Test
    void aRightCodeUsedTwiceIsRefusedButIsNoGuess() {
        enrol(ANA);
        String code = code(0);
        service.verify(ANA, code);
        for (int i = 0; i < 30; i++) {
            assertThat(service.verify(ANA, code)).isEqualTo(new Outcome(Result.WRONG, false, false, 10));
        }
        assertThat(service.verify(ANA, wrongCode()).counted()).isTrue();
        clock.forward(Duration.ofSeconds(30));
        assertThat(service.verify(ANA, code(0)).result()).isEqualTo(Result.ACCEPTED);
    }

    @Test
    void anotherPhoneTakesOverWithItsFirstCode() {
        List<String> oldCodes = enrol(ANA);
        String oldSecret = secret;
        String token = service.remember(ANA, "app", "hash").orElseThrow();
        String oldId = service.enrolmentId(ANA);
        String next = service.begin("Runway", "ana").secret();
        assertThat(service.replace(ANA, next, wrongCode())).isEmpty();
        assertThat(service.verify(ANA, code(0)).result()).as("the old phone works until then").isEqualTo(Result.ACCEPTED);
        secret = next;
        List<String> codes = service.replace(ANA, next, code(0)).orElseThrow();
        assertThat(service.enrolmentId(ANA)).isNotEqualTo(oldId);
        clock.forward(Duration.ofSeconds(60));
        assertThat(service.verify(ANA, Totp.code(oldSecret, Totp.stepAt(clock.millis()))).result()).isEqualTo(Result.WRONG);
        assertThat(service.verify(ANA, oldCodes.get(0)).result()).isEqualTo(Result.WRONG);
        assertThat(service.remembered(ANA, "app", "hash", token, 30)).isFalse();
        assertThat(service.verify(ANA, codes.get(0)).result()).isEqualTo(Result.RECOVERY_USED);
        assertThatThrownBy(() -> service.replace(AccountRef.platform("ben"), next, code(0)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aBrowserIsRememberedForTheDaysSetNowAndTheOldestGoesFirst() {
        enrol(ANA);
        String first = service.remember(ANA, "app", "hash").orElseThrow();
        assertThat(service.remembered(ANA, "app", "hash", first, 30)).isTrue();
        assertThat(service.remembered(ANA, "site_acme", "hash", first, 30)).as("another console").isFalse();
        assertThat(service.remembered(ANA, "app", "new hash", first, 30)).as("a new password").isFalse();
        clock.forward(Duration.ofDays(8));
        assertThat(service.remembered(ANA, "app", "hash", first, 7)).isFalse();
        assertThat(service.remembered(ANA, "app", "hash", first, 9)).isTrue();
        clock.forward(Duration.ofDays(-9));
        assertThat(service.remembered(ANA, "app", "hash", first, 30)).as("a clock set back").isFalse();
        clock.forward(Duration.ofDays(9));
        String last = null;
        for (int i = 0; i < 20; i++) {
            last = service.remember(ANA, "app", "hash").orElseThrow();
        }
        assertThat(service.remembered(ANA, "app", "hash", first, 30)).as("the 21st pushed it out").isFalse();
        assertThat(service.remembered(ANA, "app", "hash", last, 30)).isTrue();
        service.forgetBrowsers(ANA);
        assertThat(service.remembered(ANA, "app", "hash", last, 30)).isFalse();
    }

    @Test
    void theSameIdOnASiteIsAnotherAccountAndADeletedSiteStaysDeleted() throws Exception {
        Files.createDirectories(root.resolve("sites/acme"));
        AccountRef onAcme = AccountRef.siteUser("acme", "ana");
        enrol(onAcme);
        assertThat(service.status(onAcme)).isPresent();
        assertThat(service.status(ANA)).isEmpty();
        assertThat(service.status(AccountRef.siteUser("other", "ana"))).isEmpty();
        assertThatThrownBy(() -> service.enable(AccountRef.siteUser("gone", "ana"), secret, code(0)))
                .hasMessageContaining("gone");
        assertThat(root.resolve("sites/gone")).doesNotExist();
    }

    @Test
    void settingItUpTwiceIsRefusedAndRemovingItGivesANewEnrolment() {
        enrol(ANA);
        String first = service.status(ANA).orElseThrow().enrolmentId();
        assertThatThrownBy(() -> service.enable(ANA, secret, code(0))).isInstanceOf(IllegalStateException.class);
        assertThat(service.remove(ANA)).isTrue();
        assertThat(service.remove(ANA)).isFalse();
        enrol(ANA);
        assertThat(service.status(ANA).orElseThrow().enrolmentId()).isNotEqualTo(first);
    }

    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-12-31T18:00:00Z");

        void forward(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
