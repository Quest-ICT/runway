package mx.quest.runway.ops.platform;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.platform.HostSettings;
import mx.quest.runway.platform.KernelSettings;
import mx.quest.runway.platform.KernelSettingsService;
import mx.quest.runway.plugin.PluginSettingDef;
import mx.quest.runway.plugin.PluginSettingsService;
import mx.quest.runway.plugin.SettingType;
import mx.quest.runway.plugin.SettingValidationException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Service;

/**
 * The kernel's own console-managed settings (Settings → Server settings, and the policy cards of Backups, Bandwidth,
 * Activity → Logs and Plugins): read every key, change some, and copy a host-set value into the console's store.
 * Shared by the console and the admin API; each operation checks its caller itself.
 *
 * <p>These settings are read at startup: a change is <b>saved</b> at once and <b>applies after the next restart</b>
 * ({@code pendingRestart}). A key the server itself sets (its own {@code application.yml}, an environment variable,
 * a command-line flag) wins over the console's value; the console neither writes nor clears it, and says where it is
 * set ({@code lockedBy}). Secrets (the health, metrics and reload tokens) are never returned.
 *
 * <p><b>Who.</b> Reading needs {@code READ_SETTINGS} or {@code CONFIGURE_PLATFORM}; changing and adopting need
 * {@code CONFIGURE_PLATFORM} (for a person: the master or a wildcard administrator).
 *
 * <p>Every settings write is {@code synchronized}: a change of some keys reads the stored values, merges and saves the
 * whole set, so two changes at the same moment run one after the other and the second keeps the first one's keys
 * (the kernel settings are rare operator writes; one node's lock is the scope).
 */
@Service
public class KernelSettingsOperations {

    /** The action written to the platform activity log for a change (the console's, since 0.x). */
    public static final String CHANGED = "platform.kernel-settings-changed";
    /** The action written to the platform activity log when a host-set value is copied into the console. */
    public static final String ADOPTED = "platform.kernel-setting-adopted";

    private final OperationGuard guard;
    private final KernelSettingsService settings;
    private final HostSettings host;
    private final AppActivityLog activity;
    private final MessageSource messages;

    public KernelSettingsOperations(OperationGuard guard, KernelSettingsService settings, HostSettings host,
                                    AppActivityLog activity,
                                    @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.guard = guard;
        this.settings = settings;
        this.host = host;
        this.activity = activity;
        this.messages = messages;
    }

    // ---- read ----------------------------------------------------------------------------------------------

