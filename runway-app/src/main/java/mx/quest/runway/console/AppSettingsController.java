package mx.quest.runway.console;

import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.ops.platform.PlatformSettingsOperations;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.system.SystemOperations;
import java.util.List;
import mx.quest.runway.platform.HostSettings;
import mx.quest.runway.platform.PlatformSettings;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.RunwaySecurityProperties;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.web.CompressionFilter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The application-realm <b>Settings</b> screen ({@code /__app/settings}) — platform-wide operator settings
 * held in {@code external/platform.yml} ({@link PlatformSettingsStore}), not per-tenant and outside every
 * tenant folder. Saving and the mail test go through {@link PlatformSettingsOperations}, which the admin API calls
 * too and which holds the rules below (validation, the secret-follows-its-server rule, the activity line). A <b>platform</b> operation, gated to the master/wildcard admin via {@link PlatformAuthority}.
 *
 * <p>The settings:
 * <ul>
 *   <li><b>Default site</b> — the catch-all that answers requests whose Host isn't bound to another site.
 *       Applies immediately (site resolution reads it live).</li>
 *   <li><b>Password strength</b> — the Argon2id memory-cost profile. Applies to <b>new</b> hashes on the next
 *       restart (existing PHC hashes verify regardless).</li>
 *   <li><b>Node name</b> — a human-friendly identity for this node, shown on About. Blank defers to the
 *       {@code runway.node.name} config, else the host name. Applies immediately.</li>
 *   <li><b>Response compression</b> — a master switch plus per-encoding Brotli / gzip switches. Applies
 *       immediately: {@link CompressionFilter} resolves them live per request.</li>
 *   <li><b>Platform mail (SMTP)</b> — the account used for application-level messages (password recovery, and
 *       any future operator notifications) for BOTH realms; never for site-generated mail. It signs in with a
 *       password or with an OAuth2 token (XOAUTH2, for Microsoft 365). The password and the OAuth2 client secret
 *       are stored {@code ENC(...)}-encrypted ({@link SecretCipher}) and masked on the form (a blank field on save
 *       keeps the stored secret). A "Send test email" action verifies the account, and says when the token rather
 *       than the mail server failed. Applies immediately.</li>
 * </ul>
 *
 * <p>Plus one maintenance action, <b>Clear template cache</b> ({@link #clearTemplateCache}). It sits here rather
 * than on the read-only About page because it mutates server state and needs this screen's platform-admin gate.
 */
@Controller
public class AppSettingsController {

    private final PlatformSettingsStore platform;
    private final SiteStore sites;
    private final RunwaySecurityProperties security;
    private final PlatformAuthority platformAuthority;
    private final CompressionFilter compression;
    private final PlatformSettingsOperations settings;
    private final SystemOperations system;
    private final MessageSource messages;
    private final HostSettings host;
    private final mx.quest.runway.ops.signin.SignInOperations signIn;

    private static final String COMPRESSION_ENABLED = PlatformSettingsOperations.COMPRESSION_ENABLED;
    private static final String BROTLI_ENABLED = PlatformSettingsOperations.BROTLI_ENABLED;
    private static final String GZIP_ENABLED = PlatformSettingsOperations.GZIP_ENABLED;

    public AppSettingsController(PlatformSettingsStore platform, SiteStore sites,
                                 RunwaySecurityProperties security, PlatformAuthority platformAuthority,
                                 CompressionFilter compression, PlatformSettingsOperations settings,
                                 SystemOperations system,
                                 @Qualifier("operatorAwareMessageSource") MessageSource messages,
                                 HostSettings host, mx.quest.runway.ops.signin.SignInOperations signIn) {
        this.signIn = signIn;
        this.host = host;
        this.system = system;
        this.messages = messages;
        this.platform = platform;
        this.sites = sites;
        this.security = security;
        this.platformAuthority = platformAuthority;
        this.compression = compression;
        this.settings = settings;
    }

    @GetMapping("/__app/settings")
    public String form(Authentication authentication, Model model) {
        platformAuthority.require(authentication);
        populate(model, platform.get());
        model.addAttribute("signIn", signIn.platform(ConsoleCallers.platform(authentication)));
        model.addAttribute("mailChangedBy", platform.get().mailChangedBy());
        model.addAttribute("mailAccountShown", PlatformSettingsOperations.mailFingerprint(platform.get().smtp()));
        model.addAttribute("isSuperadmin", authentication.getPrincipal() instanceof RunwayUserDetails self
                && self.principalId().equals(security.getAppMasterId()));
        model.addAttribute("contentTemplate", "operator/app/settings");
        model.addAttribute("pageTitleKey", "op.settings.platform.title");
        return "operator/op-layout";
    }

    @PostMapping("/__app/settings")
    public String save(@RequestParam(required = false) String defaultSiteId,
                       @RequestParam(required = false) String passwordStrength,
                       @RequestParam(required = false) String nodeName,
                       @RequestParam(name = "compressionEnabled", defaultValue = "false") boolean compressionEnabled,
                       @RequestParam(name = "brotliEnabled", defaultValue = "false") boolean brotliEnabled,
                       @RequestParam(name = "gzipEnabled", defaultValue = "false") boolean gzipEnabled,
                       @RequestParam(required = false) String smtpHost,
                       @RequestParam(required = false) String smtpPort,
                       @RequestParam(name = "smtpAuth", defaultValue = "false") boolean smtpAuth,
                       @RequestParam(required = false) String smtpUsername,
                       @RequestParam(required = false) String smtpPassword,
                       @RequestParam(required = false) String smtpFrom,
                       @RequestParam(name = "smtpStarttls", defaultValue = "false") boolean smtpStarttls,
                       @RequestParam(name = "smtpSsl", defaultValue = "false") boolean smtpSsl,
                       @RequestParam(required = false) String smtpAuthMethod,
                       @RequestParam(required = false) String smtpOauthTokenUrl,
                       @RequestParam(required = false) String smtpOauthClientId,
                       @RequestParam(required = false) String smtpOauthClientSecret,
                       @RequestParam(required = false) String smtpOauthScope,
                       Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            // The form always submits every field (an unchecked checkbox as false), so each is a set value; a
            // blank secret field keeps the stored one, which the operation does with a blank value. A switch the
            // server itself sets is shown locked: its stored value, if any, is dropped (one home per setting).
            PlatformSettingsOperations.SmtpChange smtp = new PlatformSettingsOperations.SmtpChange(
                    Patch.of(smtpHost), Patch.of(PlatformSettingsOperations.port(smtpPort)), Patch.of(smtpAuth),
                    Patch.of(smtpUsername), Patch.of(smtpPassword), Patch.of(smtpFrom), Patch.of(smtpStarttls),
                    Patch.of(smtpSsl), Patch.of(smtpAuthMethod), Patch.of(smtpOauthTokenUrl),
                    Patch.of(smtpOauthClientId), Patch.of(smtpOauthClientSecret), Patch.of(smtpOauthScope));
            PlatformSettingsOperations.Saved saved = settings.update(ConsoleCallers.platform(authentication),
                    new PlatformSettingsOperations.Change(Patch.of(defaultSiteId), Patch.of(passwordStrength),
                            Patch.of(nodeName), unlessLocked(PlatformSettingsOperations.COMPRESSION_ENABLED,
                            compressionEnabled), unlessLocked(PlatformSettingsOperations.BROTLI_ENABLED, brotliEnabled),
                            unlessLocked(PlatformSettingsOperations.GZIP_ENABLED, gzipEnabled), Patch.of(smtp)),
                    Mode.APPLY);
            List<String> cleared = saved.cleared();
            redirect.addFlashAttribute("flash", cleared.isEmpty() ? "Platform settings saved."
                    : "Platform settings saved. The stored " + String.join(" and ", cleared)
                            + " was cleared because the server it is sent to changed: enter it again.");
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", refused.getMessage());
        }
        return "redirect:/__app/settings";
    }

    /** Sets who must have a second factor, and how long a browser is remembered on this console. */
    @PostMapping("/__app/settings/sign-in")
    public String saveSignIn(@RequestParam(defaultValue = "false") boolean required,
                             @RequestParam(defaultValue = "false") boolean requiredOnSites,
                             @RequestParam(required = false) Long rememberDays, Authentication authentication,
                             RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            signIn.editPlatform(ConsoleCallers.platform(authentication), Patch.of(required), Patch.of(requiredOnSites),
                    Patch.of(rememberDays), Mode.APPLY);
            redirect.addFlashAttribute("flash", messages.getMessage("op.signIn.saved", null,
                    "Sign-in settings saved.", LocaleContextHolder.getLocale()));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        } catch (java.io.UncheckedIOException e) {
            redirect.addFlashAttribute("error", e.getMessage()); // a failed write: never a 500
        }
        return "redirect:/__app/settings";
    }

    /** The submitted switch; for one the server sets, {@code null}: no value of the console's is kept for it. */
    private Patch<Boolean> unlessLocked(String key, boolean value) {
        return Patch.of(host.setOnHost(key) ? null : value);
    }

    /**
     * Sends a diagnostic message through the platform relay to verify the SMTP account from the console, through
     * {@link PlatformSettingsOperations#testEmail}, the operation the admin API calls too. The recipient defaults to
     * the configured From address when {@code testTo} is blank.
     */
    @PostMapping("/__app/settings/test-email")
    public String testEmail(@RequestParam(required = false) String testTo,
                            Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            PlatformSettingsOperations.TestEmailSent sent = settings.testEmail(
                    ConsoleCallers.platform(authentication), testTo, Mode.APPLY);
            redirect.addFlashAttribute("flash", "Test email sent to " + sent.to() + ".");
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", refused.getMessage());
        }
        return "redirect:/__app/settings";
    }

    /**
     * The application superadmin confirms a mail account someone else changed
     * ({@link PlatformSettingsOperations#confirmMail}), so password-reset links for their account are mailed again.
     */
    @PostMapping("/__app/settings/confirm-mail")
    public String confirmMail(@RequestParam(defaultValue = "") String account, Authentication authentication,
                              RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            settings.confirmMail(ConsoleCallers.platform(authentication), account);
            redirect.addFlashAttribute("flash", messages.getMessage("op.settings.platform.smtp.confirmed", null,
                    "Platform mail account confirmed.", LocaleContextHolder.getLocale()));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        }
        return "redirect:/__app/settings";
    }

    /**
     * Clears the parsed-template cache through {@link SystemOperations#clearTemplateCache}, the operation the admin
     * API calls too. Runway runs the Thymeleaf cache
     * ON, evicts precisely on every console edit, and re-reads a template whose file changed on disk on its next use
     * ({@code FileStampValidity}), so this is not needed in normal use; it is a backstop (e.g. a file system whose
     * timestamps cannot be trusted). It affects <b>this node only</b> — on a cluster, run it on
     * each node. Harmless: the next request of each page re-parses its template. Platform-admin gated like the
     * rest of this screen (the operation checks {@code CONFIGURE_PLATFORM}, which only they hold), and recorded in
     * the activity log by the operation.
     */
    @PostMapping("/__app/settings/clear-template-cache")
    public String clearTemplateCache(Authentication authentication, RedirectAttributes redirect) {
        platformAuthority.require(authentication);
        try {
            system.clearTemplateCache(ConsoleCallers.platform(authentication), Mode.APPLY);
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", refused.getMessage());
            return "redirect:/__app/settings";
        }
        redirect.addFlashAttribute("flash", messages.getMessage("op.settings.platform.cache.cleared", null,
                "Template cache cleared.", LocaleContextHolder.getLocale()));
        return "redirect:/__app/settings";
    }

    private void populate(Model model, PlatformSettings current) {
        model.addAttribute("sites", sites.findAll());
        model.addAttribute("currentDefaultSiteId", current.defaultSite().orElse(""));
        model.addAttribute("passwordStrengths", PasswordStrength.values());
        model.addAttribute("currentPasswordStrength", current.strength().orElse(""));
        // The profile in force when no override is set (the config default) — shown as the effective baseline.
        model.addAttribute("configDefaultStrength", security.getPasswordStrength().name());
        model.addAttribute("currentNodeName", current.node().orElse(""));
        // Compression switches seed from the EFFECTIVE current state (platform override, else config default),
        // read from the filter so the form and the running behaviour never disagree.
        model.addAttribute("compressionEnabled", compression.enabled());
        model.addAttribute("brotliEnabled", compression.brotliOn());
        model.addAttribute("gzipEnabled", compression.gzipOn());
        // A switch the server itself sets is shown locked, with where it is set.
        model.addAttribute("compLock", host.origin(COMPRESSION_ENABLED).orElse(null));
        model.addAttribute("brotliLock", host.origin(BROTLI_ENABLED).orElse(null));
        model.addAttribute("gzipLock", host.origin(GZIP_ENABLED).orElse(null));
        model.addAttribute("brotliNativeAvailable", compression.brotliNativeAvailable());
        // Platform mail: seed the visible fields; the secret is NEVER sent to the form — only a "configured" flag.
        PlatformSettings.Smtp smtp = current.smtp();
        model.addAttribute("smtpHost", smtp != null ? orEmpty(smtp.host()) : "");
        model.addAttribute("smtpPort", smtp != null ? smtp.port() : null);
        model.addAttribute("smtpAuth", smtp != null && Boolean.TRUE.equals(smtp.auth()));
        model.addAttribute("smtpUsername", smtp != null ? orEmpty(smtp.username()) : "");
        model.addAttribute("smtpFrom", smtp != null ? orEmpty(smtp.from()) : "");
        model.addAttribute("smtpStarttls", smtp != null && Boolean.TRUE.equals(smtp.starttls()));
        model.addAttribute("smtpSsl", smtp != null && Boolean.TRUE.equals(smtp.ssl()));
        model.addAttribute("smtpPasswordConfigured",
                smtp != null && smtp.password() != null && !smtp.password().isBlank());
        model.addAttribute("smtpAuthMethod", smtp != null && PlatformSettings.Smtp.AUTH_OAUTH2.equals(smtp.authMethod())
                ? PlatformSettings.Smtp.AUTH_OAUTH2 : PlatformSettings.Smtp.AUTH_PASSWORD);
        model.addAttribute("smtpOauthTokenUrl", smtp != null ? orEmpty(smtp.oauthTokenUrl()) : "");
        model.addAttribute("smtpOauthClientId", smtp != null ? orEmpty(smtp.oauthClientId()) : "");
        model.addAttribute("smtpOauthScope", smtp != null ? orEmpty(smtp.oauthScope()) : "");
        model.addAttribute("smtpOauthSecretConfigured",
                smtp != null && smtp.oauthClientSecret() != null && !smtp.oauthClientSecret().isBlank());
        model.addAttribute("smtpConfigured", smtp != null && smtp.isConfigured());
    }

    /** Trims and maps blank to {@code null} (blank = "unset this setting"). */
    private static String normalize(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
