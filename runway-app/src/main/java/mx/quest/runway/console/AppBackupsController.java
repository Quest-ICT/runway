package mx.quest.runway.console;

import mx.quest.runway.backup.RestoreOptions;
import mx.quest.runway.backup.SiteMismatchException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import mx.quest.runway.backup.BackupService;
import mx.quest.runway.backup.BackupService.StoredBackup;
import mx.quest.runway.backup.UnsupportedBackupFormatException;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteHosts;
import mx.quest.runway.site.SiteStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The application console's backups screen ({@code /__app/backups}): the operator can back up, download and
 * restore <b>any</b> site (not just its own), and <b>create a new site from an uploaded backup</b> (cloning or
 * migrating). Gated to platform superadmins via {@link PlatformAuthority} — these are cross-tenant operations.
 */
@Controller
public class AppBackupsController {

    private static final Logger log = LoggerFactory.getLogger(AppBackupsController.class);

    private final SiteStore sites;
    private final BackupService backups;
    private final PlatformAuthority platformAuthority;
    private final MessageSource messages;
    private final mx.quest.runway.web.UploadLimits uploadLimits;
    private final AppActivityLog activity;

    private final mx.quest.runway.backup.BackupProperties policy;
    private final mx.quest.runway.platform.PlatformSettingsStore platform;

    public AppBackupsController(SiteStore sites, BackupService backups, PlatformAuthority platformAuthority,
                               @Qualifier("operatorAwareMessageSource") MessageSource messages,
                               AppActivityLog activity, mx.quest.runway.backup.BackupProperties policy,
                               mx.quest.runway.platform.PlatformSettingsStore platform,
                               mx.quest.runway.web.UploadLimits uploadLimits) {
        this.uploadLimits = uploadLimits;
        this.platform = platform;
        this.policy = policy;
        this.sites = sites;
        this.backups = backups;
        this.platformAuthority = platformAuthority;
        this.messages = messages;
        this.activity = activity;
    }

    /** Flash attribute naming the site whose hosts the Backups screen shows for review after a restore. */
    static final String REVIEW_HOSTS = "reviewHostsOf";
    /** Flash: the restore kept the site's own hosts, so the review panel must not say the backup's were applied. */
    static final String REVIEW_KEPT = "reviewHostsKept";

    /** One site row: its id, the backups stored for it on the server, and whether it is hidden from search engines. */
    public record SiteBackups(String siteId, List<StoredBackup> stored, boolean hidden) {
    }

    @GetMapping("/__app/backups")
    public String view(Authentication authentication, Model model) {
        platformAuthority.require(authentication);
        List<SiteBackups> rows = new ArrayList<>();
        for (Site site : sites.findAll()) {
            rows.add(new SiteBackups(site.id(), backups.list(site.id()), site.hiddenFromSearchEngines()));
        }
        model.addAttribute("rows", rows);
        // After a restore (or a site created from a backup), how the site is reached now: the hosts and base URL may
        // have come from the backup, so they are shown for review with the editor, read from the store as they stand.
        if (model.getAttribute(REVIEW_HOSTS) instanceof String reviewed) {
            sites.find(reviewed).ifPresent(site -> {
                model.addAttribute("reviewSite", site);
                // A site with no host is reached only if it is the default (catch-all) site; otherwise not at all.
                model.addAttribute("reviewIsDefault", platform.get().defaultSite().filter(reviewed::equals).isPresent());
            });
        }
        // Shown, not edited: a server folder that receives every site's archives is the host's (settings-homes.yml).
        String offsite = policy.getOffsiteDir();
        model.addAttribute("offsiteDir", offsite == null || offsite.isBlank() ? null : offsite.trim());
        model.addAttribute("contentTemplate", "operator/app/backups");
        model.addAttribute("pageTitleKey", "op.appbackups.title");
        return "operator/op-layout";
    }

