package mx.quest.runway.recovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.mail.MessagingException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import mx.quest.runway.console.OperatorMessageSource;
import mx.quest.runway.mail.PlatformMailer;
import mx.quest.runway.recovery.PasswordRecoveryService.ResetOutcome;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * The recovery engine's behaviour: non-enumerating email lookup (app + tenant scopes), send via the platform
 * mailer, realm/site-scoped reset, single use, and the guards (mail unconfigured, disabled account). Stores are
 * mocked; the token store is real (temp dir); the mailer is captured.
 */
class PasswordRecoveryServiceTest {

    private static final Function<String, String> LINK = token -> "https://host/reset?token=" + token;
    private static final Locale EN = Locale.ENGLISH;

    private AppUserStore appUsers;
    private SiteUserStore siteUsers;
    private TenantMasterStore tenantMasters;
    private RecoveryTokenStore tokens;
    private PlatformMailer mailer;
    private PasswordRecoveryService service;
    private OperatorMessageSource messages;

    private static final PasswordEncoder ENCODER = new PasswordEncoder() {
        @Override public String encode(CharSequence raw) {
            return "ENC:" + raw;
        }

        @Override public boolean matches(CharSequence raw, String encoded) {
            return encoded.equals("ENC:" + raw);
        }
    };

    private static User user(String principalId, String username, String email, boolean enabled, Realm realm) {
        return new User(principalId, username, "ENC:old", username, email, enabled, false, realm, Set.of(), List.of());
    }

    @BeforeEach
    void setUp(@TempDir Path root) {
        appUsers = Mockito.mock(AppUserStore.class);
        siteUsers = Mockito.mock(SiteUserStore.class);
        tenantMasters = Mockito.mock(TenantMasterStore.class);
        mailer = Mockito.mock(PlatformMailer.class);
        when(mailer.isConfigured()).thenReturn(true);

        StorageProperties props = new StorageProperties();
        props.setExternal(root.resolve("external"));
        props.setSites(root.resolve("external").resolve("sites"));
        tokens = new RecoveryTokenStore(StorageLayout.from(props), new YamlStore());

        messages = Mockito.mock(OperatorMessageSource.class);
        // Resolve every key to its default (3rd arg) — so the emailed body carries the real link text.
        when(messages.getMessage(anyString(), any(), anyString(), any(Locale.class)))
                .thenAnswer(inv -> inv.getArgument(2));

        records.clear();
        when(appUsers.update(anyString(), any())).thenAnswer(inv -> update(inv.getArgument(0), inv.getArgument(1), false));
        when(siteUsers.update(eq("acme"), anyString(), any()))
                .thenAnswer(inv -> update(inv.getArgument(1), inv.getArgument(2), false));
        when(tenantMasters.update(anyString(), any()))
                .thenAnswer(inv -> update(inv.getArgument(0), inv.getArgument(1), true));
        service = new PasswordRecoveryService(appUsers, siteUsers, tenantMasters, tokens, mailer, ENCODER, messages);
    }

    /** The accounts the mocked stores hold, by principal id; a superadmin has the master flag. */
    private final java.util.Map<String, User> records = new java.util.HashMap<>();

    private void stored(User user) {
        records.put(user.principalId(), user);
    }

    private java.util.Optional<User> update(String id, java.util.function.UnaryOperator<User> change, boolean master) {
        User user = records.get(id);
        if (user == null || user.master() != master) {
            return java.util.Optional.empty();
        }
        records.put(id, change.apply(user));
        return java.util.Optional.of(records.get(id));
    }

    // --- Request --------------------------------------------------------------------------------------

    @Test
    void requestAppEmailsAMatchingUserWithTheLink() throws MessagingException {
        when(appUsers.list()).thenReturn(List.of(user("u1", "admin", "boss@corp.com", true, Realm.APPLICATION)));

        service.requestApp("BOSS@corp.com", "Runway", LINK, EN); // case-insensitive match

        ArgumentCaptor<String> to = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(mailer).send(to.capture(), anyString(), body.capture());
        assertEquals("boss@corp.com", to.getValue(), "the link is sent to the account's recovery email");
        assertTrue(body.getValue().contains("reset?token="), "the email carries the reset link");
    }

    @Test
    void requestAppSendsNothingWhenNoEmailMatches() throws MessagingException {
        when(appUsers.list()).thenReturn(List.of(user("u1", "admin", "boss@corp.com", true, Realm.APPLICATION)));
        service.requestApp("nobody@nowhere.com", "Runway", LINK, EN);
        verify(mailer, never()).send(any(), any(), any());
    }

