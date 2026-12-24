package mx.quest.protection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * {@link ProtectionOperations}: what a change keeps and saves, the audit lines (none for a change that changes
 * nothing), the safety rails on a block (malformed, catch-all alone or with the blocks in force, wide ranges, the
 * limits, own or allowlisted address), the site's lockout refusal, dry runs, the exact permission keys and realm of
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
        when(blocklist.list()).thenReturn(List.of());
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
    void aThresholdOfZeroFallsBackSoNoChangeLocksEveryoneOut() {
        operations.updateApp(operator, change(Patch.keep(), Patch.of(0), Patch.keep(), Patch.keep(), Patch.keep()),
                Mode.APPLY);
        assertThat(savedApp.get(0).maxAttempts()).isEqualTo(ProtectionSettings.DEFAULT_MAX_ATTEMPTS);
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
        when(blocklist.list()).thenReturn(List.of(new IpBlocklist.Entry("0.0.0.0/1", "x", 0, true),
                new IpBlocklist.Entry("::/1", "x", 0, true)));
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
        for (String wide : List.of("10.0.0.0/7", "0.0.0.0/1", "2001:d00::/15", "::ffff:10.0.0.0/103")) {
            assertThatThrownBy(() -> operations.block(operator, wide, 900, null, "198.51.100.1", Mode.DRY_RUN))
                    .as(wide).isInstanceOf(OperationException.class)
                    .hasFieldOrPropertyWithValue("code", "protection.range-too-wide")
                    .hasFieldOrPropertyWithValue("kind", OperationException.Kind.FORBIDDEN)
                    .hasMessageContaining("MANAGE_PROTECTION");
        }
        for (String narrow : List.of("10.0.0.0/8", "2001:db8::/16", "::ffff:10.0.0.0/104", "203.0.113.7")) {
            assertThatCode(() -> operations.block(operator, narrow, 900, null, "198.51.100.1", Mode.DRY_RUN))
                    .as(narrow).doesNotThrowAnyException();
        }
        grantOnly(Permissions.MANAGE_PROTECTION);
        assertThatCode(() -> operations.block(operator, "10.0.0.0/7", 900, null, "198.51.100.1", Mode.APPLY))
                .doesNotThrowAnyException();
        verify(blocklist).block("10.0.0.0/7", 900, "manual", true);
    }

    /**
     * Without {@code MANAGE_PROTECTION}, the ranges in force together cover at most a sixteenth of each family:
     * sixteen {@code /8}s side by side are allowed, a seventeenth is refused; a range inside one already blocked
     * adds nothing.
     */
    @Test
    void theShareOfAddressesBlockedTogetherIsCapped() {
        List<IpBlocklist.Entry> sixteen = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            sixteen.add(new IpBlocklist.Entry((20 + i) + ".0.0.0/8", "x", 0, false));
        }
        when(blocklist.list()).thenReturn(sixteen);
        assertThatThrownBy(() -> operations.block(operator, "60.0.0.0/8", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "protection.coverage-too-wide")
                .hasFieldOrPropertyWithValue("kind", OperationException.Kind.FORBIDDEN)
                .hasMessageContaining("MANAGE_PROTECTION");
        assertThatCode(() -> operations.block(operator, "20.1.0.0/16", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .as("inside a /8 already blocked").doesNotThrowAnyException();
        assertThatCode(() -> operations.block(operator, "60.0.0.7", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .as("one more address").doesNotThrowAnyException();
        assertThatCode(() -> operations.block(operator, "2001:db8::/16", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .as("the other family has its own share").doesNotThrowAnyException();
        grantOnly(Permissions.MANAGE_PROTECTION);
        assertThatCode(() -> operations.block(operator, "60.0.0.0/8", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .doesNotThrowAnyException();

        assertThat(ProtectionOperations.coverage(List.of("10.0.0.0/8", "10.0.0.0/8", "::ffff:10.0.0.0/104",
                "10.1.0.0/16"), true)).isEqualTo(1.0 / 256);
        assertThat(ProtectionOperations.coverage(List.of("2001:db8::/16", "not an address"), false))
                .isEqualTo(1.0 / 65536);
    }

    @Test
    void theNumberOfBlocksInForceIsCapped() {
        List<IpBlocklist.Entry> full = new ArrayList<>();
        for (int i = 0; i < ProtectionOperations.MAX_BLOCKS; i++) {
            full.add(new IpBlocklist.Entry("10." + (i / 65536) + "." + (i / 256 % 256) + "." + (i % 256), "x", 0,
                    true));
        }
        List<IpBlocklist.Entry> automatic = full.stream()
                .map(entry -> new IpBlocklist.Entry(entry.ip(), "rate-limit", 0, false)).toList();
        when(blocklist.list()).thenReturn(automatic);
        assertThatCode(() -> operations.block(operator, "203.0.113.7", 900, null, "198.51.100.1", Mode.DRY_RUN))
                .as("automatic blocks (an attack in progress) never use up the manual ones")
                .doesNotThrowAnyException();
        when(blocklist.list()).thenReturn(full);
        assertThatThrownBy(() -> operations.block(operator, "203.0.113.7", 900, null, "198.51.100.1", Mode.APPLY))
                .isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "protection.too-many-blocks");
        assertThatCode(() -> operations.block(operator, "10.0.0.1", 900, null, "198.51.100.1", Mode.APPLY))
                .as("re-blocking one in force replaces it").doesNotThrowAnyException();

        List<IpBlocklist.Entry> ranges = new ArrayList<>();
        for (int i = 0; i < ProtectionOperations.MAX_RANGES; i++) {
            ranges.add(new IpBlocklist.Entry("10." + (i / 256) + "." + (i % 256) + ".0/24", "x", 0, true));
        }
        when(blocklist.list()).thenReturn(ranges);
        assertThatThrownBy(() -> operations.block(operator, "203.0.113.0/24", 900, null, "198.51.100.1",
                Mode.APPLY)).isInstanceOf(OperationException.class)
                .hasFieldOrPropertyWithValue("code", "protection.too-many-blocks");
        assertThatCode(() -> operations.block(operator, "203.0.113.7", 900, null, "198.51.100.1", Mode.APPLY))
                .as("an address is not a range").doesNotThrowAnyException();
        verify(blocklist, never()).block(eq("203.0.113.0/24"), anyLong(), anyString(), anyBoolean());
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
        when(blocklist.list()).thenReturn(List.of(new IpBlocklist.Entry("203.0.113.7", "x", 0, true)));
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
        calls.put("blocks", () -> operations.blocks(operator));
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
                () -> operations.blocks(siteManager),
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
}
