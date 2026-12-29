package mx.quest.runway.ops.sites;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.bandwidth.BandwidthService;
import mx.quest.runway.bandwidth.BandwidthService.BandwidthReport;
import mx.quest.runway.bandwidth.SiteBandwidthQuotas;
import mx.quest.runway.log.AuditJournal;
import mx.quest.runway.log.AuditPage;
import mx.quest.runway.log.AuditQuery;
import mx.quest.runway.log.LogKind;
import mx.quest.runway.log.LogProperties;
import mx.quest.runway.log.SiteInsightsService;
import mx.quest.runway.log.SiteInsightsService.Report;
import mx.quest.runway.log.SiteLogConfig;
import mx.quest.runway.log.SiteLogConfigService;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.platform.PlatformActivityOperations;
import mx.quest.runway.ops.platform.PlatformActivityOperations.ActivityPage;
import mx.quest.runway.site.SiteSettingsFile;
import org.springframework.stereotype.Service;

/**
 * What a site records about its visitors and its managers: its access and audit logs, its bandwidth and its insights.
 * What the site console's Logs, Bandwidth and Insights screens and the matching calls of the admin API do.
 *
 * <p>The logs and the bandwidth need {@code VIEW_SITE_LOGS}, which on the console only the site's superadmins and
 * administrators have; the insights, which name no visitor, need {@code VIEW_SITE_INSIGHTS}. Changing what the logs
 * keep needs {@code CONFIGURE_SITE} as well, and a token can never shorten how long they are kept: that would let it
 * delete the record of what it did.
 */
@Service
public class SiteLogOperations {

    public static final String SETTINGS_CHANGED = "logs.settings-changed";

    /** The most access-log lines one read returns. */
    public static final int MAX_LINES = 1000;

    private static final int BANDWIDTH_DAYS = 30;

    private final OperationGuard guard;
    private final SiteLogService logs;
    private final SiteLogConfigService configs;
    private final LogProperties properties;
    private final BandwidthService bandwidth;
    private final SiteBandwidthQuotas quotas;
    private final SiteInsightsService insights;

    public SiteLogOperations(OperationGuard guard, SiteLogService logs, SiteLogConfigService configs,
                             LogProperties properties, BandwidthService bandwidth, SiteBandwidthQuotas quotas,
                             SiteInsightsService insights) {
        this.guard = guard;
        this.logs = logs;
        this.configs = configs;
        this.properties = properties;
        this.bandwidth = bandwidth;
        this.quotas = quotas;
        this.insights = insights;
    }

    /** What the logs keep. */
    @Schema(name = "SiteLogSettings", description = "What the site's logs keep.")
    public record LogSettings(
            @Schema(description = "Whether visitors' addresses are shortened before they are written.")
            boolean anonymize,
            @Schema(description = "How many days the logs are kept.") int retentionDays,
            @Schema(description = "The most days the platform lets a site keep them.") int maxRetentionDays) {
    }

    /** One day's traffic. */
    @Schema(name = "SiteTrafficDay", description = "One day's traffic.")
    public record Day(@Schema(description = "The day, `MM-dd`, in the server's time zone.") String day,
                      @Schema(description = "Bytes received.") long bytesIn,
                      @Schema(description = "Bytes sent.") long bytesOut) {
    }

    /** The site's traffic. */
    @Schema(name = "SiteBandwidthReport", description = "The site's traffic over the last 30 days.")
    public record Traffic(
            @Schema(description = "Day by day, oldest first.") List<Day> daily,
            @Schema(description = "Bytes received in the last 30 days.") long bytesIn30d,
            @Schema(description = "Bytes sent in the last 30 days.") long bytesOut30d,
            @Schema(description = "The most bytes the site may send in that time, set by the platform; `null` for no "
                    + "limit.", nullable = true) Long quotaBytes,
            @Schema(description = "Whether it is over that limit, when visitors get 503.") boolean overQuota) {
    }

    /** The newest access-log lines, oldest of them first. */
    public List<String> access(Caller caller, String siteId, int lines) {
        requireLogs(caller, siteId);
        if (lines < 1 || lines > MAX_LINES) {
            throw new OperationException(Kind.INVALID, "request.invalid-parameter", "lines is 1 to " + MAX_LINES + ".",
                    "lines", Map.of());
        }
        return logs.tail(siteId, LogKind.ACCESS, lines);
    }

    /**
     * The audit entries matching the filter, newest first, as {@link PlatformActivityOperations#activity} pages the
     * platform's.
     */
    public ActivityPage audit(Caller caller, String siteId, String from, String to, String actor, String action,
                              String cursor, int limit) {
        requireLogs(caller, siteId);
        LocalDate[] days = PlatformActivityOperations.range(from, to);
        AuditJournal.Position after = PlatformActivityOperations.position(cursor);
        AuditPage page;
        try {
            page = logs.queryAuditAfter(siteId, new AuditQuery(days[0], days[1], actor, action), after,
                    Math.max(1, Math.min(limit, PlatformActivityOperations.MAX_EXPORT_ROWS)));
        } catch (IllegalArgumentException notAnEntry) {
            throw PlatformActivityOperations.badCursor();
        }
        return PlatformActivityOperations.pageOf(page);
    }