    /** Stream a fresh backup of any site. */
    @GetMapping("/__app/backups/{siteId}/download")
    public void download(@PathVariable String siteId, Authentication authentication, HttpServletRequest request,
                         HttpServletResponse response) throws IOException {
        platformAuthority.require(authentication);
        if (!sites.exists(siteId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such site");
        }
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + siteId + "-backup-" + LocalDate.now() + ".zip\"");
        if (TenantBackupsController.isHead(request)) {
            return; // the headers only: no archive is built, and nothing is downloaded
        }
        backups.backup(siteId, response.getOutputStream());
        activity.record(authentication.getName(), "backup.downloaded", siteId + " (full)");
    }

    /** Stream a <b>transfer</b> archive of any site — no credentials, accounts or origin hostnames. */
    @GetMapping("/__app/backups/{siteId}/download-transfer")
    public void downloadForTransfer(@PathVariable String siteId, Authentication authentication,
                                    HttpServletRequest request, HttpServletResponse response) throws IOException {
        platformAuthority.require(authentication);
        if (!sites.exists(siteId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such site");
        }
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + siteId + "-transfer-" + LocalDate.now() + ".zip\"");
        if (TenantBackupsController.isHead(request)) {
            return;
        }
        backups.backup(siteId, response.getOutputStream(), BackupService.BackupPurpose.TRANSFER);
        activity.record(authentication.getName(), "backup.downloaded", siteId + " (transfer)");
    }

