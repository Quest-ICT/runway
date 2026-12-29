package mx.quest.runway.ops.platform;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.bandwidth.BandwidthService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.AuditJournal;
import mx.quest.runway.log.AuditPage;
import mx.quest.runway.log.AuditQuery;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import org.springframework.stereotype.Service;

/**
 * The platform's records: the activity log (Activity → Logs, what operators and tokens did on the platform) and
 * bandwidth by site. Shared by the console and the admin API; each read checks its caller: the activity log needs
 * {@code VIEW_AUDIT}, bandwidth {@code VIEW_BANDWIDTH}. Reads change nothing.
 */
@Service
public class PlatformActivityOperations {

    /** The most rows one read or one export returns. */
    public static final int MAX_EXPORT_ROWS = 10_000;

    private final OperationGuard guard;
    private final AppActivityLog activity;
    private final BandwidthService bandwidth;

    public PlatformActivityOperations(OperationGuard guard, AppActivityLog activity, BandwidthService bandwidth) {
        this.guard = guard;
        this.activity = activity;
        this.bandwidth = bandwidth;
    }

    /**
     * The activity entries matching the filter, newest first, at most {@code limit}. Entries written between two
     * pages neither shift the next page nor appear in it: a cursor marks an entry's place in the log, not a count.
     *
     * @param from   the first day, {@code YYYY-MM-DD} in the server's time zone, or {@code null}
     * @param to     the last day, or {@code null}
     * @param actor  entries whose actor contains this (any case), or {@code null}
     * @param action entries whose action contains this (any case), or {@code null}
     * @param cursor {@link ActivityPage#next()} of the previous page, or {@code null} for the newest entries
     * @throws OperationException {@code activity.invalid-filter} (400) for a date that does not parse or a range that
     *                            ends before it starts; {@code request.invalid-parameter} (400) for a cursor that is
     *                            not one of this log's
     */
    public ActivityPage activity(Caller caller, String from, String to, String actor, String action, String cursor,
                                 int limit) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.VIEW_AUDIT);
        LocalDate[] days = range(from, to);
        AuditJournal.Position after = position(cursor);
        AuditPage page;
        try {
            page = activity.queryAfter(new AuditQuery(days[0], days[1], actor, action), after,
                    Math.max(1, Math.min(limit, MAX_EXPORT_ROWS)));
        } catch (IllegalArgumentException notAnEntry) {
            throw badCursor();
        }
        return pageOf(page);
    }

    /** The first and last day of a filter, each {@code null} when not given. */
    public static LocalDate[] range(String from, String to) {
        LocalDate first = date("from", from);
        LocalDate last = date("to", to);
        if (first != null && last != null && last.isBefore(first)) {
            throw new OperationException(OperationException.Kind.INVALID, "activity.invalid-filter",
                    "'to' (" + last + ") is before 'from' (" + first + ").", "to", Map.of());
        }
        return new LocalDate[] {first, last};
    }

    /** The place in the log a cursor marks; {@code null} for the newest entries. */
    public static AuditJournal.Position position(String cursor) {
        return cursor == null || cursor.isBlank() ? null
                : AuditJournal.Position.parse(cursor.strip()).orElseThrow(PlatformActivityOperations::badCursor);
    }

    /** A page of a journal as the API returns it. */
    public static ActivityPage pageOf(AuditPage page) {
        List<Entry> entries = page.rows().stream().map(row -> new Entry(row.time(), row.actor(), row.action(),
                row.detail())).toList();
        return new ActivityPage(entries, page.hasMore() ? page.last().toString() : null, page.truncated());
    }

    /** The refusal of a cursor that is not one of the log's. */
    public static OperationException badCursor() {
        return new OperationException(OperationException.Kind.INVALID, "request.invalid-parameter",
                "cursor must be the `next` value of a previous page. Start again without a cursor.", "cursor",
                Map.of());
    }

    /**
     * Bytes in and out by site, over the bandwidth window the console shows, ordered by site id: the totals change
     * with every request served, so an order by traffic could not be paged. Needs {@code VIEW_BANDWIDTH}.
     */
    public List<SiteTraffic> bandwidth(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.VIEW_BANDWIDTH);
        return bandwidth.aggregate().stream().map(site -> new SiteTraffic(site.siteId(), site.bytesIn(),
                site.bytesOut())).sorted(Comparator.comparing(SiteTraffic::siteId)).toList();
    }

    private static LocalDate date(String field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw new OperationException(OperationException.Kind.INVALID, "activity.invalid-filter",
                    "'" + field + "' must be a date as YYYY-MM-DD, such as 2026-12-23.", field, Map.of());
        }
    }

    /** One activity entry. */
    public record Entry(
            @Schema(description = "When it happened.") OffsetDateTime time,
            @Schema(description = "Who: a username, or `api:<token-id>` for a token.") String actor,
            @Schema(description = "What, such as `platform.settings-changed`.") String action,
            @Schema(description = "The detail written with it; for a token it ends with `via=api token=… issuer=… "
                    + "ip=…`.") String detail) {
    }

    /**
     * @param items     the entries, newest first
     * @param next      the cursor of the next page, or {@code null} on the last
     * @param truncated whether the scan stopped at its limit before the whole log was read
     */
    public record ActivityPage(
            @Schema(description = "The entries, newest first.") List<Entry> items,
            @Schema(description = "The cursor for the next page; `null` on the last page.", nullable = true)
            String next,
            @Schema(description = "`true` when the scan stopped at its limit before reading the whole log: narrow the "
                    + "filter (a date range) to see older entries.") boolean truncated) {
    }

    /** One site's traffic. */
    public record SiteTraffic(
            @Schema(description = "The site.") String siteId,
            @Schema(description = "Bytes received.") long bytesIn,
            @Schema(description = "Bytes sent.") long bytesOut) {
    }
}
