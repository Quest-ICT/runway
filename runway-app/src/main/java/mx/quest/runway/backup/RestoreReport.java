package mx.quest.runway.backup;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * What a restore did, or for a dry run would do, as data. It
 * never carries a password hash, an e-mail address or a secret.
 *
 * @param siteId        the site restored or created
 * @param archiveSiteId the site the archive was taken from
 * @param purpose       the archive's purpose ({@code full} or {@code transfer}), or {@code null} for an older archive
 * @param formatVersion the archive's format version
 * @param dryRun        nothing was changed
 * @param users         the accounts outcome
 * @param routing       the routing outcome
 * @param searchEngines whether the site is hidden from search engines after the restore, and why
 * @param participants  each plugin's data in the archive, and what became of it
 * @param entries       how many files the archive holds
 * @param totalBytes    their uncompressed size
 * @param largestBytes  the largest one's uncompressed size
 * @param warnings      what the restore logged, or would log, as a warning
 */
public record RestoreReport(
        @Schema(description = "The site restored or created.") String siteId,
        @Schema(description = "The site the archive was taken from.") String archiveSiteId,
        @Schema(description = "The archive's purpose (`full` or `transfer`), or `null` for an older archive.",
                nullable = true)
                String purpose,
        @Schema(description = "The archive's format version.") int formatVersion,
        @Schema(description = "Nothing was changed.") boolean dryRun,
        @Schema(description = "The accounts outcome.") UsersOutcome users,
        @Schema(description = "The routing outcome.") RoutingOutcome routing,
        @Schema(description = "Whether the site is hidden from search engines after the restore, and why.")
                SearchEnginesOutcome searchEngines,
        @Schema(description = "Each plugin's data in the archive, and what became of it.")
                List<ParticipantOutcome> participants,
        @Schema(description = "How many files the archive holds.") int entries,
        @Schema(description = "Their uncompressed size.") long totalBytes,
        @Schema(description = "The largest one's uncompressed size.") long largestBytes,
        @Schema(description = "What the restore logged, or would log, as a warning.") List<String> warnings) {

    public RestoreReport {
        participants = List.copyOf(participants);
        warnings = List.copyOf(warnings);
    }

    /**
     * @param mode     {@code replace}, {@code keep}, {@code disable} or {@code none}
     * @param accounts the site's accounts after the restore (for {@code keep}, the site's own)
     */
    public record UsersOutcome(
            @Schema(description = "`replace`, `keep`, `disable` or `none`.") String mode,
            @Schema(description = "The site's accounts after the restore (for `keep`, the site's own).")
                    List<Account> accounts) {
        public UsersOutcome {
            accounts = List.copyOf(accounts);
        }
    }

    /**
     * One account, without its hash or e-mail address.
     *
     * @param username its login name
     * @param tier     its tier role ({@code ADMIN}, {@code EDITOR}, …), or {@code null}
     * @param enabled  it may sign in
     */
    public record Account(
            @Schema(description = "Its login name.") String username,
            @Schema(description = "Its tier role (`ADMIN`, `EDITOR`, …), or `null`.", nullable = true) String tier,
            @Schema(description = "It may sign in.") boolean enabled) {
    }

    /**
     * @param mode     {@code keep} or {@code archive}
     * @param hosts    the hosts the site answers on after the restore
     * @param baseUrl  its base URL after the restore, or {@code null} when derived
     * @param released the archive's hosts left out because another site answers on them
     * @param consoleUrl the address of the site's own console after the restore, or {@code null} when it is on the
     *                 public hosts
     */
    public record RoutingOutcome(
            @Schema(description = "`keep` or `archive`.") String mode,
            @Schema(description = "The hosts the site answers on after the restore.") List<String> hosts,
            @Schema(description = "Its base URL after the restore, or `null` when derived.",
                    nullable = true) String baseUrl,
            @Schema(description = "The archive's hosts left out because another site answers on them.")
                    List<String> released,
            @Schema(description = "The address of the site's own console after the restore, or `null` when it answers "
                    + "on the public hosts.", nullable = true) String consoleUrl) {
        public RoutingOutcome {
            hosts = List.copyOf(hosts);
            released = List.copyOf(released);
        }
    }

    /**
     * @param mode    {@code from-backup} or {@code keep} for a restore; {@code from-backup} or {@code hidden} for a new
     *                site
     * @param archive what the archive records: {@code visible} or {@code hidden} ({@code visible} for an archive taken
     *                before the setting existed)
     * @param result  the site's setting after the restore: {@code visible} or {@code hidden}
     * @param before  the site's setting before the restore, or {@code null} for a new site or an unreadable record
     */
    public record SearchEnginesOutcome(
            @Schema(description = "`from-backup` (the archive's setting) or `keep` (the site's own stays) for a "
                    + "restore; `from-backup` or `hidden` (hidden whatever the archive says) for a new site.")
            String mode,
            @Schema(description = "What the archive records: `visible` or `hidden` (`visible` for an archive taken "
                    + "before the setting existed).") String archive,
            @Schema(description = "The site's setting after the restore: `visible` or `hidden`.") String result,
            @Schema(description = "The site's setting before the restore, or `null` for a new site or when its record "
                    + "could not be read. `hidden` before and `visible` after: the restore made the site visible to "
                    + "search engines again.", nullable = true) String before) {

        /** An outcome with no setting before it: a new site. */
        public SearchEnginesOutcome(String mode, String archive, String result) {
            this(mode, archive, result, null);
        }

        /** Whether the restore made a site hidden from search engines visible again. */
        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean exposed() {
            return "hidden".equals(before) && "visible".equals(result);
        }
    }

    /**
     * @param key     the participant's key in the archive
     * @param outcome {@code imported}, {@code failed}, {@code not-installed} (its plugin is absent here, so its data
     *                is skipped) or, in a dry run, {@code offered} (whether its import would succeed cannot be known
     *                beforehand)
     */
    public record ParticipantOutcome(
            @Schema(description = "The participant's key in the archive.") String key,
            @Schema(description = "`imported`, `failed`, `not-installed` (its plugin is absent here, so its data is "
                    + "skipped) or, in a dry run, `offered` (whether its import would succeed cannot be known "
                    + "beforehand).") String outcome) {
    }
}
