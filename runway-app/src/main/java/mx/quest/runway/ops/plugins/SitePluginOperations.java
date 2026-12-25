package mx.quest.runway.ops.plugins;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.users.SiteUserAuthorityRules;
import mx.quest.runway.plugin.PluginAdminService;
import mx.quest.runway.plugin.PluginDescriptor;
import mx.quest.runway.plugin.PluginSettingDef;
import mx.quest.runway.plugin.SettingSubmission;
import mx.quest.runway.plugin.SettingValidationException;
import mx.quest.runway.plugin.SitePluginConfigService;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.widget.WidgetInstanceConfigService;
import mx.quest.runway.widget.WidgetInstanceDiscovery;
import mx.quest.runway.widget.WidgetSettingsCatalog;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Service;

/**
 * One site's plugin settings ({@code siteSettings:} of each plugin) and its widget instances' settings. Shared by
 * the site console and the admin API; each operation acts on the caller's own site only and checks the caller
 * itself. Both apply <b>at once</b>, without a restart.
 *
 * <p><b>Who.</b> A plugin's site settings need its site-realm {@code <id>|settings} permission when it declares one,
 * else the site's administrator power: for a person the site's superadmin or an {@code ADMIN}-tier user, as on the
 * console; for a token {@code MANAGE_ROLES}, which only such an issuer can put on it. Reading them also accepts
 * {@code READ_SITE_SETTINGS}. Widget settings need {@code CONFIGURE_SITE}, as on the console; reading also accepts
 * {@code READ_SITE_SETTINGS}.
 *
 * <p>Applied changes are written to the site's audit log: {@code plugin.settings-changed} (as the console's) and
 * {@code widget.settings-changed} (new: the console's widget save wrote none).
 *
 * <p>Every settings write is {@code synchronized}: a change of some keys reads the stored values, merges and saves the
 * whole set, so two changes at the same moment run one after the other and the second keeps the first one's keys
 * (the site plugin and widget settings are rare operator writes; one node's lock is the scope).
 */
@Service
public class SitePluginOperations {

    /** The audit action for a widget instance's settings. */
    public static final String WIDGET_CHANGED = "widget.settings-changed";

    private final OperationGuard guard;
    private final SiteUserAuthorityRules rules;
    private final PluginAdminService plugins;
    private final SitePluginConfigService config;
    private final PermissionCatalog catalog;
    private final WidgetInstanceDiscovery discovery;
    private final WidgetSettingsCatalog widgetCatalog;
    private final WidgetInstanceConfigService widgets;
    private final SiteLogService siteLog;
    private final MessageSource messages;

    public SitePluginOperations(OperationGuard guard, SiteUserAuthorityRules rules, PluginAdminService plugins,
                                SitePluginConfigService config, PermissionCatalog catalog,
                                WidgetInstanceDiscovery discovery, WidgetSettingsCatalog widgetCatalog,
                                WidgetInstanceConfigService widgets, SiteLogService siteLog,
                                @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.guard = guard;
        this.rules = rules;
        this.plugins = plugins;
        this.config = config;
        this.catalog = catalog;
        this.discovery = discovery;
        this.widgetCatalog = widgetCatalog;
        this.widgets = widgets;
        this.siteLog = siteLog;
        this.messages = messages;
    }

    // ---- plugin site settings ------------------------------------------------------------------------------

    /** A plugin's settings for the site. */
    public SitePluginSettings settings(Caller caller, String siteId, String pluginId) {
        guard.requireSite(caller, siteId);
        Permission declared = declared(pluginId);
        if (!(declared != null && guard.may(caller, declared)) && !guard.may(caller, Permissions.READ_SITE_SETTINGS)
                && !rules.isSiteAdmin(caller, siteId)) {
            throw forbidden(declared, true);
        }
        List<PluginSettingDef> schema = descriptor(pluginId).siteSettings();
        return new SitePluginSettings(pluginId, SettingsForms.views(config.render(siteId, pluginId, schema),
                messages), List.of(), false);
    }

