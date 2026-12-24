package mx.quest.runway.ops.plugins;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.plugin.PluginAdminService;
import mx.quest.runway.plugin.PluginDescriptor;
import mx.quest.runway.plugin.PluginInstallation;
import mx.quest.runway.plugin.PluginSettingDef;
import mx.quest.runway.plugin.PluginSettingsService;
import mx.quest.runway.plugin.SettingValidationException;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.storage.PathSafety;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * The platform's plugins (the console's Plugins screen): what is installed and how it runs, installing or
 * upgrading from an archive, enabling, disabling, retrying a quarantined plugin, uninstalling, and each plugin's
 * app-level settings. Shared by the console and the admin API; each operation checks its caller itself.
 *
 * <p>Every change here applies on the <b>next restart</b> ({@code POST /__api/v1/app/restart}): plugins are wired
 * once, at startup.
 *
 * <p><b>Who.</b> Any platform caller may list the plugins, as any operator may open the screen. Installing,
 * enabling, disabling, retrying and uninstalling need {@code MANAGE_PLUGINS}, which amounts to full control of the
 * server (a plugin is code that runs in it); for a person, the master or a wildcard administrator. A plugin's
 * app-level settings need the plugin's own {@code <id>|settings} permission when it declares one, else
 * {@code CONFIGURE_PLATFORM}; reading them also accepts {@code READ_SETTINGS}.
 *
 * <p>Applied changes are written to the platform activity log with the console's action names
 * ({@code plugin.installed}, {@code plugin.enabled}, {@code plugin.disabled}, {@code plugin.retried},
 * {@code plugin.uninstalled}, {@code plugin.settings-changed}).
 *
 * <p>Every settings write is {@code synchronized}: a change of some keys reads the stored values, merges and saves the
 * whole set, so two changes at the same moment run one after the other and the second keeps the first one's keys
 * (the plugins' app-level settings are rare operator writes; one node's lock is the scope).
 */
@Service
public class PluginOperations {

    private final OperationGuard guard;
    private final PluginAdminService plugins;
    private final PluginSettingsService settings;
    private final PermissionCatalog catalog;
    private final Environment environment;
    private final AppActivityLog activity;
    private final MessageSource messages;

    public PluginOperations(OperationGuard guard, PluginAdminService plugins, PluginSettingsService settings,
                            PermissionCatalog catalog, Environment environment, AppActivityLog activity,
                            @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.guard = guard;
        this.plugins = plugins;
        this.settings = settings;
        this.catalog = catalog;
        this.environment = environment;
        this.activity = activity;
        this.messages = messages;
    }

    // ---- list ----------------------------------------------------------------------------------------------

    /** Every install folder with its state this boot and whether a restart would change it. */
    public PluginList list(Caller caller) {
        guard.requirePlatform(caller);
        return new PluginList(plugins.list().stream().map(PluginOperations::view).toList(),
                plugins.restartRequired());
    }

    /** One plugin. */
    public PluginView get(Caller caller, String id) {
        guard.requirePlatform(caller);
        return view(installation(id));
    }

    // ---- install, enable, disable, retry, uninstall --------------------------------------------------------

