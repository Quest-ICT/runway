package mx.quest.protection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.AuthorizationService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.CidrSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * {@link ProtectionOperations}: what a change keeps and saves, the audit lines (none for a change that changes
 * nothing), the ranges of the lockout values, the safety rails on a block (malformed, catch-all alone or with the
 * blocks in force, wide ranges, the share of each family, the limits, own or allowlisted address), the site's lockout refusal, dry runs, the exact permission keys and realm of
 * every operation, and that every protection screen route has its admin API counterpart.
 *
 * <p>The guard is the real {@link OperationGuard}; only the authorization answer is stubbed, from the set of
 * permissions the test grants, so a change of the keys an operation asks for fails here.
 */
class ProtectionOperationsTest {

    private final AuthorizationService authorization = mock(AuthorizationService.class);
    private final OperationGuard guard = new OperationGuard(authorization);
    private final ProtectionConfigStore store = mock(ProtectionConfigStore.class);
    private final IpBlocklist blocklist = mock(IpBlocklist.class);
    private final TokenBucketRateLimiter limiter = mock(TokenBucketRateLimiter.class);
    private final AppActivityLog activity = mock(AppActivityLog.class);
    private final SiteLogService siteLog = mock(SiteLogService.class);
    private final ProtectionOperations operations = new ProtectionOperations(guard, store, blocklist, limiter,
            activity, siteLog);
    private final Set<Permission> granted = new HashSet<>();
    private final List<ProtectionSettings> savedApp = new ArrayList<>();
    private final List<ProtectionSettings> savedSite = new ArrayList<>();
    private ProtectionSettings current;
    private Caller operator;
    private Caller siteManager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        operator = Caller.person(new RunwayUserDetails(new User("op1", "op", "", "Op", "", true, false,
                Realm.APPLICATION, Set.of(), List.of())), null);
        siteManager = Caller.person(new RunwayUserDetails(new User("sm1", "sm", "", "Sm", "", true, false,
                Realm.TENANT, Set.of(), List.of())), "acme");
        granted.addAll(Set.of(ProtectionOperations.APP_SETTINGS, Permissions.CONFIGURE_SITE));
        when(authorization.mayAccess(any(), any(), any())).thenAnswer(call -> granted.contains(call.getArgument(1)));
        current = new ProtectionSettings(true, 5, 300, 900,
                new ProtectionSettings.Captcha(true, "recaptcha-v2", "site-key", "ENC(stored)", 0.5));
        when(store.appSettings()).thenReturn(current);
        when(store.perSiteSettings("acme")).thenReturn(current);
        when(store.secretStorable()).thenReturn(true);
        when(store.updateApp(any())).thenAnswer(call -> {
            ProtectionSettings after = ((UnaryOperator<ProtectionSettings>) call.getArgument(0)).apply(current);
            savedApp.add(after);
            return new ProtectionConfigStore.Update(current, after);
        });
        when(store.updatePerSite(eq("acme"), any())).thenAnswer(call -> {
            ProtectionSettings after = ((UnaryOperator<ProtectionSettings>) call.getArgument(1)).apply(current);
            savedSite.add(after);
            return new ProtectionConfigStore.Update(current, after);
        });
        when(blocklist.block(anyString(), anyLong(), anyString(), anyBoolean())).thenReturn(true);
        when(blocklist.page(any(), anyInt(), any())).thenReturn(new IpBlocklist.Page(List.of(), null, 0, 0));
    }

    /** The manual blocks in force, as the blocklist reports them. */
    private void inForce(List<IpBlocklist.Entry> manual) {
        when(blocklist.manualBlocks()).thenReturn(manual);
    }

    private static IpBlocklist.Entry manual(String ip) {
        return new IpBlocklist.Entry(ip, "x", 0, true);
    }

    private static ProtectionOperations.Change change(Patch<Boolean> honeypot, Patch<Integer> maxAttempts,
                                                      Patch<String> provider, Patch<String> secret,
                                                      Patch<Double> score) {
        return new ProtectionOperations.Change(honeypot, maxAttempts, Patch.keep(), Patch.keep(), Patch.keep(),
                provider, Patch.keep(), secret, score);
    }

    private static ProtectionOperations.Change honeypotOff() {
        return change(Patch.of(false), Patch.keep(), Patch.keep(), Patch.keep(), Patch.keep());
    }

    private void grantOnly(Permission... permissions) {
        granted.clear();
        granted.addAll(List.of(permissions));
    }

    // ---- settings ---------------------------------------------------------------------------------------------

    @Test
    void anAppChangeKeepsWhatItDoesNotNameAndTheStoredSecret() {
        operations.updateApp(operator, change(Patch.of(false), Patch.of(8), Patch.keep(), Patch.of(null),
                Patch.keep()), Mode.APPLY);
        assertThat(savedApp).hasSize(1);
        ProtectionSettings saved = savedApp.get(0);
        assertThat(saved.honeypotEnabled()).isFalse();
        assertThat(saved.maxAttempts()).isEqualTo(8);
        assertThat(saved.windowSeconds()).isEqualTo(300);
        assertThat(saved.captcha().secretKey()).as("null keeps the stored secret").isEqualTo("ENC(stored)");
        assertThat(saved.captcha().siteKey()).isEqualTo("site-key");
        verify(activity).record(eq("op"), eq("protection.settings-changed"), eq("honeypot, maxAttempts"));
    }

    @Test
    void theChangeIsMergedInsideTheStoresAtomicUpdate() throws Exception {
        operations.updateApp(operator, honeypotOff(), Mode.APPLY);
        operations.updateSite(siteManager, "acme", honeypotOff(), Mode.APPLY);
        verify(store).updateApp(any());
        verify(store).updatePerSite(eq("acme"), any());
        verify(store, never()).saveApp(any());
        verify(store, never()).savePerSite(anyString(), any());
    }

    @Test
    void aChangeThatChangesNothingWritesNoActivityLine() {
        ProtectionOperations.Change same = change(Patch.of(true), Patch.of(5), Patch.of("recaptcha-v2"),
                Patch.of(""), Patch.of(0.5));
        operations.updateApp(operator, same, Mode.APPLY);
        operations.updateSite(siteManager, "acme", change(Patch.of(true), Patch.keep(), Patch.of("recaptcha-v2"),
                Patch.keep(), Patch.keep()), Mode.APPLY);
        assertThat(savedApp).hasSize(1);
        assertThat(savedSite).hasSize(1);
        verify(activity, never()).record(anyString(), anyString(), anyString());
        verify(siteLog, never()).auditNow(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aThresholdOfZeroIsItsDefault() {
        operations.updateApp(operator, change(Patch.keep(), Patch.of(0), Patch.keep(), Patch.keep(), Patch.keep()),
                Mode.APPLY);
        assertThat(savedApp.get(0).maxAttempts()).isEqualTo(ProtectionSettings.DEFAULT_MAX_ATTEMPTS);
    }

    private static ProtectionOperations.Change lockout(Patch<Integer> attempts, Patch<Integer> window,
                                                       Patch<Integer> lockout) {
        return new ProtectionOperations.Change(Patch.keep(), attempts, window, lockout, Patch.keep(), Patch.keep(),
                Patch.keep(), Patch.keep(), Patch.keep());
    }

    /** No change locks a client out after one typo or for years, and none switches the lockout off. */
    @Test
    void aLockoutValueOutOfItsRangeIsRefused() {
        Map<String, ProtectionOperations.Change> refused = new LinkedHashMap<>();
        for (int attempts : new int[] {1, 2, 101, Integer.MAX_VALUE}) {
            refused.put("maxAttempts " + attempts, lockout(Patch.of(attempts), Patch.keep(), Patch.keep()));
        }
        for (int window : new int[] {9, 86_401, Integer.MAX_VALUE}) {
            refused.put("windowSeconds " + window, lockout(Patch.keep(), Patch.of(window), Patch.keep()));
        }
        for (int seconds : new int[] {86_401, Integer.MAX_VALUE}) {
            refused.put("lockoutSeconds " + seconds, lockout(Patch.keep(), Patch.keep(), Patch.of(seconds)));
        }
        refused.forEach((what, change) -> {
            for (Mode mode : List.of(Mode.APPLY, Mode.DRY_RUN)) {
                assertThatThrownBy(() -> operations.updateApp(operator, change, mode)).as(what)
                        .isInstanceOf(OperationException.class)
                        .hasFieldOrPropertyWithValue("code", "protection.invalid-lockout")
                        .hasFieldOrPropertyWithValue("field", what.substring(0, what.indexOf(' ')))
                        .hasFieldOrPropertyWithValue("consoleKey", "protection.screen.invalidLockout");
            }
        });
        assertThat(savedApp).isEmpty();
        operations.updateApp(operator, lockout(Patch.of(3), Patch.of(10), Patch.of(1)), Mode.APPLY);
        operations.updateApp(operator, lockout(Patch.of(100), Patch.of(86_400), Patch.of(86_400)), Mode.APPLY);
        assertThat(savedApp).extracting(ProtectionSettings::maxAttempts).containsExactly(3, 100);
    }

    @Test
    void aDryRunSavesAndAuditsNothing() throws Exception {
        ProtectionOperations.AppProtectionView view = operations.updateApp(operator, honeypotOff(), Mode.DRY_RUN);
        assertThat(view.honeypotEnabled()).isFalse();
        assertThat(view.captcha().secretSet()).isTrue();
        operations.updateSite(siteManager, "acme", honeypotOff(), Mode.DRY_RUN);
        verify(store, never()).updateApp(any());
        verify(store, never()).updatePerSite(anyString(), any());
        verify(activity, never()).record(anyString(), anyString(), anyString());
        verify(siteLog, never()).auditNow(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void badCaptchaValuesAreRefused() {
        assertThatThrownBy(() -> operations.updateApp(operator, change(Patch.keep(), Patch.keep(),
                Patch.of("turnstile"), Patch.keep(), Patch.keep()), Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code",
                        "protection.invalid-provider");
        for (double score : new double[] {1.5, -0.1}) {
            assertThatThrownBy(() -> operations.updateApp(operator, change(Patch.keep(), Patch.keep(), Patch.keep(),
                    Patch.keep(), Patch.of(score)), Mode.APPLY))
                    .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code",
                            "protection.invalid-score")
                    .hasFieldOrPropertyWithValue("consoleKey", "protection.screen.invalidScore");
        }
        when(store.secretStorable()).thenReturn(false);
        assertThatThrownBy(() -> operations.updateApp(operator, change(Patch.keep(), Patch.keep(), Patch.keep(),
                Patch.of("new-secret"), Patch.keep()), Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code",
                        "settings.no-secret-key");
        assertThat(savedApp).isEmpty();
    }

    @Test
    void aSiteChangeRefusesTheLockoutAndIsJournaledInTheSite() {
        assertThatThrownBy(() -> operations.updateSite(siteManager, "acme", change(Patch.keep(), Patch.of(3),
                Patch.keep(), Patch.keep(), Patch.keep()), Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code",
                        "protection.lockout-is-platform");
        operations.updateSite(siteManager, "acme", change(Patch.keep(), Patch.keep(), Patch.of("recaptcha-v3"),
                Patch.keep(), Patch.of(0.7)), Mode.APPLY);
        assertThat(savedSite).hasSize(1);
        verify(siteLog).auditNow(eq("acme"), eq("sm"), eq("protection.settings-changed"),
                eq("provider, scoreThreshold"));
    }

    // ---- blocks -----------------------------------------------------------------------------------------------

    @Test
    void aBlockRefusesWhatWouldHurt() {
        for (String bad : List.of("", "not-an-ip", "999.1.1.1")) {
            assertThatThrownBy(() -> operations.block(operator, bad, 900, null, "198.51.100.1", Mode.APPLY))
                    .as(bad).isInstanceOf(OperationException.class)
                    .hasFieldOrPropertyWithValue("code", "protection.invalid-address");
        }
        for (String everyone : List.of("0.0.0.0/0", "::/0")) {
            assertThatThrownBy(() -> operations.block(operator, everyone, 900, null, "198.51.100.1", Mode.APPLY))
                    .as(everyone).isInstanceOf(OperationException.class)
                    .hasFieldOrPropertyWithValue("code", "protection.invalid-address")
                    .hasMessageContaining("everyone");
        }
        assertThatThrownBy(() -> operations.block(operator, "198.51.100.0/24", 900, null, "198.51.100.1",
                Mode.APPLY)).as("a range holding the caller's own address")
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "protection.refused");
        when(blocklist.isAllowlisted("10.0.0.5")).thenReturn(true);
        assertThatThrownBy(() -> operations.block(operator, "10.0.0.5", 900, null, "198.51.100.1", Mode.APPLY))
                .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "protection.refused");
        for (long seconds : new long[] {-1, ProtectionOperations.MAX_BLOCK_SECONDS + 1}) {
            assertThatThrownBy(() -> operations.block(operator, "203.0.113.7", seconds, null, "198.51.100.1",
                    Mode.APPLY)).isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code",
                    "protection.invalid-duration");
        }
        verify(blocklist, never()).block(anyString(), anyLong(), anyString(), anyBoolean());
    }

    @Test
    void rangesThatTogetherCoverEveryAddressAreRefused() {
        grantOnly(Permissions.MANAGE_PROTECTION); // so the width rule does not answer first
        inForce(List.of(manual("0.0.0.0/1"), manual("::/1")));
        assertThatThrownBy(() -> operations.block(operator, "128.0.0.0/1", 0, null, "2001:db8::1", Mode.APPLY))
                .as("the other IPv4 half").isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "protection.invalid-address").hasMessageContaining("everyone");
        assertThatThrownBy(() -> operations.block(operator, "8000::/1", 0, null, "198.51.100.1", Mode.APPLY))
                .as("the other IPv6 half").isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "protection.invalid-address").hasMessageContaining("everyone");
        assertThatThrownBy(() -> operations.block(operator, "128.0.0.0/1", 0, null, "2001:db8::1", Mode.DRY_RUN))
                .as("a dry run is refused the same").isInstanceOf(OperationException.class);
        assertThatCode(() -> operations.block(operator, "128.0.0.0/2", 0, null, "2001:db8::1", Mode.APPLY))
                .as("a quarter still leaves addresses out").doesNotThrowAnyException();
        verify(blocklist).block("128.0.0.0/2", 0, "manual", true);
        verify(blocklist, never()).block(eq("128.0.0.0/1"), anyLong(), anyString(), anyBoolean());
        verify(blocklist, never()).block(eq("8000::/1"), anyLong(), anyString(), anyBoolean());
    }

    @Test
    void aWideRangeNeedsManageProtection() {
        for (String wide : List.of("10.0.0.0/7", "0.0.0.0/1", "2a00::/16", "2001:db8::/31", "[2001:DB8::]/31",
                "::ffff:10.0.0.0/103")) {
            assertThatThrownBy(() -> operations.block(operator, wide, 900, null, "198.51.100.1", Mode.DRY_RUN))
                    .as(wide).isInstanceOf(OperationException.class)
                    .hasFieldOrPropertyWithValue("code", "protection.range-too-wide")
                    .hasFieldOrPropertyWithValue("kind", OperationException.Kind.FORBIDDEN)
                    .hasMessageContaining("MANAGE_PROTECTION");
        }
        for (String narrow : List.of("10.0.0.0/8", "2001:db8::/32", "2001:db8:42::/48", "::ffff:10.0.0.0/104",
                "203.0.113.7")) {
            assertThatCode(() -> operations.block(operator, narrow, 900, null, "198.51.100.1", Mode.DRY_RUN))
                    .as(narrow).doesNotThrowAnyException();
        }
        grantOnly(Permissions.MANAGE_PROTECTION);
        assertThatCode(() -> operations.block(operator, "10.0.0.0/7", 900, null, "198.51.100.1", Mode.APPLY))
                .doesNotThrowAnyException();
        verify(blocklist).block("10.0.0.0/7", 900, "manual", true);
    }

    /**
     * Without {@code MANAGE_PROTECTION}, the ranges in force together cover at most a sixteenth of the IPv4
     * addresses: sixteen {@code /8}s side by side are allowed, a seventeenth is refused; a range inside one already
     * blocked adds nothing.
     */
    @Test
    void theShareOfAddressesBlockedTogetherIsCapped() {
        List<IpBlocklist.Entry> sixteen = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            sixteen.add(manual((20 + i) + ".0.0.0/8"));
        }
        inForce(sixteen);
        assertThatThrownBy(() -> operations.block(operator, "60.0.0.0/8", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "protection.coverage-too-wide")
                .hasFieldOrPropertyWithValue("kind", OperationException.Kind.FORBIDDEN)
                .hasMessageContaining("MANAGE_PROTECTION");
        assertThatCode(() -> operations.block(operator, "20.1.0.0/16", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .as("inside a /8 already blocked").doesNotThrowAnyException();
        assertThatCode(() -> operations.block(operator, "60.0.0.7", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .as("one more address").doesNotThrowAnyException();
        assertThatCode(() -> operations.block(operator, "2001:db8::/32", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .as("the other family has its own share").doesNotThrowAnyException();
        grantOnly(Permissions.MANAGE_PROTECTION);
        assertThatCode(() -> operations.block(operator, "60.0.0.0/8", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .doesNotThrowAnyException();

        assertThat(ProtectionOperations.coverage(List.of("10.1.0.0/16", "10.0.0.0/8", "10.0.0.0/8", "10.255.0.0/16",
                "11.0.0.0/9", "12.0.0.1"), true)).isEqualTo(1.0 / 256 + 1.0 / 512);
        assertThat(ProtectionOperations.coverage(List.of("2001:db8::/32", "not/an address", "10.0.0.0/8"), false))
                .isEqualTo(Math.pow(2, -32));
    }

    /** The registries' pools in use: every IPv6 visitor's address is in one of them. */
    private static final List<String> REGIONAL_POOLS = List.of("2001::/16", "2002::/16", "2003::/16", "2400::/12",
            "2410::/12", "2600::/12", "2610::/16", "2620::/16", "2630::/12", "2800::/12", "2a00::/12", "2a10::/12",
            "2c00::/12");

    /**
     * Without {@code MANAGE_PROTECTION} no set of blocks shuts out IPv6 visitors: the pools they come from cannot be
     * covered, not in the {@code /16} pieces that a hundred or so calls would cover them with, and of the widest
     * pieces allowed only a small part of one pool. The blocks stay in a real blocklist between the calls.
     */
    @Test
    void theRegionalIpv6PoolsCannotBeCoveredWithoutManageProtection(@TempDir Path dir) {
        IpBlocklist real = new IpBlocklist(dir.resolve("b.yml"), new YamlStore(), CidrSet.of(List.of()), () -> 1_000L);
        ProtectionOperations over = new ProtectionOperations(guard, store, real, limiter, activity, siteLog);
        for (String pool : REGIONAL_POOLS) {
            int slash = pool.indexOf('/');
            int first = Integer.parseInt(pool.substring(0, 4), 16);
            int pieces = 1 << (16 - Integer.parseInt(pool.substring(slash + 1)));
            for (int i = 0; i < pieces; i++) {
                String piece = Integer.toHexString(first + i) + "::/16";
                assertThatThrownBy(() -> over.block(operator, piece, 0, null, "198.51.100.1", Mode.APPLY)).as(piece)
                        .isInstanceOf(OperationException.class)
                        .hasFieldOrPropertyWithValue("code", "protection.range-too-wide");
            }
        }
        assertThat(real.manualBlocks()).isEmpty();

        int accepted = 0;
        String refusal = null;
        while (refusal == null && accepted < ProtectionOperations.MAX_RANGES) {
            try {
                over.block(operator, "2a00:" + Integer.toHexString(accepted) + "::/32", 0, null, "198.51.100.1",
                        Mode.APPLY);
                accepted++;
            } catch (OperationException refused) {
                refusal = refused.code();
            }
        }
        assertThat(refusal).as("the share is reached before the number of ranges")
                .isEqualTo("protection.coverage-too-wide");
        assertThat(accepted).as("of the 1,048,576 such networks in this one pool").isEqualTo(256);
        assertThat(real.isBlocked("2a00:ff::1")).isTrue();
        assertThat(real.isBlocked("2a00:100::1")).as("the visitors next to them").isFalse();

        // What an operator needs while the share is used up: more of what is blocked, single hosts, the other family.
        for (String fine : List.of("2a00:7:42::/48", "2c0f:f248::7", "203.0.113.0/24")) {
            assertThatCode(() -> over.block(operator, fine, 0, null, "198.51.100.1", Mode.APPLY)).as(fine)
                    .doesNotThrowAnyException();
        }
        assertThatThrownBy(() -> over.block(operator, "2c0f:f248:1::/48", 0, null, "198.51.100.1", Mode.APPLY))
                .as("a new range past the share").hasFieldOrPropertyWithValue("code", "protection.coverage-too-wide");
        grantOnly(Permissions.MANAGE_PROTECTION);
        assertThatCode(() -> over.block(operator, "2c0f:f248:1::/48", 0, null, "198.51.100.1", Mode.APPLY))
                .doesNotThrowAnyException();
    }

    /** A wide range set with {@code MANAGE_PROTECTION} does not use up what the others may block. */
    @Test
    void aRangeOnlyTheCapabilityCanSetDoesNotCountAgainstTheOthers() {
        inForce(List.of(manual("2400::/12"), manual("0.0.0.0/3")));
        for (String fine : List.of("2a00:42::/32", "2001:db8::7", "45.0.0.0/8", "203.0.113.7")) {
            assertThatCode(() -> operations.block(operator, fine, 0, null, "198.51.100.1", Mode.DRY_RUN)).as(fine)
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void theNumberOfBlocksInForceIsCapped() {
        List<IpBlocklist.Entry> full = new ArrayList<>();
        for (int i = 0; i < ProtectionOperations.MAX_BLOCKS; i++) {
            full.add(manual("10." + (i / 65536) + "." + (i / 256 % 256) + "." + (i % 256)));
        }
        inForce(full);
        assertThatThrownBy(() -> operations.block(operator, "203.0.113.7", 900, null, "198.51.100.1", Mode.APPLY))
                .isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "protection.too-many-blocks");
        assertThatCode(() -> operations.block(operator, "10.0.0.1", 900, null, "198.51.100.1", Mode.APPLY))
                .as("re-blocking one in force replaces it").doesNotThrowAnyException();

        List<IpBlocklist.Entry> ranges = new ArrayList<>();
        for (int i = 0; i < ProtectionOperations.MAX_RANGES; i++) {
            ranges.add(manual("10." + (i / 256) + "." + (i % 256) + ".0/24"));
        }
        inForce(ranges);
        assertThatThrownBy(() -> operations.block(operator, "203.0.113.0/24", 900, null, "198.51.100.1",
                Mode.APPLY)).isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "protection.too-many-blocks");
        assertThatCode(() -> operations.block(operator, "203.0.113.7", 900, null, "198.51.100.1", Mode.APPLY))
                .as("an address is not a range").doesNotThrowAnyException();
        verify(blocklist, never()).block(eq("203.0.113.0/24"), anyLong(), anyString(), anyBoolean());
    }

    /**
     * Automatic blocks (an attack in progress) neither use up the manual ones nor are read while a block is checked:
     * the work under the lock depends on the manual blocks alone.
     */
    @Test
    void automaticBlocksPlayNoPartInBlockingAnAddress(@TempDir Path dir) {
        IpBlocklist real = spy(new IpBlocklist(dir.resolve("b.yml"), new YamlStore(), CidrSet.of(List.of()),
                () -> 1_000L));
        for (int i = 0; i < IpBlocklist.MAX_AUTOMATIC; i++) {
            real.block("10." + (i / 65536) + "." + (i / 256 % 256) + "." + (i % 256), 900, "auto", false);
        }
        ProtectionOperations over = new ProtectionOperations(guard, store, real, limiter, activity, siteLog);
        over.block(operator, "203.0.113.0/24", 0, null, "198.51.100.1", Mode.APPLY);
        assertThat(over.unblock(operator, "203.0.113.0/24", Mode.APPLY).removed()).isTrue();
        verify(real, never()).list();
        verify(real, never()).page(any(), anyInt(), any());
    }

    /** The same address in any form is one block: the answer, the activity line and the self check agree on it. */
    @Test
    void aTargetIsTakenInAnyWrittenForm() {
        assertThat(operations.block(operator, "2001:DB8:0:0::42", 900, null, "198.51.100.1", Mode.APPLY).ip())
                .isEqualTo("2001:db8::42");
        verify(blocklist).block("2001:db8::42", 900, "manual", true);
        verify(activity).record("op", "protection.ip-blocked", "2001:db8::42 900s");
        assertThat(operations.block(operator, "203.0.113.9/24", 900, null, "198.51.100.1", Mode.APPLY).ip())
                .as("host bits are cleared").isEqualTo("203.0.113.0/24");
        for (String own : List.of("2001:db8::9", "[2001:db8::9]", "2001:DB8::/32", "2001:db8:0:0:0:0:0:9/128")) {
            assertThatThrownBy(() -> operations.block(operator, own, 900, null, "[2001:db8:0:0:0:0:0:9]",
                    Mode.APPLY)).as(own + " from the same address as Jetty writes it")
                    .hasFieldOrPropertyWithValue("code", "protection.refused");
        }
        inForce(List.of(manual("2001:db8::42")));
        assertThatCode(() -> operations.block(operator, "2001:db8:0::0042", 1, null, null, Mode.APPLY))
                .doesNotThrowAnyException();
    }

    @Test
    void theBlocksAnswerIsAPage() {
        Instant end = Instant.ofEpochSecond(5_000);
        when(blocklist.page(true, 2, "c1")).thenReturn(new IpBlocklist.Page(List.of(manual("203.0.113.7"),
                new IpBlocklist.Entry("203.0.113.8", "y", 5_000, true)), "5000.203.0.113.8", 7, 9_000));
        ProtectionOperations.Blocks page = operations.blocks(operator, true, 2, "c1");
        assertThat(page.blocks()).extracting(ProtectionOperations.Block::ip, ProtectionOperations.Block::until)
                .containsExactly(tuple("203.0.113.7", null), tuple("203.0.113.8", end));
        assertThat(List.of(page.next(), page.manualTotal(), page.automaticTotal()))
                .isEqualTo(List.of("5000.203.0.113.8", 7, 9_000));

        operations.blocks(operator, null, null, null);
        verify(blocklist).page(null, ProtectionOperations.MAX_PAGE, null); // no limit asked: still a bounded answer
        for (int limit : new int[] {0, -1, 501}) {
            assertThatThrownBy(() -> operations.blocks(operator, null, limit, null)).as("limit " + limit)
                    .hasFieldOrPropertyWithValue("code", "request.invalid-parameter");
        }
        when(blocklist.page(any(), anyInt(), eq("junk"))).thenThrow(new IllegalArgumentException());
        assertThatThrownBy(() -> operations.blocks(operator, null, null, "junk"))
                .hasFieldOrPropertyWithValue("code", "request.invalid-parameter")
                .hasFieldOrPropertyWithValue("field", "cursor");
    }

    @Test
    void aReasonIsAtMostFiveHundredCharacters() {
        String longest = "r".repeat(ProtectionOperations.MAX_REASON);
        assertThatThrownBy(() -> operations.block(operator, "203.0.113.7", 900, longest + "r", "198.51.100.1",
                Mode.APPLY)).isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "protection.invalid-reason");
        verify(blocklist, never()).block(anyString(), anyLong(), anyString(), anyBoolean());
        operations.block(operator, "203.0.113.7", 900, longest, "198.51.100.1", Mode.APPLY);
        verify(blocklist).block("203.0.113.7", 900, longest, true);
    }

    @Test
    void aBlockIsKeptAndJournaledAndADryRunBlocksNothing() {
        operations.block(operator, "203.0.113.7", 600, "abuse", "198.51.100.1", Mode.DRY_RUN);
        verify(blocklist, never()).block(anyString(), anyLong(), anyString(), anyBoolean());

        ProtectionOperations.Block block = operations.block(operator, " 203.0.113.0/24 ", 0, null, "198.51.100.1",
                Mode.APPLY);
        assertThat(block.ip()).isEqualTo("203.0.113.0/24");
        assertThat(block.until()).as("0 is until unblocked").isNull();
        verify(blocklist).block("203.0.113.0/24", 0, "manual", true);
        verify(activity).record(eq("op"), eq("protection.ip-blocked"), contains("203.0.113.0/24 indefinite"));
    }

    @Test
    void anUnblockSaysWhetherABlockWasInForce() {
        when(blocklist.named("203.0.113.7")).thenReturn(manual("203.0.113.7"));
        assertThat(operations.unblock(operator, "203.0.113.9", Mode.APPLY).removed()).isFalse();
        verify(blocklist, never()).unblock(anyString());
        assertThat(operations.unblock(operator, "203.0.113.7", Mode.APPLY).removed()).isTrue();
        verify(blocklist).unblock("203.0.113.7");
        verify(activity).record(eq("op"), eq("protection.ip-unblocked"), eq("203.0.113.7"));
    }

    // ---- who may call what ------------------------------------------------------------------------------------

    /** Every permission an operation could plausibly ask for. */
    private static final List<Permission> CANDIDATES = List.of(ProtectionOperations.APP_SETTINGS,
            Permissions.MANAGE_PROTECTION, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM,
            Permissions.CONFIGURE_SITE, Permissions.READ_SITE_SETTINGS);

    @Test
    void eachOperationAdmitsExactlyItsOwnKeys() throws Exception {
        Map<String, Runnable> calls = new LinkedHashMap<>();
        calls.put("app", () -> operations.app(operator));
        calls.put("updateApp", () -> operations.updateApp(operator, honeypotOff(), Mode.DRY_RUN));
        calls.put("blocks", () -> operations.blocks(operator, null, null, null));
        calls.put("block", () -> operations.block(operator, "203.0.113.7", 1, null, null, Mode.DRY_RUN));
        calls.put("unblock", () -> operations.unblock(operator, "203.0.113.7", Mode.DRY_RUN));
        calls.put("site", () -> operations.site(siteManager, "acme"));
        calls.put("updateSite", () -> operations.updateSite(siteManager, "acme", honeypotOff(), Mode.DRY_RUN));
        Permission settings = ProtectionOperations.APP_SETTINGS;
        Map<String, Set<Permission>> admits = Map.of(
                "app", Set.of(settings, Permissions.MANAGE_PROTECTION, Permissions.READ_SETTINGS),
                "updateApp", Set.of(settings, Permissions.MANAGE_PROTECTION),
                "blocks", Set.of(settings, Permissions.MANAGE_PROTECTION, Permissions.READ_SETTINGS),
                "block", Set.of(settings, Permissions.MANAGE_PROTECTION),
                "unblock", Set.of(settings, Permissions.MANAGE_PROTECTION),
                "site", Set.of(Permissions.CONFIGURE_SITE, Permissions.READ_SITE_SETTINGS),
                "updateSite", Set.of(Permissions.CONFIGURE_SITE));
        for (Map.Entry<String, Runnable> call : calls.entrySet()) {
            grantOnly();
            assertThatThrownBy(call.getValue()::run).as(call.getKey() + " with no permission")
                    .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "auth.forbidden");
            for (Permission permission : CANDIDATES) {
                grantOnly(permission);
                String what = call.getKey() + " with only " + permission.key();
                if (admits.get(call.getKey()).contains(permission)) {
                    assertThatCode(call.getValue()::run).as(what).doesNotThrowAnyException();
                } else {
                    assertThatThrownBy(call.getValue()::run).as(what).isInstanceOf(OperationException.class)
                            .hasFieldOrPropertyWithValue("code", "auth.forbidden");
                }
            }
        }
        verify(store, never()).updateApp(any());
        verify(blocklist, never()).block(anyString(), anyLong(), anyString(), anyBoolean());
    }

    @Test
    void theRefusalNamesTheKeysToAskFor() {
        grantOnly(Permissions.READ_SETTINGS);
        assertThatThrownBy(() -> operations.updateApp(operator, honeypotOff(), Mode.APPLY))
                .hasMessageContaining("protection|settings or MANAGE_PROTECTION");
        assertThatThrownBy(() -> operations.block(operator, "203.0.113.7", 1, null, null, Mode.APPLY))
                .hasMessageContaining("protection|settings or MANAGE_PROTECTION");
        grantOnly(Permissions.READ_SITE_SETTINGS);
        assertThatThrownBy(() -> operations.updateSite(siteManager, "acme", honeypotOff(), Mode.APPLY))
                .hasMessageContaining("CONFIGURE_SITE").satisfies(e -> assertThat(e.getMessage())
                        .doesNotContain("READ_SITE_SETTINGS"));
    }

    @Test
    void everyOperationChecksTheRealmAndTheSite() throws Exception {
        granted.addAll(CANDIDATES);
        List<Runnable> platformCalls = List.of(() -> operations.app(siteManager),
                () -> operations.blocks(siteManager, null, null, null),
                () -> operations.updateApp(siteManager, honeypotOff(), Mode.APPLY),
                () -> operations.block(siteManager, "203.0.113.7", 1, null, null, Mode.APPLY),
                () -> operations.unblock(siteManager, "203.0.113.7", Mode.APPLY));
        for (Runnable call : platformCalls) {
            assertThatThrownBy(call::run).as("a site caller on a platform operation")
                    .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "auth.wrong-realm");
        }
        List<Runnable> siteCalls = List.of(() -> operations.site(operator, "acme"),
                () -> operations.updateSite(operator, "acme", honeypotOff(), Mode.APPLY),
                () -> operations.site(siteManager, "bravo"),
                () -> operations.updateSite(siteManager, "bravo", honeypotOff(), Mode.APPLY));
        for (Runnable call : siteCalls) {
            assertThatThrownBy(call::run).as("a platform caller, or another site's, on a site operation")
                    .isInstanceOf(OperationException.class).hasFieldOrPropertyWithValue("code", "auth.wrong-realm");
        }
        verify(blocklist, never()).block(anyString(), anyLong(), anyString(), anyBoolean());
        verify(blocklist, never()).unblock(anyString());
        assertThat(savedApp).isEmpty();
        assertThat(savedSite).isEmpty();
    }

    // ---- console coverage -------------------------------------------------------------------------------------

    /** Each protection screen route, and the admin API calls that do the same. */
    private static final Map<String, String> COVERAGE = Map.of(
            "POST /__app/protection", "PATCH /__api/v1/app/protection",
            "GET /__admin/protection", "GET /__api/v1/sites/{siteId}/protection",
            "POST /__admin/protection", "PATCH /__api/v1/sites/{siteId}/protection",
            "GET /__app/dos", "GET /__api/v1/app/protection/blocks",
            "POST /__app/dos/block", "POST /__api/v1/app/protection/blocks",
            "POST /__app/dos/unblock", "DELETE /__api/v1/app/protection/blocks");

    @Test
    void everyProtectionScreenRouteHasItsApiCounterpart() {
        List<String> screens = new ArrayList<>();
        for (Class<?> type : List.of(AppProtectionController.class, SiteProtectionController.class,
                DosController.class)) {
            screens.addAll(routes(type));
        }
        assertThat(screens).containsExactlyInAnyOrderElementsOf(COVERAGE.keySet());
        assertThat(routes(ApiProtectionController.class)).containsAll(COVERAGE.values());
    }

    private static List<String> routes(Class<?> type) {
        List<String> out = new ArrayList<>();
        for (Method method : type.getDeclaredMethods()) {
            GetMapping get = method.getAnnotation(GetMapping.class);
            PostMapping post = method.getAnnotation(PostMapping.class);
            PatchMapping patch = method.getAnnotation(PatchMapping.class);
            DeleteMapping delete = method.getAnnotation(DeleteMapping.class);
            if (get != null) {
                out.add("GET " + get.value()[0]);
            } else if (post != null) {
                out.add("POST " + post.value()[0]);
            } else if (patch != null) {
                out.add("PATCH " + patch.value()[0]);
            } else if (delete != null) {
                out.add("DELETE " + delete.value()[0]);
            }
        }
        return out;
    }

    /** A wider range that ends does not leave behind what it hid: the ranges under it count from the start. */
    @Test
    void theShareCannotBePassedUnderATemporaryWiderRange(@TempDir Path dir) {
        for (List<String> family : List.of(List.of("0.0.0.0/1", "%d.0.0.0/8", "16"),
                List.of("2000::/4", "2a00:%x::/32", "256"))) {
            long[] now = {1_000L};
            IpBlocklist real = new IpBlocklist(dir.resolve(family.get(2) + ".yml"), new YamlStore(),
                    CidrSet.of(List.of()), () -> now[0]);
            ProtectionOperations over = new ProtectionOperations(guard, store, real, limiter, activity, siteLog);
            real.block(family.get(0), 60, "by a holder of the capability", true);
            int most = Integer.parseInt(family.get(2));
            for (int i = 1; i <= most; i++) {
                over.block(operator, family.get(1).formatted(i), 0, null, "2001:db8::1", Mode.APPLY);
            }
            assertThatThrownBy(() -> over.block(operator, family.get(1).formatted(most + 1), 0, null,
                    "198.51.100.1", Mode.APPLY)).as(family.get(0))
                    .hasFieldOrPropertyWithValue("code", "protection.coverage-too-wide");
            now[0] += 60;
            assertThat(real.manualBlocks()).hasSize(most);
        }
    }

    /** The answer and the activity line say when a change applies here but is not stored. */
    @Test
    void aChangeThatCouldNotBeStoredIsAnsweredAsUnsaved() {
        assertThat(operations.block(operator, "203.0.113.7", 0, null, "198.51.100.1", Mode.APPLY).unsaved()).isFalse();
        when(blocklist.isUnsaved("203.0.113.7")).thenReturn(true);
        assertThat(operations.block(operator, "203.0.113.7", 60, null, "198.51.100.1", Mode.APPLY).unsaved()).isTrue();
        verify(activity).record("op", "protection.ip-blocked", "203.0.113.7 60s (not saved yet)");
        assertThat(operations.block(operator, "203.0.113.7", 60, null, "198.51.100.1", Mode.DRY_RUN).unsaved())
                .as("a dry run stores nothing by design").isFalse();
        when(blocklist.named("203.0.113.7")).thenReturn(manual("203.0.113.7"));
        assertThat(operations.unblock(operator, "203.0.113.7", Mode.APPLY).unsaved()).isTrue();
        verify(activity).record("op", "protection.ip-unblocked", "203.0.113.7 (not saved yet)");
        when(blocklist.page(any(), anyInt(), any())).thenReturn(new IpBlocklist.Page(List.of(manual("203.0.113.7"),
                manual("203.0.113.8")), null, 2, 0));
        assertThat(operations.blocks(operator, null, null, null).blocks())
                .extracting(ProtectionOperations.Block::unsaved).containsExactly(true, false);
    }
}