    /**
     * Changes the named settings of a plugin for the site; the others keep their value. {@code null} returns a
     * setting to its default; for a secret, a value sets it and {@code null} keeps it while every setting it is bound
     * to keeps its value (else it is dropped and listed). Applies at once. A dry run makes every check a save makes,
     * lists the secrets a save would drop, and saves nothing.
     */
    public SitePluginSettings updateSettings(Caller caller, String siteId, String pluginId,
                                             Map<String, String> changes, Mode mode) {
        // Plugin callbacks run when the scope closes, after the lock: never under it.
        try (mx.quest.runway.event.HostWriteScope scope = mx.quest.runway.event.HostWriteScope.enter()) {
            return updateSettingsLocked(caller, siteId, pluginId, changes, mode);
        }
    }

    private synchronized SitePluginSettings updateSettingsLocked(Caller caller,
                                                                 String siteId,
                                                                 String pluginId,
                                                                 Map<String, String> changes,
                                                                 Mode mode) {
        requireSettingsWriter(caller, siteId, pluginId);
        List<PluginSettingDef> schema = descriptor(pluginId).siteSettings();
        return save(caller, siteId, pluginId, schema, SettingsForms.named(schema, changes), mode);
    }

    /** Saves the site console's form as submitted (every key; blank: the default, or a kept secret). */
    public SitePluginSettings saveSettingsForm(Caller caller, String siteId, String pluginId,
                                               Map<String, String> submitted) {
        // Plugin callbacks run when the scope closes, after the lock: never under it.
        try (mx.quest.runway.event.HostWriteScope scope = mx.quest.runway.event.HostWriteScope.enter()) {
            return saveSettingsFormLocked(caller, siteId, pluginId, submitted);
        }
    }

    private synchronized SitePluginSettings saveSettingsFormLocked(Caller caller,
                                                                   String siteId,
                                                                   String pluginId,
                                                                   Map<String, String> submitted) {
        requireSettingsWriter(caller, siteId, pluginId);
        return save(caller, siteId, pluginId, descriptor(pluginId).siteSettings(),
                SettingSubmission.form(submitted), Mode.APPLY);
    }

    private SitePluginSettings save(Caller caller, String siteId, String pluginId, List<PluginSettingDef> schema,
                                    SettingSubmission submission, Mode mode) {
        List<String> dropped;
        try {
            dropped = config.change(siteId, pluginId, schema, submission, mode.applies());
        } catch (SettingValidationException invalid) {
            throw SettingsForms.refusal(invalid);
        }
        if (mode.applies()) {
            // Only WHICH plugin changed is recorded, never the values (a setting may be a secret).
            siteLog.auditNow(siteId, caller.auditActor(), "plugin.settings-changed", caller.withAuditDetail(
                    dropped.isEmpty() ? pluginId : pluginId + " (cleared " + String.join(", ", dropped) + ")"));
        }
        return new SitePluginSettings(pluginId, SettingsForms.views(config.render(siteId, pluginId, schema),
                messages), List.copyOf(dropped), mode.applies());
    }

    private void requireSettingsWriter(Caller caller, String siteId, String pluginId) {
        guard.requireSite(caller, siteId);
        Permission declared = declared(pluginId);
        if (!(declared != null && guard.may(caller, declared)) && !rules.isSiteAdmin(caller, siteId)) {
            throw forbidden(declared, false);
        }
    }

    private Permission declared(String pluginId) {
        if (!PathSafety.isSafeId(pluginId)) {
            throw pluginNotFound(pluginId);
        }
        return catalog.find(PathSafety.compoundKey(pluginId, "settings"))
                .filter(permission -> permission.realm() == Realm.TENANT).orElse(null);
    }

    private static OperationException forbidden(Permission declared, boolean read) {
        String admin = "the site's administrator power (for a token: `MANAGE_ROLES`)";
        String keys = (declared != null ? declared.key() + " or " : "") + (read ? "READ_SITE_SETTINGS or " : "")
                + admin;
        return new OperationException(Kind.FORBIDDEN, "auth.forbidden", "This call needs " + keys + ".");
    }