    /** What the logs keep. */
    public LogSettings settings(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.VIEW_SITE_LOGS, Permissions.READ_SITE_SETTINGS);
        return view(configs.get(siteId), properties.getMaxRetentionDays());
    }

    /**
     * Changes what the logs keep. A value equal to the one in force changes nothing: when the site chose more days than
     * the platform allows today, its own number stays stored.
     *
     * @throws OperationException {@code logs.invalid-retention}; {@code logs.retention-shortened} for a token;
     *                            {@code logs.settings-unreadable} for a token when what the site chose is not known
     */
    public LogSettings editSettings(Caller caller, String siteId, Patch<Boolean> anonymize, Patch<Long> retentionDays,
                                    Mode mode) {
        requireSettings(caller, siteId);
        int max = properties.getMaxRetentionDays();
        UnaryOperator<SiteLogConfig> edit = now -> edited(caller, now, configs.known(siteId), anonymize, retentionDays,
                max);
        if (!mode.applies()) {
            return view(edit.apply(configs.get(siteId)), max);
        }
        try {
            SiteSettingsFile.Change<SiteLogConfig> done = configs.update(siteId, edit);
            LogSettings next = view(done.after(), max);
            if (done.written()) {
                logs.auditNow(siteId, caller.auditActor(), SETTINGS_CHANGED, caller.withAuditDetail("anonymize="
                        + next.anonymize() + " retentionDays=" + next.retentionDays()));
            }
            return next;
        } catch (IOException e) {
            throw new UncheckedIOException("the log settings of " + siteId, e);
        }
    }

    private static SiteLogConfig edited(Caller caller, SiteLogConfig now, boolean known, Patch<Boolean> anonymize,
                                        Patch<Long> retentionDays, int max) {
        if (!known && caller instanceof Caller.Token) {
            throw new OperationException(Kind.CONFLICT, "logs.settings-unreadable", "The site's log settings cannot be "
                    + "read, so whether this keeps the logs for less time is not known. A person has to save them on "
                    + "the site's Logs screen, or repair the file.");
        }
        int current = now.effectiveRetentionDays(max);
        long days = retentionDays.set() && retentionDays.value() != null ? retentionDays.value() : current;
        if (days < 1 || days > max) {
            throw new OperationException(Kind.INVALID, "logs.invalid-retention", "The platform keeps logs 1 to " + max
                    + " days.", "retentionDays", Map.of()).withConsoleMessage("op.logs.retention.aboveMax", max);
        }
        if (days < current && caller instanceof Caller.Token) {
            throw new OperationException(Kind.FORBIDDEN, "logs.retention-shortened", "Keeping the logs for less time "
                    + "deletes the record of what tokens did, so only a person can do it, on the site's Logs screen.");
        }
        boolean shortened = Boolean.TRUE.equals(anonymize.or(now.anonymize()));
        // A person who saves the number the screen shows means it, also where the platform's maximum hides a larger one
        // stored before; a change that does not name the number, and any by a token, leaves the stored one.
        boolean chosen = days != current || retentionDays.set() && caller instanceof Caller.Person;
        return new SiteLogConfig(shortened == now.anonymize() ? now.anonymizeIp() : (Boolean) shortened,
                chosen ? (Integer) (int) days : now.retentionDays());
    }

    private static LogSettings view(SiteLogConfig config, int max) {
        return new LogSettings(config.anonymize(), config.effectiveRetentionDays(max), max);
    }

    /** Refuses a caller that may not change what the logs keep, before a body is read. */
    public void requireSettings(Caller caller, String siteId) {
        requireLogs(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
    }

    /** The site's traffic over the last 30 days. */
    public Traffic bandwidth(Caller caller, String siteId) {
        requireLogs(caller, siteId);
        BandwidthReport report = bandwidth.report(siteId, BANDWIDTH_DAYS);
        SiteBandwidthQuotas.Quota quota = quotas.of(siteId);
        return new Traffic(report.daily().stream().map(d -> new Day(d.label(), d.bytesIn(), d.bytesOut())).toList(),
                report.in30d(), report.out30d(), quota.limited() ? quota.bytes() : null,
                bandwidth.isOverQuota(siteId));
    }

    /**
     * What visitors looked for and what they did not find, from the access log.
     *
     * @param days 7 or 30; {@code null} for 7
     */
    public Report insights(Caller caller, String siteId, Integer days) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.VIEW_SITE_INSIGHTS);
        if (days != null && !SiteInsightsService.PERIODS.contains(days)) {
            throw new OperationException(Kind.INVALID, "request.invalid-parameter", "days is 7 or 30.", "days",
                    Map.of());
        }
        return insights.report(siteId, days == null ? SiteInsightsService.DEFAULT_PERIOD : days);
    }

    private void requireLogs(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.VIEW_SITE_LOGS);
    }
}
