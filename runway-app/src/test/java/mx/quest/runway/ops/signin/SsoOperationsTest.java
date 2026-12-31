package mx.quest.runway.ops.signin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import mx.quest.runway.authz.AuthorizationAdminService;
import mx.quest.runway.twofactor.ClusterGuard;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.users.PlatformUserAuthorityRules;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.sso.OidcClient;
import mx.quest.runway.sso.SsoSecrets;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettings.Provider;
import mx.quest.runway.sso.SsoSettings.Use;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.StorageProperties;
import mx.quest.runway.storage.YamlStore;

/** What can still be done about a provider on a server without its secret key, or whose settings cannot be read. */
class SsoOperationsTest {

    @TempDir
    private Path external;
    private SsoSettingsStore settings;
    private SsoOperations operations;
    private final Caller caller = mock(Caller.Person.class);

    @BeforeEach
    void setUp() {
        StorageProperties props = new StorageProperties();
        props.setExternal(external);
        settings = new SsoSettingsStore(StorageLayout.from(props), new YamlStore(),
                new StaticListableBeanFactory().getBeanProvider(ClusterGuard.class));
        SsoSecrets noKey = mock(SsoSecrets.class);
        when(noKey.available()).thenReturn(false);
        when(noKey.clientSecret(any())).thenReturn(java.util.Optional.empty());
        OperationGuard guard = mock(OperationGuard.class);
        when(guard.mayListSites(any())).thenReturn(true);
        operations = new SsoOperations(guard, mock(PlatformUserAuthorityRules.class), mock(AuthorizationAdminService.class),
                settings, noKey, mock(OidcClient.class), mock(SiteStore.class), mock(AppActivityLog.class));
        settings.change(now -> new SsoSettings(List.of(new Provider("idp", "Name", "https://login.example.com", "client",
                "sealed elsewhere", true, false, List.of(new Use("acme", true, true, null, false))))));
    }

    private static final Patch<String> KEEP = Patch.keep();

    private SsoOperations.ProviderView save(String id, Patch<String> issuer, Patch<String> secret, boolean enabled) {
        return operations.save(caller, id, KEEP, issuer, KEEP, secret, Patch.of(enabled), Patch.keep(), Mode.APPLY);
    }

    private static void refused(ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(OperationException.class,
                refusal -> assertThat(refusal.code()).isEqualTo(code));
    }

    @Test
    void withoutTheKeyAProviderIsSwitchedOffAndThePasswordsAreBack() {
        assertThat(settings.current().requiredOn("acme")).isTrue();
        assertThat(save("idp", KEEP, KEEP, false).enabled()).isFalse();
        assertThat(settings.current().requiredOn("acme")).isFalse();
        assertThat(settings.current().provider("idp").orElseThrow().clientSecret()).isEqualTo("sealed elsewhere");
    }

    @Test
    void withoutTheKeyNothingThatNeedsASecretIsSaved() {
        refused(() -> save("idp", KEEP, Patch.of("typed"), true), "sso.no-key");
        refused(() -> save("idp", Patch.of("https://other.example.com"), KEEP, true), "sso.no-key");
        refused(() -> operations.add(caller, "new", "New", "https://new.example.com", "c", "typed", false, Mode.APPLY),
                "sso.no-key");
        assertThat(settings.current().providers()).singleElement().satisfies(p ->
                assertThat(p.issuer()).isEqualTo("https://login.example.com"));
    }

    @Test
    void aFileThatCannotBeReadIsNeverTakenForNoProviders() throws Exception {
        Files.writeString(external.resolve(SsoSettingsStore.FILE), "providers: {{{ damaged");
        refused(() -> operations.list(caller), "sso.not-stored");
        refused(() -> operations.get(caller, "idp"), "sso.not-stored");
        refused(() -> operations.check(caller, "idp"), "sso.not-stored");
        for (Mode mode : List.of(Mode.APPLY, Mode.DRY_RUN)) {
            refused(() -> operations.remove(caller, "idp", mode), "sso.not-stored");
            refused(() -> operations.save(caller, "idp", KEEP, KEEP, KEEP, KEEP, Patch.of(false), Patch.keep(), mode),
                    "sso.not-stored");
            refused(() -> operations.use(caller, "idp", null, true, false, null, false, mode), "sso.not-stored");
        }
    }
}