    @Test
    void requestSendsNothingWhenMailIsNotConfigured() throws MessagingException {
        when(mailer.isConfigured()).thenReturn(false);
        when(appUsers.list()).thenReturn(List.of(user("u1", "admin", "boss@corp.com", true, Realm.APPLICATION)));
        service.requestApp("boss@corp.com", "Runway", LINK, EN);
        verify(mailer, never()).send(any(), any(), any());
    }

    @Test
    void aDisabledAccountIsNeverEmailed() throws MessagingException {
        when(appUsers.list()).thenReturn(List.of(user("u1", "admin", "boss@corp.com", false, Realm.APPLICATION)));
        service.requestApp("boss@corp.com", "Runway", LINK, EN);
        verify(mailer, never()).send(any(), any(), any());
    }

    @Test
    void requestTenantCoversSubUsersAndAssignedMasters() throws MessagingException {
        when(siteUsers.list("acme")).thenReturn(List.of(user("s1", "editor", "ed@acme.com", true, Realm.TENANT)));
        when(tenantMasters.assignedTo("acme")).thenReturn(List.of());
        service.requestTenant("acme", "ed@acme.com", "Acme", LINK, EN);
        verify(mailer).send(eq("ed@acme.com"), anyString(), anyString());
    }

    // --- Reset ----------------------------------------------------------------------------------------

    @Test
    void resetAppSetsTheNewPasswordAndConsumesTheToken() {
        User u = user("u1", "admin", "boss@corp.com", true, Realm.APPLICATION);
        stored(u);
        String token = tokens.issue(Realm.APPLICATION, null, "u1", "admin", false,
                PasswordRecoveryService.TOKEN_TTL, System.currentTimeMillis());

        assertEquals(ResetOutcome.OK, service.resetApp(token, "brand-new-pass"));

        assertEquals("ENC:brand-new-pass", records.get("u1").passwordHash(), "the new password is encoded + stored");
        // Single use: a second redeem fails.
        assertEquals(ResetOutcome.INVALID_TOKEN, service.resetApp(token, "again-1234"));
    }

    @Test
    void anApplicationTokenCannotResetInTheTenantRealm() {
        String appToken = tokens.issue(Realm.APPLICATION, null, "u1", "admin", false,
                PasswordRecoveryService.TOKEN_TTL, System.currentTimeMillis());
        assertEquals(ResetOutcome.INVALID_TOKEN, service.resetTenant(appToken, "acme", "brand-new-pass"),
                "an app grant is never honoured on a tenant reset");
        // And it was NOT consumed by the rejected cross-realm attempt.
        assertTrue(service.validateApp(appToken).isPresent(), "the rejected attempt did not consume the app grant");
    }

    @Test
    void aTenantTokenIsHonouredOnlyOnItsOwnSite() {
        User u = user("s1", "editor", "ed@acme.com", true, Realm.TENANT);
        stored(u);
        String token = tokens.issue(Realm.TENANT, "acme", "s1", "editor", false,
                PasswordRecoveryService.TOKEN_TTL, System.currentTimeMillis());

        assertEquals(ResetOutcome.INVALID_TOKEN, service.resetTenant(token, "other-site", "brand-new-pass"),
                "a grant for site 'acme' cannot reset on another site's host");
        assertEquals(ResetOutcome.OK, service.resetTenant(token, "acme", "brand-new-pass"));
        assertEquals("ENC:brand-new-pass", records.get("s1").passwordHash());
    }

    @Test
    void aTenantResetFallsBackToAnAssignedMaster() {
        User master = new User("m1", "owner", "ENC:old", "owner", "owner@acme.com", true, true, Realm.TENANT, Set.of(),
                List.of("acme"));
        records.put("m1", master); // not a sub-user
        String token = tokens.issue(Realm.TENANT, "acme", "m1", "owner", true,
                PasswordRecoveryService.TOKEN_TTL, System.currentTimeMillis());

        assertEquals(ResetOutcome.OK, service.resetTenant(token, "acme", "brand-new-pass"));
        assertEquals("ENC:brand-new-pass", records.get("m1").passwordHash());
    }

