package mx.quest.runway.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import org.junit.jupiter.api.Test;

class PendingSignInTest {

    @Test
    void itLastsFiveMinutesOrTwentyWhileSettingUpAlsoWhenAnotherNodesClockIsALittleAhead() {
        long at = 1_800_000_000_000L;
        PendingSignIn asked = new PendingSignIn("ana", "hash", at, 0, null, null);
        PendingSignIn settingUp = new PendingSignIn("ana", "hash", at, 0, "ENC(x)", null);
        assertThat(asked.aliveAt(at + 4 * 60_000)).isTrue();
        assertThat(asked.aliveAt(at + 5 * 60_000)).isFalse();
        assertThat(settingUp.aliveAt(at + 19 * 60_000)).isTrue();
        assertThat(settingUp.aliveAt(at + 20 * 60_000)).isFalse();
        assertThat(asked.aliveAt(at - 500)).isTrue();
        assertThat(asked.aliveAt(at - 120_000)).isFalse();
        assertThat(asked.toString()).doesNotContain("hash");
    }

    /** On a cluster the session travels between the nodes. */
    @Test
    void itSurvivesTheSessionsSerialization() throws Exception {
        PendingSignIn pending = new PendingSignIn("ana", "hash", 7, 2, "ENC(x)", new SsoSession("idp", "link", 9));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(pending);
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            assertThat(in.readObject()).isEqualTo(pending);
        }
    }
}