    /** Checks that {@code caller} may manage plugins; for the API before it queues an install job. */
    public void checkManage(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_PLUGINS);
    }

    /**
     * Installs or upgrades the plugin in {@code archive} (its {@code plugin.yml} names it). The prior version, if
     * any, is replaced whole; its app-level settings and every site's data are kept. A dry run checks the archive as
     * an install does (a descriptor, a valid one, not an essential plugin's id, no entry escaping its folder) and
     * installs nothing.
     *
     * @throws OperationException {@code plugin.invalid} (422) for an archive that cannot be installed
     */
    public Installed install(Caller caller, Path archive, Mode mode) {
        checkManage(caller);
        try (InputStream in = Files.newInputStream(archive)) {
            return install(caller, in, mode);
        } catch (IOException unreadable) {
            throw new OperationException(Kind.UNPROCESSABLE, "plugin.invalid", "The archive cannot be read: "
                    + rootMessage(unreadable));
        }
    }

    /** {@link #install(Caller, Path, Mode)} from a stream, as the console's upload form sends it. */
    public Installed install(Caller caller, InputStream archive, Mode mode) {
        checkManage(caller);
        PluginDescriptor descriptor;
        try {
            descriptor = mode.applies() ? plugins.install(archive) : plugins.inspect(archive);
        } catch (RuntimeException refused) {
            OperationException invalid = new OperationException(Kind.UNPROCESSABLE, "plugin.invalid",
                    "The archive cannot be installed: " + rootMessage(refused));
            invalid.initCause(refused);
            throw invalid;
        }
        if (mode.applies()) {
            activity.record(caller.auditActor(), "plugin.installed", caller.withAuditDetail(descriptor.id() + " v"
                    + descriptor.version()));
        }
        return new Installed(descriptor.id(), descriptor.version(), mode.applies());
    }

    /**
     * Enables or disables a plugin. An essential plugin cannot be disabled.
     *
     * @throws OperationException {@code plugin.not-found} (404); {@code plugin.refused} (409) for an essential one
     */
    public PluginView setEnabled(Caller caller, String id, boolean enabled, Mode mode) {
        checkManage(caller);
        PluginInstallation current = installation(id);
        if (!enabled && current.essential()) {
            throw new OperationException(Kind.CONFLICT, "plugin.refused", "'" + id + "' is an essential plugin "
                    + "and cannot be disabled.");
        }
        if (mode.applies()) {
            mutate(() -> plugins.setEnabled(id, enabled));
            activity.record(caller.auditActor(), enabled ? "plugin.enabled" : "plugin.disabled",
                    caller.withAuditDetail(id));
        }
        return view(installation(id));
    }

    /**
     * Clears a quarantined plugin's marker, so the next start tries it again.
     *
     * @return whether it was quarantined
     */
    public Retried retry(Caller caller, String id, Mode mode) {
        checkManage(caller);
        PluginInstallation current = installation(id);
        boolean quarantined = current.quarantined();
        if (mode.applies() && quarantined) {
            boolean cleared = mutate(() -> plugins.retry(id));
            if (cleared) {
                activity.record(caller.auditActor(), "plugin.retried", caller.withAuditDetail(id));
            }
            quarantined = cleared;
        }
        return new Retried(id, quarantined, mode.applies());
    }

    /**
     * Removes a plugin's install folder. Its app-level settings and the sites' data are kept, so a later reinstall
     * resumes with them. An essential plugin cannot be uninstalled.
     *
     * @throws OperationException {@code plugin.not-found} (404); {@code plugin.refused} (409)
     */
    public PluginView uninstall(Caller caller, String id, Mode mode) {
        checkManage(caller);
        PluginInstallation current = installation(id);
        if (current.essential()) {
            throw new OperationException(Kind.CONFLICT, "plugin.refused", "'" + id + "' is an essential plugin "
                    + "and cannot be uninstalled.");
        }
        if (mode.applies()) {
            mutate(() -> {
                plugins.uninstall(id);
                return null;
            });
            activity.record(caller.auditActor(), "plugin.uninstalled", caller.withAuditDetail(id));
        }
        return view(current);
    }

    // ---- app-level settings --------------------------------------------------------------------------------

    /** A plugin's app-level settings, with the keys saved since this node started (they apply after a restart). */
    public PluginSettings settings(Caller caller, String id) {
        guard.requirePlatform(caller);
        Permission declared = declaredSettingsPermission(id);
        if (declared == null) {
            guard.requireAny(caller, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM);
        } else {
            guard.requireAny(caller, declared, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM);
        }
        PluginDescriptor descriptor = descriptor(id);
        List<PluginSettingDef> schema = descriptor.settings();
        return new PluginSettings(id, SettingsForms.views(settings.render(id, schema), messages),
                settings.pendingRestartKeys(id, schema, environment::getProperty), List.of(), false);
    }

    /**
     * Changes the named app-level settings of a plugin; the others keep their value. {@code null} returns a setting
     * to its default; for a secret, a value sets it and {@code null} keeps it, as long as every setting it is bound
     * to keeps its value (else it is dropped and listed in {@code dropped}). Saved at once; applies after the next
     * restart. Written to the log as {@code plugin.settings-changed} with the plugin's id, never a value. A dry run
     * checks each value's type and range and saves nothing.
     */
    public PluginSettings updateSettings(Caller caller, String id, Map<String, String> changes,
                                                      Mode mode) {
        // Plugin callbacks run when the scope closes, after the lock: never under it.
        try (mx.quest.runway.event.HostWriteScope scope = mx.quest.runway.event.HostWriteScope.enter()) {
            return updateSettingsLocked(caller, id, changes, mode);
        }
    }

    private synchronized PluginSettings updateSettingsLocked(Caller caller,
                                                             String id,
                                                             Map<String, String> changes,
                                                             Mode mode) {
        requireSettingsWriter(caller, id);
        PluginDescriptor descriptor = descriptor(id);
        List<PluginSettingDef> schema = descriptor.settings();
        Map<String, String> submitted = SettingsForms.submission(schema, settings.render(id, schema), changes);
        return saveSettings(caller, id, schema, submitted, mode);
    }

    /**
     * Saves a plugin's app-level settings form as the console submits it (every key; a blank value restores the
     * default, a blank secret keeps the stored one).
     */
    public PluginSettings saveSettingsForm(Caller caller, String id, Map<String, String> submitted) {
        // Plugin callbacks run when the scope closes, after the lock: never under it.
        try (mx.quest.runway.event.HostWriteScope scope = mx.quest.runway.event.HostWriteScope.enter()) {
            return saveSettingsFormLocked(caller, id, submitted);
        }
    }

    private synchronized PluginSettings saveSettingsFormLocked(Caller caller,
                                                               String id,
                                                               Map<String, String> submitted) {
        requireSettingsWriter(caller, id);
        return saveSettings(caller, id, descriptor(id).settings(), submitted, Mode.APPLY);
    }

    private PluginSettings saveSettings(Caller caller, String id, List<PluginSettingDef> schema,
                                        Map<String, String> submitted, Mode mode) {
        List<String> dropped = List.of();
        if (mode.applies()) {
            try {
                dropped = settings.save(id, schema, submitted);
            } catch (SettingValidationException invalid) {
                throw SettingsForms.refusal(invalid);
            }
            activity.record(caller.auditActor(), "plugin.settings-changed", caller.withAuditDetail(
                    dropped.isEmpty() ? id : id + " (cleared " + String.join(", ", dropped) + ")"));
        }
        return new PluginSettings(id, SettingsForms.views(settings.render(id, schema), messages),
                settings.pendingRestartKeys(id, schema, environment::getProperty), List.copyOf(dropped),
                mode.applies());
    }

    private void requireSettingsWriter(Caller caller, String id) {
        guard.requirePlatform(caller);
        Permission declared = declaredSettingsPermission(id);
        if (declared == null) {
            guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        } else {
            guard.requireAny(caller, declared, Permissions.CONFIGURE_PLATFORM);
        }
    }

    /** The plugin's app-realm {@code <id>|settings} permission point, or {@code null} when it declares none. */
    private Permission declaredSettingsPermission(String id) {
        if (!PathSafety.isSafeId(id)) {
            throw notFound(id);
        }
        return catalog.find(PathSafety.compoundKey(id, "settings"))
                .filter(permission -> permission.realm() == Realm.APPLICATION).orElse(null);
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private PluginInstallation installation(String id) {
        return plugins.list().stream().filter(row -> row.id().equals(id)).findFirst()
                .orElseThrow(() -> notFound(id));
    }

    private PluginDescriptor descriptor(String id) {
        if (!PathSafety.isSafeId(id)) {
            throw notFound(id);
        }
        return plugins.descriptor(id).orElseThrow(() -> notFound(id));
    }

    private static OperationException notFound(String id) {
        return new OperationException(Kind.NOT_FOUND, "plugin.not-found", "No plugin '" + id + "' is installed.");
    }

    private static <T> T mutate(java.util.function.Supplier<T> change) {
        try {
            return change.get();
        } catch (IllegalArgumentException | IllegalStateException refused) {
            throw refusedBy(refused);
        }
    }

    private static boolean mutate(java.util.function.BooleanSupplier change) {
        try {
            return change.getAsBoolean();
        } catch (IllegalArgumentException | IllegalStateException refused) {
            throw refusedBy(refused);
        }
    }

    /** A service's refusal as an operation's; the cause keeps it, for the console's own wording. */
    private static OperationException refusedBy(RuntimeException refused) {
        OperationException conflict = new OperationException(Kind.CONFLICT, "plugin.refused",
                rootMessage(refused) + ".");
        conflict.initCause(refused);
        return conflict;
    }

    /** The innermost message of {@code refused}'s cause, as the console has always shown it. */
    public static String consoleMessage(OperationException refused) {
        return refused.getCause() == null ? refused.getMessage() : rootMessage(refused.getCause());
    }

    private static void mutate(Runnable change) {
        mutate(() -> {
            change.run();
            return null;
        });
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
    }

    private static PluginView view(PluginInstallation row) {
        return new PluginView(row.id(), row.name(), row.version(), row.status() == null ? null : row.status().name(),
                row.enabledOnDisk(), row.loaded(), row.drift(), row.essential(), row.quarantined(),
                row.blockedReason(), row.requiredBy(), row.hasSettings(), row.failures(), row.linksHost(),
                row.warnings(), row.degraded());
    }

    // ---- records -------------------------------------------------------------------------------------------

    /**
     * @param plugins         every install folder
     * @param restartRequired whether a restart would change what runs
     */
    public record PluginList(
            @Schema(description = "Every install folder.") List<PluginView> plugins,
            @Schema(description = "Whether a restart would change what runs (`POST /__api/v1/app/restart`).")
            boolean restartRequired) {
    }

    /** One installed plugin. */
    public record PluginView(
            @Schema(description = "The plugin's id.") String id,
            @Schema(description = "Its name.") String name,
            @Schema(description = "The version in its install folder.") String version,
            @Schema(description = "Its state this boot: `LOADED`, `DISABLED`, `BLOCKED`, `MALFORMED`, …")
            String status,
            @Schema(description = "Whether its folder says enabled (what the next start uses).") boolean enabled,
            @Schema(description = "Whether it runs now.") boolean loaded,
            @Schema(description = "Whether the folder differs from what runs: a restart applies it.") boolean drift,
            @Schema(description = "An essential plugin, delivered with Runway: it cannot be disabled or "
                    + "uninstalled.") boolean essential,
            @Schema(description = "Whether it was quarantined after breaking a start (see retry).")
            boolean quarantined,
            @Schema(description = "Why it was not loaded, or `null`.") String blockedReason,
            @Schema(description = "The plugins that require it.") List<String> requiredBy,
            @Schema(description = "Whether it declares app-level settings.") boolean hasSettings,
            @Schema(description = "How many of its contributions failed this boot.") long failures,
            @Schema(description = "Whether it links host internals beyond the published interface.")
            boolean linksHost,
            @Schema(description = "Compliance warnings about it.") List<String> warnings,
            @Schema(description = "Its contributions that were refused or degraded this boot.") List<String> degraded) {
    }

    /**
     * @param id      the installed plugin
     * @param version its version
     * @param applied {@code false} for a dry run (the archive was only checked)
     */
    public record Installed(
            @Schema(description = "The plugin the archive installs.") String id,
            @Schema(description = "Its version.") String version,
            @Schema(description = "`false` for a dry run: the archive was checked, nothing installed. Applies "
                    + "after the next restart.") boolean applied) {
    }

    /**
     * @param id          the plugin
     * @param quarantined whether it was (or for a dry run, is) quarantined
     * @param applied     {@code false} for a dry run
     */
    public record Retried(
            @Schema(description = "The plugin.") String id,
            @Schema(description = "Whether it was quarantined, and is now cleared for the next start; `false` when "
                    + "there was nothing to clear.") boolean quarantined,
            @Schema(description = "`false` for a dry run.") boolean applied) {
    }

    /**
     * @param pluginId       the plugin
     * @param settings       its settings
     * @param pendingRestart the keys saved since this node started
     * @param dropped        the secrets the change removed because a setting they are bound to changed
     * @param applied        {@code false} for a read or a dry run
     */
    public record PluginSettings(
            @Schema(description = "The plugin.") String pluginId,
            @Schema(description = "Its settings, secrets redacted.") List<SettingsForms.SettingView> settings,
            @Schema(description = "Keys saved since this node started; they apply after the next restart.")
            List<String> pendingRestart,
            @Schema(description = "Stored secrets the change removed because a setting they are bound to changed: "
                    + "enter them again.") List<String> dropped,
            @Schema(description = "`true` when the change was saved; `false` for a read or a dry run.")
            boolean applied) {
    }
}
