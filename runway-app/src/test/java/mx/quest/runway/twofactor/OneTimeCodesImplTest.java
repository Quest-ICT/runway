package mx.quest.runway.twofactor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import mx.quest.runway.crypto.AesGcmSecretCipher;
import mx.quest.runway.security.RunwaySecurityProperties;
import mx.quest.runway.spi.model.CodeSetup;
import org.junit.jupiter.api.Test;

/** A plugin's codes: right once, sealed for that plugin and this server only. */
class OneTimeCodesImplTest {

    private static final Instant NOW = Instant.parse("2026-12-31T18:00:00Z");
    private static final long STEP = Totp.stepAt(NOW.toEpochMilli());

    private static AesGcmSecretCipher cipher(String key) {
        RunwaySecurityProperties security = new RunwaySecurityProperties();
        security.setSecretKey(key);
        return new AesGcmSecretCipher(security);
    }

    private static OneTimeCodesImpl of(String plugin, String key) {
        return new OneTimeCodesImpl(plugin, cipher(key), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void aCodeIsAcceptedOnceAndTheSetupHidesItsSecret() {
        OneTimeCodesImpl codes = of("members", "key one");
        CodeSetup setup = codes.begin("Acme", "ana");
        String code = Totp.code(setup.secret(), STEP);
        assertThat(codes.verify(setup.sealedSecret(), code, 0)).hasValue(STEP);
        assertThat(codes.verify(setup.sealedSecret(), code, STEP)).isEmpty();
        assertThat(codes.verify(setup.sealedSecret(), null, 0)).isEmpty();
        assertThat(setup.sealedSecret()).startsWith("ENC(").doesNotContain(setup.secret());
        assertThat(setup.toString()).doesNotContain(setup.secret()).doesNotContain("ENC(");
        assertThat(codes.again(setup.sealedSecret(), "Acme", "ana")).isEqualTo(setup);
        assertThat(codes.readable(setup.sealedSecret())).isTrue();
    }

    @Test
    void nobodyElseCanUseASealedSecret() {
        CodeSetup setup = of("members", "key one").begin("Acme", "ana");
        String code = Totp.code(setup.secret(), STEP);
        for (OneTimeCodesImpl other : new OneTimeCodesImpl[] {of("member", "key one"), of("members", "key two"),
                of("members", null)}) {
            assertThat(other.verify(setup.sealedSecret(), code, 0)).isEmpty();
            assertThat(other.readable(setup.sealedSecret())).isFalse();
            assertThatThrownBy(() -> other.again(setup.sealedSecret(), "Acme", "ana"))
                    .isInstanceOf(IllegalStateException.class);
        }
        String platforms = cipher("key one").encrypt(setup.secret());
        assertThat(of("members", "key one").verify(platforms, code, 0)).as("a console account's secret").isEmpty();
        assertThat(of("members", "key one").verify(setup.secret(), code, 0)).as("a secret in clear").isEmpty();
        assertThat(of("members", null).available()).isFalse();
    }

    @Test
    void aRecoveryCodeIsFoundByItsHash() {
        OneTimeCodesImpl codes = of("members", "key one");
        String code = codes.newRecoveryCodes().get(0);
        assertThat(codes.recoveryHash(code.toLowerCase())).isEqualTo(codes.recoveryHash(code)).isPresent();
        assertThat(codes.recoveryHash("123456")).isEmpty();
    }
}