    @Test
    void aLinkDoesNotReachAnAccountSuspendedDeletedOrTakenOffTheSiteSinceItWasSent() {
        stored(user("u1", "admin", "boss@corp.com", false, Realm.APPLICATION));
        assertEquals(ResetOutcome.ACCOUNT_UNAVAILABLE, service.resetApp(link("u1", null), "brand-new-pass"));
        assertEquals("ENC:old", records.get("u1").passwordHash());
        assertEquals(ResetOutcome.ACCOUNT_UNAVAILABLE, service.resetApp(link("gone", null), "brand-new-pass"));
        assertTrue(!records.containsKey("gone"), "nobody is created");
        records.put("m1", new User("m1", "owner", "ENC:old", "owner", "owner@acme.com", true, true, Realm.TENANT,
                Set.of(), List.of("other")));
        assertEquals(ResetOutcome.ACCOUNT_UNAVAILABLE, service.resetTenant(link("m1", "acme"), "acme", "brand-new-pass"));
        assertEquals("ENC:old", records.get("m1").passwordHash());
    }

    private String link(String principalId, String site) {
        return tokens.issue(site == null ? Realm.APPLICATION : Realm.TENANT, site, principalId, principalId,
                records.get(principalId) != null && records.get(principalId).master(),
                PasswordRecoveryService.TOKEN_TTL, System.currentTimeMillis());
    }

    // --- The application superadmin after a change of the mail account ---------------------------------

    /** A service that knows the pinned superadmin ({@code u1}) and the platform settings. */
    private PasswordRecoveryService pinned(mx.quest.runway.platform.PlatformSettingsStore platform,
                                           mx.quest.runway.log.AppActivityLog activity) {
        var security = new mx.quest.runway.security.RunwaySecurityProperties();
        security.setAppMasterId("u1");
        return new PasswordRecoveryService(appUsers, siteUsers, tenantMasters, tokens, mailer, ENCODER, messages,
                activity, null, platform, security);
    }

    @Test
    void theSuperadminGetsNoLinkWhileTheMailAccountAwaitsThemButOthersDo() throws MessagingException {
        var platform = Mockito.mock(mx.quest.runway.platform.PlatformSettingsStore.class);
        var activity = Mockito.mock(mx.quest.runway.log.AppActivityLog.class);
        when(platform.get()).thenReturn(mx.quest.runway.platform.PlatformSettings.EMPTY.withMailChangedBy("api:x"));
        when(appUsers.list()).thenReturn(List.of(user("u1", "root", "boss@corp.com", true, Realm.APPLICATION),
                user("u2", "other", "boss@corp.com", true, Realm.APPLICATION)));

        pinned(platform, activity).requestApp("boss@corp.com", "Runway", LINK, EN);
        verify(mailer).send(eq("boss@corp.com"), anyString(), org.mockito.ArgumentMatchers.contains("\"other\""));
        verify(mailer, never()).send(anyString(), anyString(), org.mockito.ArgumentMatchers.contains("\"root\""));
        verify(activity).record(eq("root"), eq("recovery.requested"),
                org.mockito.ArgumentMatchers.contains("awaits the superadmin"));

        when(platform.get()).thenReturn(mx.quest.runway.platform.PlatformSettings.EMPTY);
        pinned(platform, activity).requestApp("boss@corp.com", "Runway", LINK, EN);
        verify(mailer).send(anyString(), anyString(), org.mockito.ArgumentMatchers.contains("\"root\""));
    }

    @Test
    void aMailAccountChangedWhileTheLinkIsIssuedStopsItToo() throws MessagingException {
        var platform = Mockito.mock(mx.quest.runway.platform.PlatformSettingsStore.class);
        when(platform.get()).thenReturn(mx.quest.runway.platform.PlatformSettings.EMPTY)
                .thenReturn(mx.quest.runway.platform.PlatformSettings.EMPTY.withMailChangedBy("api:x"));
        when(appUsers.list()).thenReturn(List.of(user("u1", "root", "boss@corp.com", true, Realm.APPLICATION)));
        pinned(platform, null).requestApp("boss@corp.com", "Runway", LINK, EN);
        verify(mailer, never()).send(any(), any(), any());
        assertEquals(0, tokens.revokeAll(), "the grant made in between is not left behind");
    }

    // --- Audit ----------------------------------------------------------------------------------------

    private PasswordRecoveryService audited(mx.quest.runway.log.AppActivityLog activity,
                                            mx.quest.runway.log.SiteLogService siteLog) {
        return new PasswordRecoveryService(appUsers, siteUsers, tenantMasters, tokens, mailer, ENCODER, messages,
                activity, siteLog, null, null);
    }

