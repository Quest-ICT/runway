package mx.quest.protection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import mx.quest.runway.crypto.SecretCipher;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Two partial changes of protection made at the same moment both apply: the second is merged into the settings the
 * first saved, never into the settings both started from.
 *
 * <p>The first change is stopped at its write until the second either waits for the store's lock, as it should, or
 * has been handed its base, which means there was no lock to wait for. In that case the first writes only after the
 * second is done, so its save undoes the second's and the test fails. Nothing depends on how fast a thread runs.
 */
class ProtectionConcurrentChangeTest {

    private static ProtectionSettings with(ProtectionSettings s, boolean honeypot, int maxAttempts, String siteKey) {
        return new ProtectionSettings(honeypot, maxAttempts, s.windowSeconds(), s.lockoutSeconds(),
                new ProtectionSettings.Captcha(s.captcha().enabled(), s.captcha().provider(), siteKey,
                        s.captcha().secretKey(), s.captcha().scoreThreshold()));
    }

    @Test
    void twoPlatformChangesAtTheSameMomentBothApply(@TempDir Path root) throws Exception {
        Fixture fixture = new Fixture(root);
        fixture.race(fixture.store::updateApp,
                s -> with(s, s.honeypotEnabled(), 8, s.captcha().siteKey()),
                s -> with(s, false, s.maxAttempts(), s.captcha().siteKey()));
        for (ProtectionConfigStore store : new ProtectionConfigStore[] {fixture.store, fixture.reopened()}) {
            assertThat(store.appSettings().maxAttempts()).as("the first change").isEqualTo(8);
            assertThat(store.appSettings().honeypotEnabled()).as("the second change").isFalse();
        }
    }

    @Test
    void twoSiteChangesAtTheSameMomentBothApply(@TempDir Path root) throws Exception {
        Fixture fixture = new Fixture(root);
        fixture.race(change -> fixture.store.updatePerSite("acme", change),
                s -> with(s, s.honeypotEnabled(), s.maxAttempts(), "the-site-key"),
                s -> with(s, false, s.maxAttempts(), s.captcha().siteKey()));
        ProtectionSettings saved = fixture.reopened().perSiteSettings("acme");
        assertThat(saved.captcha().siteKey()).as("the first change").isEqualTo("the-site-key");
        assertThat(saved.honeypotEnabled()).as("the second change").isFalse();
    }

    private interface Update {
        void apply(UnaryOperator<ProtectionSettings> change) throws IOException;
    }

    /** A real store over a YAML store whose first write waits for the second change to show where it stands. */
    private static final class Fixture {

        private final StorageLayout layout;
        private final ProtectionConfigStore store;
        private final CountDownLatch firstWriting = new CountDownLatch(1);
        private final CountDownLatch secondHasItsBase = new CountDownLatch(1);
        private final CountDownLatch secondDone = new CountDownLatch(1);
        private volatile Thread second;

        Fixture(Path root) throws Exception {
            StorageProperties props = new StorageProperties();
            props.setExternal(root.resolve("external"));
            props.setSites(root.resolve("external").resolve("sites"));
            layout = StorageLayout.from(props);
            YamlStore yaml = spy(new YamlStore());
            AtomicBoolean first = new AtomicBoolean(true);
            doAnswer(call -> {
                if (first.compareAndSet(true, false)) {
                    firstWriting.countDown();
                    awaitTheSecond();
                }
                return call.callRealMethod();
            }).when(yaml).write(any(), any());
            store = new ProtectionConfigStore(new ProtectionProperties(), layout, yaml, noCipher());
        }

        private void awaitTheSecond() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < deadline) {
                Thread thread = second;
                boolean stopped = thread != null && stoppedInTheStore(thread);
                if (secondHasItsBase.getCount() == 0) {
                    assertThat(secondDone.await(30, TimeUnit.SECONDS)).as("the second change finished").isTrue();
                    return;
                }
                if (stopped) {
                    return; // at the lock: it has no base yet and is going nowhere
                }
                Thread.onSpinWait();
            }
            throw new AssertionError("the second change neither waited nor went on");
        }

        private static boolean stoppedInTheStore(Thread thread) {
            Thread.State state = thread.getState();
            if (state != Thread.State.BLOCKED && state != Thread.State.WAITING) {
                return false;
            }
            for (StackTraceElement frame : thread.getStackTrace()) {
                if (frame.getClassName().equals(ProtectionConfigStore.class.getName())) {
                    return true;
                }
            }
            return false;
        }

        /** Runs {@code first} until it writes, then {@code second}, and waits for both. */
        void race(Update update, UnaryOperator<ProtectionSettings> firstChange,
                  UnaryOperator<ProtectionSettings> secondChange) throws Exception {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread a = new Thread(() -> run(update, firstChange, failure));
            a.start();
            assertThat(firstWriting.await(30, TimeUnit.SECONDS)).as("the first change reached its write").isTrue();
            second = new Thread(() -> {
                run(update, base -> {
                    secondHasItsBase.countDown();
                    return secondChange.apply(base);
                }, failure);
                secondDone.countDown();
            });
            second.start();
            a.join(60_000);
            second.join(60_000);
            assertThat(failure.get()).isNull();
        }

        private static void run(Update update, UnaryOperator<ProtectionSettings> change,
                                AtomicReference<Throwable> failure) {
            try {
                update.apply(change);
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        }

        /** A second store over the same files, as after a restart. */
        ProtectionConfigStore reopened() {
            return new ProtectionConfigStore(new ProtectionProperties(), layout, new YamlStore(), noCipher());
        }
    }

    private static SecretCipher noCipher() {
        return new SecretCipher() {
            @Override public boolean isAvailable() { return false; }
            @Override public String encrypt(String plaintext) { throw new IllegalStateException("no key"); }
            @Override public String decrypt(String value) { return value; }
            @Override public boolean isEncrypted(String value) { return false; }
        };
    }
}