    /** Every kernel setting with its type, default, current value, lock and pending state. Changes nothing. */
    public List<SettingView> list(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM);
        List<SettingView> out = new ArrayList<>();
        for (String screen : KernelSettings.screens()) {
            Map<String, String> locks = settings.locks(screen);
            Map<String, KernelSettingsService.LockState> states = settings.lockStates(screen);
            List<String> pending = settings.pendingKeys(screen);
            for (PluginSettingsService.RenderedSetting rendered : settings.render(screen)) {
                PluginSettingDef def = rendered.def();
                boolean secret = SettingType.of(def.type()) == SettingType.SECRET;
                KernelSettingsService.LockState state = states.get(def.key());
                out.add(new SettingView(def.key(), screen, def.group(), def.type(),
                        english(def.label(), def.key()), english(def.help(), null),
                        secret ? null : text(def.defaultValue()), def.range(),
                        secret ? null : rendered.value(), secret ? rendered.secretSet() : null,
                        Boolean.TRUE.equals(def.advanced()), locks.get(def.key()),
                        state == null ? null : state.key(), pending.contains(def.key())));
            }
        }
        return out;
    }

    // ---- change --------------------------------------------------------------------------------------------

    /**
     * Changes the named settings; every other one keeps its value. {@code null} or an empty value returns a setting to
     * its default; for a secret, a value sets it and {@code null} or empty keeps the stored one. One atomic change,
     * checked in full before anything is written. Applied, it writes {@value #CHANGED} per screen with the keys that
     * changed, never a value. A dry run checks and reports, writing nothing.
     *
     * @param values the new values by full property name, such as {@code runway.csp.mode}
     * @throws OperationException {@code settings.unknown-key} (404) for a key that is not a kernel setting;
     *                            {@code settings.locked-by-host} (409) for a key the server itself sets;
     *                            {@code settings.invalid} or {@code settings.placeholder} (400) naming the key
     */
    public Saved update(Caller caller, Map<String, String> values, Mode mode) {
        // Plugin callbacks run when the scope closes, after the lock: never under it.
        try (mx.quest.runway.event.HostWriteScope scope = mx.quest.runway.event.HostWriteScope.enter()) {
            return updateLocked(caller, values, mode);
        }
    }

    private synchronized Saved updateLocked(Caller caller,
                                            Map<String, String> values,
                                            Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        Map<String, PluginSettingDef> all = KernelSettings.all();
        Map<String, Map<String, String>> byScreen = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            PluginSettingDef def = all.get(entry.getKey());
            if (def == null) {
                throw new OperationException(OperationException.Kind.NOT_FOUND, "settings.unknown-key",
                        "'" + entry.getKey() + "' is not a kernel setting. GET /__api/v1/app/kernel-settings lists "
                                + "them.", entry.getKey(), Map.of());
            }
            if (host.setOnHost(def.key())) {
                throw new OperationException(OperationException.Kind.CONFLICT, "settings.locked-by-host",
                        "'" + def.key() + "' is set by the server itself (" + host.origin(def.key()).orElse("")
                                + "), whose value wins; it cannot be changed here. Remove it there, or leave it out.",
                        def.key(), Map.of());
            }
            String screen = screenOf(def);
            byScreen.computeIfAbsent(screen, s -> current(s)).put(def.key(),
                    entry.getValue() == null ? "" : entry.getValue());
        }
        List<String> changed = change(caller, byScreen, mode);
        return new Saved(changed, pending(), mode.applies());
    }

    /**
     * Saves one screen's form as the console submits it: every key of the screen, a blank value restoring the
     * default and a blank secret keeping the stored one. Written to the log as {@value #CHANGED}.
     *
     * @throws OperationException as {@link #update}; its cause is the {@link SettingValidationException}, which
     *                            carries the console's message code
     */
    public Saved saveScreen(Caller caller, String screen, Map<String, String> submitted) {
        // Plugin callbacks run when the scope closes, after the lock: never under it.
        try (mx.quest.runway.event.HostWriteScope scope = mx.quest.runway.event.HostWriteScope.enter()) {
            return saveScreenLocked(caller, screen, submitted);
        }
    }

    private synchronized Saved saveScreenLocked(Caller caller,
                                                String screen,
                                                Map<String, String> submitted) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        return new Saved(change(caller, Map.of(screen, submitted), Mode.APPLY), pending(), true);
    }

    /**
     * Checks and, when applied, saves; then writes one activity line per screen with the keys that changed (the
     * screen alone when none did, as a console save of an unchanged form).
     */
    private List<String> change(Caller caller, Map<String, Map<String, String>> byScreen, Mode mode) {
        List<String> changed;
        try {
            changed = settings.change(byScreen, mode.applies());
        } catch (SettingValidationException invalid) {
            throw refusal(invalid);
        }
        if (mode.applies()) {
            Map<String, PluginSettingDef> all = KernelSettings.all();
            for (String screen : byScreen.keySet()) {
                List<String> keys = changed.stream().filter(key -> screen.equals(screenOf(all.get(key)))).toList();
                activity.record(caller.auditActor(), CHANGED, caller.withAuditDetail(
                        keys.isEmpty() ? screen : screen + ": " + String.join(", ", keys)));
            }
        }
        return changed;
    }

    /** The values a screen would submit now: what is stored or the default; a secret blank, which keeps it. */
    private Map<String, String> current(String screen) {
        Map<String, String> out = new LinkedHashMap<>();
        for (PluginSettingsService.RenderedSetting rendered : settings.render(screen)) {
            boolean secret = SettingType.of(rendered.def().type()) == SettingType.SECRET;
            out.put(rendered.def().key(), secret ? "" : rendered.value());
        }
        return out;
    }

    private List<String> pending() {
        List<String> out = new ArrayList<>();
        for (String screen : KernelSettings.screens()) {
            out.addAll(settings.pendingKeys(screen));
        }
        return out;
    }

    // ---- adopt ---------------------------------------------------------------------------------------------

    /**
     * "Use the server's value": copies the value the server runs with for a host-set {@code key} into the console's
     * store, so the host's line can then be removed and the server restarted with nothing changing. The key stays
     * locked until that line is gone. Applied, it writes {@value #ADOPTED} with the key, never the value. A dry run
     * checks that there is something to copy and writes nothing.
     *
     * @throws OperationException {@code settings.unknown-key} (404); {@code settings.not-on-host} (409) when the server
     *                            does not set the key; {@code settings.invalid} or {@code settings.placeholder} (400)
     *                            when the value cannot be stored by the console
     */
    public Adopted adopt(Caller caller, String key, Mode mode) {
        // Plugin callbacks run when the scope closes, after the lock: never under it.
        try (mx.quest.runway.event.HostWriteScope scope = mx.quest.runway.event.HostWriteScope.enter()) {
            return adoptLocked(caller, key, mode);
        }
    }

    private synchronized Adopted adoptLocked(Caller caller,
                                             String key,
                                             Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        if (KernelSettings.find(key).isEmpty()) {
            throw new OperationException(OperationException.Kind.NOT_FOUND, "settings.unknown-key",
                    "'" + key + "' is not a kernel setting. GET /__api/v1/app/kernel-settings lists them.", key,
                    Map.of());
        }
        if (!host.setOnHost(key)) {
            throw notOnHost(key, new KernelSettingsService.NotSetOnHost(key));
        }
        if (!mode.applies()) {
            return new Adopted(key, host.origin(key).orElse(null), false, false);
        }
        KernelSettingsService.Adopted adopted;
        try {
            adopted = settings.adopt(key);
        } catch (KernelSettingsService.NotSetOnHost none) {
            throw notOnHost(key, none);
        } catch (SettingValidationException refused) {
            throw refusal(refused);
        }
        activity.record(caller.auditActor(), ADOPTED, caller.withAuditDetail(key));
        return new Adopted(key, host.origin(key).orElse(null), adopted == KernelSettingsService.Adopted.STORED, true);
    }

    private static OperationException notOnHost(String key, Throwable cause) {
        OperationException refused = new OperationException(OperationException.Kind.CONFLICT, "settings.not-on-host",
                "The server does not set '" + key + "', so there is nothing to copy.", key, Map.of());
        if (cause != null) {
            refused.initCause(cause);
        }
        return refused;
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    /** A setting's screen: the first part of its group id ({@code server.csp} is on {@code server}). */
    static String screenOf(PluginSettingDef def) {
        String group = def.group() == null ? "" : def.group();
        int dot = group.indexOf('.');
        return dot < 0 ? group : group.substring(0, dot);
    }

    /** The refusal as an operation's, keeping the original (and its console message code) as the cause. */
    static OperationException refusal(SettingValidationException invalid) {
        boolean placeholder = invalid instanceof KernelSettingsService.PlaceholderRefused;
        OperationException refused = new OperationException(OperationException.Kind.INVALID,
                placeholder ? "settings.placeholder" : "settings.invalid",
                "'" + invalid.key() + "': " + invalid.getMessage()
                        + (placeholder ? " A value may not contain ${, which the server would resolve." : ""),
                invalid.key(), Map.of());
        refused.initCause(invalid);
        return refused;
    }

    private String english(String code, String fallback) {
        if (code == null) {
            return fallback;
        }
        return messages.getMessage(code, null, fallback == null ? code : fallback, Locale.ENGLISH);
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    // ---- records -------------------------------------------------------------------------------------------

    /** One kernel setting. */
    @Schema(name = "KernelSettingView")
    public record SettingView(
            @Schema(description = "The full property name, such as `runway.csp.mode`.") String key,
            @Schema(description = "The console screen it is on: `server`, `backups`, `bandwidth`, `activity` or "
                    + "`plugins`.") String screen,
            @Schema(description = "Its section on that screen.") String group,
            @Schema(description = "`string`, `int`, `long`, `boolean`, `enum`, `list`, `secret`, …") String type,
            @Schema(description = "Its label on the console, in English.") String label,
            @Schema(description = "Its help text on the console, in English, or `null`.") String help,
            @Schema(description = "The declared default, as text; `null` for a secret.") String defaultValue,
            @Schema(description = "The allowed range or values (`1..3600`, `report,enforce,off`), or `null`.")
            String range,
            @Schema(description = "The value it has now, as text: the console's, else the server's for a key the "
                    + "server sets, else the default. `null` for a secret.") String value,
            @Schema(description = "For a secret, whether one is set; `null` otherwise. A secret is never returned.")
            Boolean secretSet,
            @Schema(description = "Whether the console shows it under Advanced.") boolean advanced,
            @Schema(description = "Where the server itself sets it (then it cannot be changed here), or `null`.")
            String lockedBy,
            @Schema(description = "For a key the server sets, what removing the server's line would do: `same` or "
                    + "`default` (nothing changes), `differs` (the console's value takes effect), `none` (the "
                    + "default takes effect). `null` otherwise.") String lockState,
            @Schema(description = "Whether a value saved since this node started waits for a restart.")
            boolean pendingRestart) {
    }

    /**
     * @param changed        the keys that changed, or would change
     * @param pendingRestart every key saved since this node started, which applies after a restart
     * @param applied        {@code false} for a dry run
     */
    @Schema(name = "KernelSettingsSaved")
    public record Saved(
            @Schema(description = "The keys whose value changed, or would change; never a value.")
            List<String> changed,
            @Schema(description = "Every key saved since this node started; they apply after the next restart "
                    + "(`POST /__api/v1/app/restart`).") List<String> pendingRestart,
            @Schema(description = "`false` for a dry run.") boolean applied) {
    }

    /**
     * @param key      the setting
     * @param lockedBy where the server sets it
     * @param stored   {@code true} when a value is now stored; {@code false} when the default already matches
     * @param applied  {@code false} for a dry run
     */
    public record Adopted(
            @Schema(description = "The setting.") String key,
            @Schema(description = "Where the server sets it.") String lockedBy,
            @Schema(description = "`true` when the console now stores the server's value; `false` when none was "
                    + "needed (the default is the same) or for a dry run.") boolean stored,
            @Schema(description = "`false` for a dry run.") boolean applied) {
    }
}