    @Test
    void anIssuedAppLinkIsJournaledWithoutTheTokenOrTheTypedAddress() throws MessagingException {
        var activity = Mockito.mock(mx.quest.runway.log.AppActivityLog.class);
        var siteLog = Mockito.mock(mx.quest.runway.log.SiteLogService.class);
        when(appUsers.list()).thenReturn(List.of(user("u1", "admin", "boss@corp.com", true, Realm.APPLICATION)));

        audited(activity, siteLog).requestApp("boss@corp.com", "Runway", LINK, EN);

        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(activity).record(eq("admin"), eq("recovery.requested"), detail.capture());
        assertTrue(!detail.getValue().contains("token") && !detail.getValue().contains("boss@corp.com"),
                "no token, link or address in the journal: " + detail.getValue());
        verify(siteLog, never()).audit(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void anUnmatchedRequestJournalsNothing() {
        var activity = Mockito.mock(mx.quest.runway.log.AppActivityLog.class);
        when(appUsers.list()).thenReturn(List.of(user("u1", "admin", "boss@corp.com", true, Realm.APPLICATION)));
        audited(activity, null).requestApp("attacker-typed@evil.test", "Runway", LINK, EN);
        verify(activity, never()).record(anyString(), anyString(), anyString());
    }

    @Test
    void aFailedSendIsStillJournaledAsRequested() throws MessagingException {
        var activity = Mockito.mock(mx.quest.runway.log.AppActivityLog.class);
        when(appUsers.list()).thenReturn(List.of(user("u1", "admin", "boss@corp.com", true, Realm.APPLICATION)));
        Mockito.doThrow(new MessagingException("smtp down")).when(mailer).send(anyString(), anyString(), anyString());
        audited(activity, null).requestApp("boss@corp.com", "Runway", LINK, EN);
        verify(activity).record(eq("admin"), eq("recovery.requested"),
                org.mockito.ArgumentMatchers.contains("mail failed"));
    }

    @Test
    void aTenantLinkIsJournaledToThatSiteOnly() {
        var activity = Mockito.mock(mx.quest.runway.log.AppActivityLog.class);
        var siteLog = Mockito.mock(mx.quest.runway.log.SiteLogService.class);
        when(siteUsers.list("acme")).thenReturn(List.of(user("s1", "editor", "ed@acme.com", true, Realm.TENANT)));
        when(tenantMasters.assignedTo("acme")).thenReturn(List.of());

        audited(activity, siteLog).requestTenant("acme", "ed@acme.com", "Acme", LINK, EN);

        verify(siteLog).audit(eq("acme"), eq("editor"), eq("recovery.requested"), anyString());
        verify(activity, never()).record(anyString(), anyString(), anyString());
    }

    @Test
    void aCompletedResetIsJournaledButAFailedOneIsNot() {
        var activity = Mockito.mock(mx.quest.runway.log.AppActivityLog.class);
        PasswordRecoveryService svc = audited(activity, null);
        User u = user("u1", "admin", "boss@corp.com", true, Realm.APPLICATION);
        stored(u);

        assertEquals(ResetOutcome.INVALID_TOKEN, svc.resetApp("bogus", "N3w-Passw0rd!"));
        verify(activity, never()).record(anyString(), anyString(), anyString());

        String token = tokens.issue(Realm.APPLICATION, null, "u1", "admin", false,
                PasswordRecoveryService.TOKEN_TTL, System.currentTimeMillis());
        assertEquals(ResetOutcome.OK, svc.resetApp(token, "N3w-Passw0rd!"));
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(activity).record(eq("admin"), eq("recovery.completed"), detail.capture());
        assertTrue(!detail.getValue().contains("N3w-Passw0rd!") && !detail.getValue().contains(token),
                "neither the password nor the token is journaled");
    }

    @Test
    void aCompletedTenantResetIsJournaledToItsSite() {
        var siteLog = Mockito.mock(mx.quest.runway.log.SiteLogService.class);
        stored(user("s1", "editor", "ed@acme.com", true, Realm.TENANT));
        String token = tokens.issue(Realm.TENANT, "acme", "s1", "editor", false,
                PasswordRecoveryService.TOKEN_TTL, System.currentTimeMillis());
        assertEquals(ResetOutcome.OK, audited(null, siteLog).resetTenant(token, "acme", "N3w-Passw0rd!"));
        verify(siteLog).audit(eq("acme"), eq("editor"), eq("recovery.completed"), anyString());
    }
}
