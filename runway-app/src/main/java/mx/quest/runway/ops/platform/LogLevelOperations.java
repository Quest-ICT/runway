package mx.quest.runway.ops.platform;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.platform.LogLevelService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * How much each logger writes to the server log (Activity → Logs → Log levels): a change applies at once and is kept
 * across restarts. Shared by the console and the admin API; each operation checks its caller itself. Reading needs
 * {@code READ_SETTINGS} or {@code CONFIGURE_PLATFORM}; a change needs {@code CONFIGURE_PLATFORM}. A logger the server
 * itself sets keeps the server's level.
 */
@Service
public class LogLevelOperations {

    /** The action written to the platform activity log for a change. */
    public static final String CHANGED = "platform.log-level-changed";

    private static final Logger log = LoggerFactory.getLogger(LogLevelOperations.class);

    private final OperationGuard guard;
    private final LogLevelService levels;
    private final AppActivityLog activity;

    public LogLevelOperations(OperationGuard guard, LogLevelService levels, AppActivityLog activity) {
        this.guard = guard;
        this.levels = levels;
        this.activity = activity;
    }

    /** The common loggers and every logger with a stored level, each with its effective level now. */
    public List<LevelView> list(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM);
        return levels.rows().stream().map(row -> new LevelView(row.name(), row.effective(), row.chosen(),
                row.lockedBy(), row.raisedTo())).toList();
    }

    /**
     * Sets {@code logger} to {@code level} now and keeps it; {@code null} or blank returns it to Default. Applied, it
     * writes {@value #CHANGED} with the logger and level. A dry run checks and changes nothing.
     *
     * @throws OperationException {@code log-level.invalid} (400) for a malformed name or unknown level, {@code OFF}
     *                            for the root, access or protection log, or a 51st logger with a level of its own,
     *                            {@code log-level.locked-by-host} (409) for a logger the server sets,
     *                            {@code log-level.failed} (503) when the logging system or the settings file refused;
     *                            the cause carries the console's message code
     */
    public LevelView set(Caller caller, String logger, String level, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        LogLevelService.Checked checked;
        try {
            checked = levels.check(logger, level);
            if (mode.applies()) {
                levels.set(logger, level);
            }
        } catch (LogLevelService.Invalid invalid) {
            OperationException refused = "locked".equals(invalid.code())
                    ? new OperationException(OperationException.Kind.CONFLICT, "log-level.locked-by-host",
                            capitalized(invalid.getMessage()) + "; the server's level wins.", "logger", Map.of())
                    : new OperationException(OperationException.Kind.INVALID, "log-level.invalid",
                            capitalized(invalid.getMessage()) + ". A level is one of "
                                    + String.join(", ", LogLevelService.LEVELS) + ", or null for Default.",
                            "badName".equals(invalid.code()) || "tooMany".equals(invalid.code()) ? "logger"
                                    : "level", Map.of());
            refused.initCause(invalid);
            throw refused;
        } catch (RuntimeException failed) {
            log.warn("could not set the log level of {} to {}: {}", logger, level, failed.toString());
            OperationException refused = new OperationException(OperationException.Kind.UNAVAILABLE,
                    "log-level.failed", "The log level could not be set. The server log says why.");
            refused.initCause(failed);
            throw refused;
        }
        if (mode.applies()) {
            activity.record(caller.auditActor(), CHANGED, caller.withAuditDetail(checked.logger() + " "
                    + (checked.level() == null ? "default" : checked.level())));
        }
        return levels.rows().stream().filter(row -> row.name().equals(checked.logger())).findFirst()
                .map(row -> new LevelView(row.name(), row.effective(), mode.applies() ? row.chosen()
                        : checked.level(), row.lockedBy(), null)) // a level just checked is never below the floor
                .orElse(new LevelView(checked.logger(), null, checked.level(), null, null));
    }

    private static String capitalized(String text) {
        return text == null || text.isEmpty() ? "" : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    /** One logger. */
    public record LevelView(
            @Schema(description = "The logger's name, such as `mx.quest.runway` or `ROOT`.") String logger,
            @Schema(description = "The level it logs at now (its own or inherited), such as `INFO`.")
            String effective,
            @Schema(description = "The level chosen here, or `null` for Default. For a dry run, the level that would "
                    + "be chosen.", nullable = true) String chosen,
            @Schema(description = "Where the server itself sets it (then it cannot be changed here), or `null`.",
                    nullable = true)
            String lockedBy,
            @Schema(description = "The level applied in place of `chosen`, when the stored level would silence a log "
                    + "that must keep writing (one kept from an earlier release, or written into the settings file): "
                    + "set the logger again, or return it to Default. Otherwise `null`.", nullable = true)
            String raisedTo) {
    }
}