    private PluginDescriptor descriptor(String pluginId) {
        PluginDescriptor descriptor = plugins.descriptor(pluginId).orElseThrow(() -> pluginNotFound(pluginId));
        if (descriptor.siteSettings().isEmpty()) {
            throw new OperationException(Kind.NOT_FOUND, "plugin.no-site-settings", "The plugin '" + pluginId
                    + "' declares no site settings.");
        }
        return descriptor;
    }

    private static OperationException pluginNotFound(String pluginId) {
        return new OperationException(Kind.NOT_FOUND, "plugin.not-found", "No plugin '" + pluginId + "' is "
                + "installed.");
    }

    // ---- widgets -------------------------------------------------------------------------------------------

    /** Every widget placed in the site's templates, with its settings when its type has any. */
    public List<WidgetInstanceView> widgets(Caller caller, String siteId) {
        requireWidgetReader(caller, siteId);
        List<WidgetInstanceView> out = new ArrayList<>();
        for (WidgetInstanceDiscovery.PlacedWidget placed : discovery.discover(siteId)) {
            out.add(widgetView(siteId, placed.type(), placed.instance(), placed.templates()));
        }
        return out;
    }

    /** One widget instance's settings; the instance need not be placed yet. */
    public WidgetInstanceView widget(Caller caller, String siteId, String type, String instance) {
        requireWidgetReader(caller, siteId);
        schemaOf(type, instance);
        List<String> templates = discovery.discover(siteId).stream()
                .filter(p -> p.type().equals(type) && p.instance().equals(instance)).findFirst()
                .map(WidgetInstanceDiscovery.PlacedWidget::templates).orElse(List.of());
        return widgetView(siteId, type, instance, templates);
    }

    /**
     * Changes the named settings of one widget instance; the others keep their value. Applies at once. Written to
     * the site's audit log as {@value #WIDGET_CHANGED} with the instance, never a value. A stored secret is dropped,
     * and listed, when a setting it is bound to changes and no new value comes with it. A dry run makes every check a
     * save makes, lists the secrets a save would drop, and saves nothing.
     */
    public WidgetInstanceView updateWidget(Caller caller, String siteId, String type, String instance,
                                           Map<String, String> changes, Mode mode) {
        // Plugin callbacks run when the scope closes, after the lock: never under it.
        try (mx.quest.runway.event.HostWriteScope scope = mx.quest.runway.event.HostWriteScope.enter()) {
            return updateWidgetLocked(caller, siteId, type, instance, changes, mode);
        }
    }

    private synchronized WidgetInstanceView updateWidgetLocked(Caller caller,
                                                               String siteId,
                                                               String type,
                                                               String instance,
                                                               Map<String, String> changes,
                                                               Mode mode) {
        requireWidgetWriter(caller, siteId);
        List<PluginSettingDef> schema = schemaOf(type, instance);
        return saveWidget(caller, siteId, type, instance, schema, SettingsForms.named(schema, changes), mode);
    }

    /** Saves the site console's widget form as submitted. */
    public WidgetInstanceView saveWidgetForm(Caller caller, String siteId, String type, String instance,
                                             Map<String, String> submitted) {
        // Plugin callbacks run when the scope closes, after the lock: never under it.
        try (mx.quest.runway.event.HostWriteScope scope = mx.quest.runway.event.HostWriteScope.enter()) {
            return saveWidgetFormLocked(caller, siteId, type, instance, submitted);
        }
    }

    private synchronized WidgetInstanceView saveWidgetFormLocked(Caller caller,
                                                                 String siteId,
                                                                 String type,
                                                                 String instance,
                                                                 Map<String, String> submitted) {
        requireWidgetWriter(caller, siteId);
        return saveWidget(caller, siteId, type, instance, schemaOf(type, instance),
                SettingSubmission.form(submitted), Mode.APPLY);
    }