    /** Save a stored backup of any site on the server. */
    @PostMapping("/__app/backups/{siteId}/save")
    public String save(@PathVariable String siteId, Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            String name = backups.create(siteId);
            activity.record(authentication.getName(), "backup.saved", siteId + "/" + name);
            redirect.addFlashAttribute("flash", message("op.appbackups.saved", "Backup saved.") + " " + name);
        } catch (IOException | RuntimeException e) {
            redirect.addFlashAttribute("error", message("op.appbackups.failed", "Backup failed."));
        }
        return "redirect:/__app/backups";
    }

    /** Restore any site from an uploaded backup (replaces that site). */
    @PostMapping("/__app/backups/{siteId}/restore")
    public String restoreUpload(@PathVariable String siteId, @RequestParam("file") MultipartFile file,
                                @RequestParam(defaultValue = "replace") String users,
                                @RequestParam(defaultValue = "archive") String routing,
                                @RequestParam(defaultValue = "from-backup") String searchEngines,
                                @RequestParam(defaultValue = "") String fromSite,
                                Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        if (file == null || file.isEmpty()) {
            redirect.addFlashAttribute("error", message("op.appbackups.noFile", "Choose a backup file."));
            return "redirect:/__app/backups";
        }
        if (mx.quest.runway.web.UploadLimits.over(file.getSize(), uploadLimits.backupBytes())) {
            redirect.addFlashAttribute("error", tooLarge(uploadLimits.backupBytes()));
            return "redirect:/__app/backups";
        }
        try (InputStream in = file.getInputStream()) {
            String other = fromSite.strip();
            // With another site named, the site keeps its own hosts and search-engines setting whatever the two lists say:
            // the field's hint says so, and the page then shows the hosts the site kept.
            RestoreOptions options = other.isEmpty() || other.equals(siteId)
                    ? RestoreOptions.platform(usersChoice(users), routingChoice(routing)).withSearchEngines(
                            mx.quest.runway.ops.backups.BackupOperations.searchEnginesChoice(searchEngines))
                    : RestoreOptions.fromOtherSite(usersChoice(users), other);
            var report = backups.restore(siteId, in, options);
            activity.record(authentication.getName(), "site.restored", siteId + " (upload) " + describe(options));
            redirect.addFlashAttribute("flash", restoredMessage(report));
            redirect.addFlashAttribute(REVIEW_HOSTS, siteId);
            redirect.addFlashAttribute(REVIEW_KEPT, options.routing() == RestoreOptions.Routing.KEEP);
        } catch (UnsupportedBackupFormatException e) {
            redirect.addFlashAttribute("error", newerFormat(e));
        } catch (SiteMismatchException e) {
            redirect.addFlashAttribute("error", mismatch(messages, "op.restore.mismatchPlatform", e));
        } catch (IOException | RuntimeException e) {
            log.warn("app-realm restore-from-upload failed for {}", siteId, e);
            redirect.addFlashAttribute("error", message("op.appbackups.restoreFailed", "Restore failed."));
        }
        return "redirect:/__app/backups";
    }

    /** Restore a site from one of its stored backups. */
    @PostMapping("/__app/backups/{siteId}/{name}/restore")
    public String restoreStored(@PathVariable String siteId, @PathVariable String name,
                                @RequestParam(defaultValue = "replace") String users,
                                @RequestParam(defaultValue = "archive") String routing,
                                @RequestParam(defaultValue = "from-backup") String searchEngines,
                                Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            RestoreOptions options = RestoreOptions.platform(usersChoice(users), routingChoice(routing))
                    .withSearchEngines(mx.quest.runway.ops.backups.BackupOperations.searchEnginesChoice(searchEngines));
            var report = backups.restoreStored(siteId, name, options);
            activity.record(authentication.getName(), "site.restored", siteId + "/" + name + " " + describe(options));
            redirect.addFlashAttribute("flash", restoredMessage(report));
            redirect.addFlashAttribute(REVIEW_HOSTS, siteId);
            redirect.addFlashAttribute(REVIEW_KEPT, options.routing() == RestoreOptions.Routing.KEEP);
        } catch (UnsupportedBackupFormatException e) {
            redirect.addFlashAttribute("error", newerFormat(e));
        } catch (SiteMismatchException e) {
            redirect.addFlashAttribute("error", mismatch(messages, e));
        } catch (IOException | RuntimeException e) {
            redirect.addFlashAttribute("error", message("op.appbackups.restoreFailed", "Restore failed."));
        }
        return "redirect:/__app/backups";
    }

    /** Delete a stored backup. */
    @PostMapping("/__app/backups/{siteId}/{name}/delete")
    public String deleteStored(@PathVariable String siteId, @PathVariable String name,
                               Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        backups.delete(siteId, name);
        activity.record(authentication.getName(), "backup.deleted", siteId + "/" + name);
        redirect.addFlashAttribute("flash", message("op.appbackups.deleted", "Backup deleted."));
        return "redirect:/__app/backups";
    }

    /** Create a NEW site from an uploaded backup — cloning or migrating a site under a new identity. */
    @PostMapping("/__app/backups/create-site")
    public String createSite(@RequestParam String newId, @RequestParam(required = false) String name,
                             @RequestParam(required = false) String hosts, @RequestParam("file") MultipartFile file,
                             @RequestParam(defaultValue = "replace") String users,
                             @RequestParam(defaultValue = "from-backup") String searchEngines,
                             Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        RestoreOptions.SearchEnginesChoice engines;
        try {
            engines = mx.quest.runway.ops.backups.BackupOperations.newSiteSearchEnginesChoice(searchEngines);
        } catch (mx.quest.runway.ops.OperationException badChoice) {
            redirect.addFlashAttribute("error", message("op.appbackups.createFailed", "Could not create the site."));
            return "redirect:/__app/backups";
        }
        if (file == null || file.isEmpty()) {
            redirect.addFlashAttribute("error", message("op.appbackups.noFile", "Choose a backup file."));
            return "redirect:/__app/backups";
        }
        if (mx.quest.runway.web.UploadLimits.over(file.getSize(), uploadLimits.backupBytes())) {
            redirect.addFlashAttribute("error", tooLarge(uploadLimits.backupBytes()));
            return "redirect:/__app/backups";
        }
        try {
            // Checked here first so a bad or claimed host is reported as such, not as an unusable site id (the
            // service checks again under the host lock when it saves).
            SiteHosts.requireUnclaimed(sites, newId.strip(), SiteHosts.normalize(splitHosts(hosts)));
        } catch (IllegalArgumentException badHost) {
            redirect.addFlashAttribute("error", message("op.appbackups.badHosts", "Those hosts cannot be used:")
                    + " " + badHost.getMessage());
            return "redirect:/__app/backups";
        }
        try (InputStream in = file.getInputStream()) {
            RestoreOptions.Users accounts = usersChoice(users);
            var report = backups.createFromBackup(newId.strip(), name, splitHosts(hosts), in, accounts, engines);
            activity.record(authentication.getName(), "site.created-from-backup", newId.strip() + " users="
                    + accounts.name().toLowerCase(java.util.Locale.ROOT) + " searchEngines="
                    + report.searchEngines().result());
            redirect.addFlashAttribute("flash", message("op.appbackups.created", "Site created from backup.")
                    + notes(messages, report));
            redirect.addFlashAttribute(REVIEW_HOSTS, newId.strip());
        } catch (UnsupportedBackupFormatException e) {
            redirect.addFlashAttribute("error", newerFormat(e));
        } catch (IllegalStateException e) {
            redirect.addFlashAttribute("error", message("op.appbackups.exists", "A site with that id already exists."));
        } catch (IllegalArgumentException e) {
            redirect.addFlashAttribute("error", message("op.appbackups.badId", "That site id cannot be used."));
        } catch (IOException | RuntimeException e) {
            log.warn("create-site-from-backup failed for {}", newId, e);
            redirect.addFlashAttribute("error", message("op.appbackups.createFailed", "Could not create the site."));
        }
        return "redirect:/__app/backups";
    }

    /**
     * The accounts choice a restore or create form sent, preselected to today's behaviour.
     *
     * @throws IllegalArgumentException for a value the form never offers
     */
    static RestoreOptions.Users usersChoice(String value) {
        return RestoreOptions.Users.valueOf(value == null ? "REPLACE" : value.strip().toUpperCase(java.util.Locale.ROOT));
    }

    /** The routing choice a platform restore form sent. */
    static RestoreOptions.Routing routingChoice(String value) {
        return RestoreOptions.Routing.valueOf(value == null ? "ARCHIVE"
                : value.strip().toUpperCase(java.util.Locale.ROOT));
    }

    /** The choices as an activity line records them: the same words the admin API's restore writes. */
    static String describe(RestoreOptions options) {
        return mx.quest.runway.ops.backups.BackupOperations.describe(options);
    }

    /** "Site restored.", and when the restored site is hidden from search engines, a sentence saying so. */
    private String restoredMessage(mx.quest.runway.backup.RestoreReport report) {
        return message("op.appbackups.restored", "Site restored.") + notes(messages, report);
    }

    /** The report's warnings a person is told on the screen, in this order, each with its message. */
    private static final Map<String, String> NOTES = notes();

    /** Those that say it otherwise of a site just created, which had no accounts to keep. */
    private static final Map<String, String> NEW_SITE_NOTES = Map.of(
            BackupService.TWO_FACTOR_DAMAGED, "op.restore.twoFactor.damagedNewNote",
            BackupService.LINKS_DAMAGED, "op.restore.links.damagedNewNote");

    private static Map<String, String> notes() {
        Map<String, String> notes = new java.util.LinkedHashMap<>();
        notes.put(BackupService.NO_ACCOUNTS_LEFT, "op.restore.users.noneLeftNote");
        notes.put(BackupService.SUPERADMINS_LEFT_OUT, "op.restore.users.superadminsNote");
        notes.put(BackupService.SUPERADMINS_UNCHECKED, "op.restore.users.superadminsUncheckedNote");
        notes.put(BackupService.TWO_FACTOR_LOST, "op.restore.twoFactor.lostNote");
        notes.put(BackupService.TWO_FACTOR_DAMAGED, "op.restore.twoFactor.damagedNote");
        notes.put(BackupService.TWO_FACTOR_OLDER, "op.restore.twoFactor.olderNote");
        notes.put(BackupService.TWO_FACTOR_UNREADABLE, "op.restore.twoFactor.unreadableNote");
        notes.put(BackupService.TWO_FACTOR_NOT_REQUIRED, "op.restore.twoFactor.notRequiredNote");
        notes.put(BackupService.LINKS_LEFT_OUT, "op.restore.links.leftOutNote");
        notes.put(BackupService.LINKS_BROUGHT, "op.restore.links.broughtNote");
        notes.put(BackupService.LINKS_DAMAGED, "op.restore.links.damagedNote");
        notes.put(BackupService.LINKS_LOST, "op.restore.links.lostNote");
        notes.put(BackupService.LINK_AGAIN, "op.restore.links.againNote");
        notes.put(BackupService.NO_WAY_IN, "op.restore.users.noWayInNote");
        notes.put(BackupService.STRICT_POLICY_OFF, "op.restore.strict.offNote");
        notes.put(BackupService.STRICT_POLICY_ON, "op.restore.strict.onNote");
        return notes;
    }

    /**
     * What a person should know at once about a restore or create, as sentences after its confirmation, each with a space
     * before it (empty when there is nothing): the site ends up hidden from search engines, or was hidden and is visible
     * again; it has no accounts left; its accounts lost their second factor, or cannot use it on this server, or the site no
     * longer requires one; its links to sign-in providers changed, or somebody has no way in; its strict policy went on or
     * off. The archive decided each, and each is easy to miss.
     */
    static String notes(MessageSource messages, mx.quest.runway.backup.RestoreReport report) {
        if (report == null) {
            return "";
        }
        List<String> keys = new java.util.ArrayList<>();
        if (report.searchEngines() != null) {
            if (report.searchEngines().exposed()) {
                keys.add("op.restore.searchEngines.exposedNote");
            } else if ("hidden".equals(report.searchEngines().result())) {
                keys.add("op.restore.searchEngines.hiddenNote");
            }
        }
        boolean created = report.routing() != null && "new".equals(report.routing().mode());
        NOTES.forEach((warning, key) -> {
            if (report.warnings().contains(warning)) {
                keys.add(created ? NEW_SITE_NOTES.getOrDefault(warning, key) : key);
            }
        });
        StringBuilder out = new StringBuilder();
        keys.forEach(key -> out.append(' ').append(messages.getMessage(key, null, key,
                LocaleContextHolder.getLocale())));
        return out.toString();
    }

    /** The refusal of another site's archive, in the operator's language. */
    static String mismatch(MessageSource messages, SiteMismatchException e) {
        return mismatch(messages, "op.restore.mismatch", e);
    }

    private static String mismatch(MessageSource messages, String key, SiteMismatchException e) {
        return messages.getMessage(key, new Object[] {e.archiveSiteId(), e.targetSiteId()},
                e.getMessage(), LocaleContextHolder.getLocale());
    }

    private static List<String> splitHosts(String hosts) {
        if (hosts == null || hosts.isBlank()) {
            return List.of();
        }
        return Arrays.stream(hosts.split("[,\\s]+")).map(String::strip).filter(h -> !h.isEmpty()).toList();
    }

    private String message(String key, String fallback) {
        return messages.getMessage(key, null, fallback, LocaleContextHolder.getLocale());
    }

    /** The operator-facing refusal for an archive written by a newer Runway: what it is, and what to do. */
    private String newerFormat(UnsupportedBackupFormatException e) {
        return messages.getMessage("op.appbackups.newerFormat", new Object[] {e.found(), e.supported()},
                "This backup was made by a newer version of Runway. Upgrade Runway, then restore it.",
                LocaleContextHolder.getLocale());
    }

    /** The refusal for an upload over its kind's limit, in the console's language. */
    private String tooLarge(long limit) {
        String size = mx.quest.runway.web.UploadLimits.describe(limit);
        return messages.getMessage("op.upload.tooLarge", new Object[] {size},
                "The file is too large: this upload accepts at most " + size + ".",
                org.springframework.context.i18n.LocaleContextHolder.getLocale());
    }
}
