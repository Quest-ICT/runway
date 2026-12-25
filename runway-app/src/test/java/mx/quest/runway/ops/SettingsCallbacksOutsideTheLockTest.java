package mx.quest.runway.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.event.HostWriteScope;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.platform.KernelSettingsOperations;
import mx.quest.runway.ops.plugins.PluginOperations;
import mx.quest.runway.ops.plugins.SitePluginOperations;
import mx.quest.runway.ops.users.SiteUserAuthorityRules;
import mx.quest.runway.platform.HostSettings;
import mx.quest.runway.platform.KernelSettingsService;
import mx.quest.runway.plugin.PluginAdminService;
import mx.quest.runway.plugin.PluginDescriptor;
import mx.quest.runway.plugin.PluginSettingsService;
import mx.quest.runway.plugin.SitePluginConfigService;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.widget.WidgetInstanceConfigService;
import mx.quest.runway.widget.WidgetInstanceDiscovery;
import mx.quest.runway.widget.WidgetSettingsCatalog;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.context.support.StaticMessageSource;

/**
 * What a settings write publishes reaches the plugins after the operation's lock is released, for every settings
 * operation: a slow callback must not stall the other sites' saves, and one that waits for a thread which saves
 * settings must not deadlock. The services here publish the way the event bridge does
 * ({@link HostWriteScope#dispatch}) from inside the write, and the callback notes whether the lock is held.
 */
class SettingsCallbacksOutsideTheLockTest {

    private static final PluginDescriptor PLUGIN = PluginDescriptor.read(new ByteArrayInputStream("""
            id: demo
            version: 1.0.0
            settings: [{key: k, type: string}]
            siteSettings: [{key: k, type: string}]
            """.getBytes(StandardCharsets.UTF_8)));

    private final Caller caller = Caller.person(new RunwayUserDetails(new User("app-master", "root", "-", "Root", "",
            true, true, Realm.APPLICATION, Set.of(Roles.SYSTEM_SUPERADMIN), List.of())), null);
    private final List<Boolean> heldInCallback = new ArrayList<>();
    private Object operations;

    /** A service write that publishes: the write itself runs under the lock, the callback must not. */
    private <T> Answer<T> publishing(T result) {
        return invocation -> {
            assertThat(Thread.holdsLock(operations)).as("the write runs under the lock").isTrue();
            HostWriteScope.dispatch(() -> heldInCallback.add(Thread.holdsLock(operations)));
            return result;
        };
    }

    private void assertCalledBackWithoutTheLock(Runnable... writes) {
        for (Runnable write : writes) {
            heldInCallback.clear();
            write.run();
            assertThat(heldInCallback).as("one callback, after the lock").containsExactly(false);
        }
    }

    @Test
    void aSitesPluginAndWidgetSettings() {
        PluginAdminService plugins = mock(PluginAdminService.class);
        when(plugins.descriptor("demo")).thenReturn(Optional.of(PLUGIN));
        SiteUserAuthorityRules rules = mock(SiteUserAuthorityRules.class);
        when(rules.isSiteAdmin(any(), any())).thenReturn(true);
        SitePluginConfigService config = mock(SitePluginConfigService.class);
        when(config.change(any(), any(), any(), any(), anyBoolean())).thenAnswer(publishing(List.<String>of()));
        WidgetSettingsCatalog catalog = mock(WidgetSettingsCatalog.class);
        when(catalog.schemaFor("feed")).thenReturn(PLUGIN.siteSettings());
        WidgetInstanceConfigService widgets = mock(WidgetInstanceConfigService.class);
        when(widgets.change(any(), any(), any(), any(), any(), anyBoolean())).thenAnswer(publishing(List.<String>of()));
        SitePluginOperations ops = new SitePluginOperations(mock(OperationGuard.class), rules, plugins, config,
                mock(PermissionCatalog.class), mock(WidgetInstanceDiscovery.class), catalog, widgets,
                mock(SiteLogService.class), new StaticMessageSource());
        operations = ops;

        Map<String, String> change = Map.of("k", "v");
        assertCalledBackWithoutTheLock(
                () -> ops.updateSettings(caller, "acme", "demo", change, Mode.APPLY),
                () -> ops.saveSettingsForm(caller, "acme", "demo", change),
                () -> ops.updateWidget(caller, "acme", "feed", "main", change, Mode.APPLY),
                () -> ops.saveWidgetForm(caller, "acme", "feed", "main", change));
    }

    @Test
    void aPluginsAppLevelSettings() {
        PluginAdminService plugins = mock(PluginAdminService.class);
        when(plugins.descriptor("demo")).thenReturn(Optional.of(PLUGIN));
        PluginSettingsService settings = mock(PluginSettingsService.class);
        when(settings.change(any(), any(), any(), anyBoolean())).thenAnswer(publishing(List.<String>of()));
        PluginOperations ops = new PluginOperations(mock(OperationGuard.class), plugins, settings,
                mock(PermissionCatalog.class), mock(AppActivityLog.class),
                new StaticMessageSource());
        operations = ops;

        assertCalledBackWithoutTheLock(
                () -> ops.updateSettings(caller, "demo", Map.of("k", "v"), Mode.APPLY),
                () -> ops.saveSettingsForm(caller, "demo", Map.of("k", "v")));
    }

    @Test
    void theKernelSettings() {
        KernelSettingsService settings = mock(KernelSettingsService.class);
        when(settings.changeNamed(any(), anyBoolean())).thenAnswer(publishing(List.<String>of()));
        when(settings.change(any(), anyBoolean())).thenAnswer(publishing(List.<String>of()));
        when(settings.adopt(any(), anyBoolean())).thenAnswer(publishing(KernelSettingsService.Adopted.STORED));
        HostSettings host = mock(HostSettings.class);
        when(host.origin(any())).thenReturn(Optional.empty());
        KernelSettingsOperations ops = new KernelSettingsOperations(mock(OperationGuard.class), settings, host,
                mock(AppActivityLog.class), new StaticMessageSource());
        operations = ops;

        assertCalledBackWithoutTheLock(
                () -> ops.update(caller, Map.of("runway.csp.mode", "off"), Mode.APPLY),
                () -> ops.saveScreen(caller, "server", Map.of("runway.csp.mode", "off")));
        when(host.setOnHost("runway.csp.mode")).thenReturn(true);
        assertCalledBackWithoutTheLock(() -> ops.adopt(caller, "runway.csp.mode", Mode.APPLY));
    }
}