    private WidgetInstanceView saveWidget(Caller caller, String siteId, String type, String instance,
                                          List<PluginSettingDef> schema, SettingSubmission submission, Mode mode) {
        List<String> dropped;
        try {
            dropped = widgets.change(siteId, type, instance, schema, submission, mode.applies());
        } catch (SettingValidationException invalid) {
            throw SettingsForms.refusal(invalid);
        }
        if (mode.applies()) {
            siteLog.auditNow(siteId, caller.auditActor(), WIDGET_CHANGED, caller.withAuditDetail(type + "/" + instance
                    + (dropped.isEmpty() ? "" : " (cleared " + String.join(", ", dropped) + ")")));
        }
        return widget(caller, siteId, type, instance).changed(dropped, mode.applies());
    }

    /**
     * The schema of a configurable widget type.
     *
     * @throws OperationException {@code widget.invalid-instance} (400) for an unsafe type or instance name;
     *                            {@code widget.not-configurable} (404) for a type with no settings or no running plugin
     */
    private List<PluginSettingDef> schemaOf(String type, String instance) {
        if (!PathSafety.isSafeId(type) || !PathSafety.isSafeId(instance)) {
            throw new OperationException(Kind.INVALID, "widget.invalid-instance", "A widget type and instance name "
                    + "use letters, digits, `.`, `_` and `-`.");
        }
        List<PluginSettingDef> schema = widgetCatalog.schemaFor(type);
        if (schema.isEmpty()) {
            throw new OperationException(Kind.NOT_FOUND, "widget.not-configurable", "The widget type '" + type
                    + "' has no settings, or its plugin is not running.");
        }
        return schema;
    }

    private WidgetInstanceView widgetView(String siteId, String type, String instance, List<String> templates) {
        List<PluginSettingDef> schema = widgetCatalog.schemaFor(type);
        return new WidgetInstanceView(type, instance, List.copyOf(templates), !schema.isEmpty(),
                schema.isEmpty() ? List.of() : SettingsForms.views(widgets.render(siteId, type, instance, schema),
                        messages), false, List.of());
    }

    private void requireWidgetReader(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE, Permissions.READ_SITE_SETTINGS);
    }

    private void requireWidgetWriter(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
    }

    // ---- records -------------------------------------------------------------------------------------------

    /**
     * @param pluginId the plugin
     * @param settings its settings for the site
     * @param dropped  the secrets the change removed, or for a dry run would remove, because a setting they are bound
     *                 to changed
     * @param applied  {@code false} for a read or a dry run
     */
    public record SitePluginSettings(
            @Schema(description = "The plugin.") String pluginId,
            @Schema(description = "Its settings for the site, secrets redacted.")
            List<SettingsForms.SettingView> settings,
            @Schema(description = "Stored secrets the change removed, or for a dry run would remove, because a "
                    + "setting they are bound to changed: enter them again.") List<String> dropped,
            @Schema(description = "`true` when the change was saved; `false` for a read or a dry run.")
            boolean applied) {
    }

    /** One widget instance. */
    public record WidgetInstanceView(
            @Schema(description = "The widget type, as the template names it.") String type,
            @Schema(description = "The instance name, as the template names it.") String instance,
            @Schema(description = "The templates it is placed in; empty when it is not placed (yet).")
            List<String> templates,
            @Schema(description = "Whether its type has settings.") boolean configurable,
            @Schema(description = "Its settings, secrets redacted; empty when not configurable.")
            List<SettingsForms.SettingView> settings,
            @Schema(description = "`true` when the change was saved; `false` for a read or a dry run.")
            boolean applied,
            @Schema(description = "Stored secrets the change removed, or for a dry run would remove, because a "
                    + "setting they are bound to changed: enter them again.") List<String> dropped) {

        WidgetInstanceView changed(List<String> secrets, boolean saved) {
            return new WidgetInstanceView(type, instance, templates, configurable, settings, saved,
                    List.copyOf(secrets));
        }
    }
}
