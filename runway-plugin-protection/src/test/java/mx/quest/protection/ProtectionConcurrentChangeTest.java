package mx.quest.protection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import mx.quest.runway.crypto.SecretCipher;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Two partial changes of protection made at the same moment both apply: the second is merged into the settings the
 * first saved, never into the settings both started from. The first change's write is held until the second has
 * had every chance to run, which is exactly when a read outside the store's lock loses an update.
 */
class ProtectionConcurrentChangeTest {

    private static final Caller OPERATOR = Caller.person(new RunwayUserDetails(new User("op1", "op", "", "Op", "",
            true, false, Realm.APPLICATION, Set.of(), List.of())), null);
    private static final Caller SITE_MANAGER = Caller.person(new RunwayUserDetails(new User("sm1", "sm", "", "Sm",
            "", true, false, Realm.TENANT, Set.of(), List.of())), "acme");

    private static ProtectionOperations.Change change(Patch<Boolean> honeypot, Patch<Integer> maxAttempts,
                                                      Patch<String> siteKey) {
        return new ProtectionOperations.Change(honeypot, maxAttempts, Patch.keep(), Patch.keep(), Patch.keep(),
                Patch.keep(), siteKey, Patch.keep(), Patch.keep());
    }

    @Test
    void twoPlatformChangesAtTheSameMomentBothApply(@TempDir Path root) throws Exception {
        Fixture fixture = new Fixture(root);
        fixture.race(() -> fixture.operations.updateApp(OPERATOR, change(Patch.keep(), Patch.of(8), Patch.keep()),
                        Mode.APPLY),
                () -> fixture.operations.updateApp(OPERATOR, change(Patch.of(false), Patch.keep(), Patch.keep()),
                        Mode.APPLY));
        ProtectionSettings live = fixture.store.appSettings();
        assertThat(live.maxAttempts()).as("the first change").isEqualTo(8);
        assertThat(live.honeypotEnabled()).as("the second change").isFalse();
        ProtectionSettings onDisk = fixture.reopened().appSettings();
        assertThat(onDisk.maxAttempts()).isEqualTo(8);
        assertThat(onDisk.honeypotEnabled()).isFalse();
    }

    @Test
    void twoSiteChangesAtTheSameMomentBothApply(@TempDir Path root) throws Exception {
        Fixture fixture = new Fixture(root);
        fixture.race(() -> fixture.operations.updateSite(SITE_MANAGER, "acme", change(Patch.keep(), Patch.keep(),
                        Patch.of("the-site-key")), Mode.APPLY),
                () -> fixture.operations.updateSite(SITE_MANAGER, "acme", change(Patch.of(false), Patch.keep(),
                        Patch.keep()), Mode.APPLY));
        ProtectionSettings saved = fixture.reopened().perSiteSettings("acme");
        assertThat(saved.captcha().siteKey()).as("the first change").isEqualTo("the-site-key");
        assertThat(saved.honeypotEnabled()).as("the second change").isFalse();
    }

    /** A real store over a YAML store whose first write waits for the second change (at most half a second). */
    private static final class Fixture {

        private final StorageLayout layout;
        private final ProtectionConfigStore store;
        private final ProtectionOperations operations;
        private final CountDownLatch firstWriting = new CountDownLatch(1);
        private final CountDownLatch secondDone = new CountDownLatch(1);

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
                    secondDone.await(500, TimeUnit.MILLISECONDS);
                }
                return call.callRealMethod();
            }).when(yaml).write(any(), any());
            store = new ProtectionConfigStore(new ProtectionProperties(), layout, yaml, noCipher());
            operations = new ProtectionOperations(mock(OperationGuard.class), store, mock(IpBlocklist.class),
                    mock(TokenBucketRateLimiter.class), mock(AppActivityLog.class), mock(SiteLogService.class));
        }

        /** Runs {@code first} until it writes, then {@code second}, and waits for both. */
        void race(Runnable first, Runnable second) throws Exception {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread a = new Thread(() -> run(first, failure));
            a.start();
            assertThat(firstWriting.await(10, TimeUnit.SECONDS)).as("the first change reached its write").isTrue();
            Thread b = new Thread(() -> {
                run(second, failure);
                secondDone.countDown();
            });
            b.start();
            a.join(10_000);
            b.join(10_000);
            assertThat(failure.get()).isNull();
        }

        private static void run(Runnable change, AtomicReference<Throwable> failure) {
            try {
                change.run();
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
