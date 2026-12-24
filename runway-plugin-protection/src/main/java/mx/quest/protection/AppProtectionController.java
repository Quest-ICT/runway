package mx.quest.protection;

import mx.quest.runway.console.ConsoleCallers;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.Patch;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The <b>save</b> handler for the app-scope login-protection policy ({@link ProtectionSettings}) that governs the
 * <b>operator login</b>: the honeypot switch, the per-IP lockout thresholds, and the external CAPTCHA (provider,
 * public site key, secret, v3 score threshold). It edits <b>only</b> the app scope — never any tenant's per-site
 * config.
 *
 * <p>There is no standalone screen: the controls render as the plugin's own <b>panel</b> ({@code templates/
 * admin-app.html}, bound via {@link AppProtectionPanel}) on the kernel's plugin-settings page
 * ({@code /__app/plugins/protection/settings}) — a plugin's config lives on its own settings page, not a bespoke
 * menu entry. This controller only accepts the panel's POST and redirects back to that page. Gated by the plugin's
 * own {@code protection|settings} control point (app realm; the app master/wildcard admin always passes).
 *
 * <p><b>The same rules as the admin API.</b> The save goes through {@link ProtectionOperations#updateApp}: the same
 * validation (a known CAPTCHA mode, a score of 0.0 to 1.0), the same atomic merge into the settings in force and the
 * same {@code protection.settings-changed} activity line, written only when a field changed. A refusal is shown as
 * the error flash, in the operator's language.
 *
 * <p><b>Immediate apply.</b> A save updates {@link ProtectionConfigStore}'s live app snapshot and persists it, so
 * the login gate and form guard — which read the store fresh on every check — see the change on the next login
 * with no restart.
 *
 * <p><b>Secret handling.</b> The captcha secret is <b>masked</b> in the panel (a boolean "configured?" flag, never
 * the plaintext or the {@code ENC(...)} blob), and a <b>blank</b> secret field on POST <b>keeps</b> the stored
 * secret (only a non-blank value replaces it, encrypted at rest).
 *
 * <p><b>Fail-safe validation.</b> The lockout thresholds are floored to sane positives before saving (a value
 * {@code ≤ 0} falls back to the {@link ProtectionSettings} defaults through its canonical constructor), so a save
 * can never persist a config that would lock every operator out irrecoverably.
 */
@Controller
public class AppProtectionController {

    /** Where the panel lives — the POST redirects back here so the flash shows on the plugin settings page. */
    static final String SETTINGS_PAGE = "/__app/plugins/protection/settings";

    private final ProtectionOperations operations;
    private final MessageSource messages;

    public AppProtectionController(ProtectionOperations operations,
                                   @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.operations = operations;
        this.messages = messages;
    }

    @PostMapping("/__app/protection")
    @PreAuthorize("@authz.may('protection|settings')")
    public String save(@RequestParam(name = "honeypotEnabled", defaultValue = "false") boolean honeypotEnabled,
                       @RequestParam(defaultValue = "0") int maxAttempts,
                       @RequestParam(defaultValue = "0") int windowSeconds,
                       @RequestParam(defaultValue = "0") int lockoutSeconds,
                       @RequestParam(name = "captchaEnabled", defaultValue = "false") boolean captchaEnabled,
                       @RequestParam(required = false) String provider,
                       @RequestParam(required = false) String siteKey,
                       @RequestParam(required = false) String secretKey,
                       @RequestParam(defaultValue = "0.5") double scoreThreshold,
                       RedirectAttributes redirect) {
        // The panel posts the whole form, so every field is named; a blank secret keeps the stored one.
        ProtectionOperations.Change change = new ProtectionOperations.Change(Patch.of(honeypotEnabled),
                Patch.of(maxAttempts), Patch.of(windowSeconds), Patch.of(lockoutSeconds), Patch.of(captchaEnabled),
                Patch.of(provider), Patch.of(siteKey), Patch.of(secretKey), Patch.of(scoreThreshold));
        try {
            operations.updateApp(ProtectionOperations.consoleCaller(null), change, Mode.APPLY);
            redirect.addFlashAttribute("flash", message("protection.screen.saved", "Protection settings saved."));
        } catch (OperationException refused) {
            redirect.addFlashAttribute("error", ConsoleCallers.message(messages, refused));
        }
        return "redirect:" + SETTINGS_PAGE;
    }

    private String message(String key, String fallback) {
        return messages.getMessage(key, null, fallback, LocaleContextHolder.getLocale());
    }
}
