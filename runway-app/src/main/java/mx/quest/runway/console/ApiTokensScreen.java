package mx.quest.runway.console;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.token.ApiToken;
import mx.quest.runway.api.token.ApiTokenException;
import mx.quest.runway.api.token.ApiTokenService;
import mx.quest.runway.api.token.ApiTokenState;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.spi.model.Realm;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.ui.Model;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The <b>API tokens</b> screen, shared by the application console ({@code /__app/api-tokens}, platform tokens) and a
 * site's console ({@code /__admin/api-tokens}, that site's tokens). Issuing, rotating, reactivating and revoking
 * tokens is human-only: these screens are the only way, and no token can reach them. The
 * controllers stay thin: they check who is asking and delegate here; {@link ApiTokenService} enforces every rule
 * again.
 *
 * <p>A token string appears once, in the flash attribute {@code issued} of the redirect after issuing or rotating;
 * it is never stored, logged or shown again.
 */
@Component
public class ApiTokensScreen {

    private static final DateTimeFormatter SHOWN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm xxx");

    /** The presets: an id and the keys it adds (only those the issuer holds are applied). */
    static final Map<Realm, Map<String, List<String>>> PRESETS = Map.of(
            Realm.APPLICATION, Map.of(
                    "read-only", List.of(),
                    "site-refresh", List.of(Permissions.RESTORE_SITES.key(), Permissions.VIEW_TENANCIES.key())),
            Realm.TENANT, Map.of("read-only", List.of()));

    /** A row of the token table. Times are shown in the server's zone with their offset. */
    public record Row(String id, String name, List<String> keys, List<String> cidrs, String issuer, String expires,
                      String lastUsed, String state, String reason, boolean mine) {
    }

    /** A key offered on the issue form. {@code warning} names a warning message, or is {@code null}. */
    public record Key(String key, String label, String warning) {
    }

    /** A preset offered on the issue form; the empty id is "none". */
    public record Preset(String id) {
    }

    /** What the one-time display shows. */
    public record Shown(String name, String token) {
        @Override
        public String toString() {
            return "Shown[" + name + ", token=<hidden>]";
        }
    }

    private final ApiTokenService tokens;
    private final ApiListener listener;
    private final AppUserStore appUsers;
    private final SiteUserStore siteUsers;
    private final TenantMasterStore tenantMasters;
    private final MessageSource messages;

    public ApiTokensScreen(ApiTokenService tokens, ApiListener listener, AppUserStore appUsers,
                           SiteUserStore siteUsers, TenantMasterStore tenantMasters,
                           @Qualifier("operatorAwareMessageSource") MessageSource messages) {
        this.tokens = tokens;
        this.listener = listener;
        this.appUsers = appUsers;
        this.siteUsers = siteUsers;
        this.tenantMasters = tenantMasters;
        this.messages = messages;
    }

    /** Whether {@code actor} may open the screen for this realm and site. */
    public boolean mayManage(RunwayUserDetails actor, Realm realm, String siteId) {
        return tokens.mayManage(actor, realm, siteId);
    }

    /** Fills the model for the screen. */
    public void model(Model model, RunwayUserDetails actor, Realm realm, String siteId, String basePath) {
        List<Row> rows = new ArrayList<>();
        for (ApiToken token : tokens.list(realm, siteId)) {
            rows.add(row(token, siteId, actor));
        }
        List<Key> permissions = new ArrayList<>();
        List<Key> capabilities = new ArrayList<>();
        for (Permission permission : tokens.issuableKeys(actor, realm, siteId)) {
            Key key = new Key(permission.key(), label(permission.key()), warning(permission));
            (tokens.isCapability(permission) ? capabilities : permissions).add(key);
        }
        List<Preset> presets = new ArrayList<>();
        presets.add(new Preset(""));
        PRESETS.get(realm).keySet().stream().sorted().forEach(id -> presets.add(new Preset(id)));

        model.addAttribute("pretitle", realm == Realm.APPLICATION
                ? message("op.realm.application", "Application") : siteId);
        model.addAttribute("endpoint", endpoint(realm, siteId));
        model.addAttribute("rows", rows);
        model.addAttribute("permissions", permissions);
        model.addAttribute("capabilities", capabilities);
        model.addAttribute("presets", presets);
        model.addAttribute("basePath", basePath);
        model.addAttribute("pageTitleKey", "op.tokens.title");
        model.addAttribute("contentTemplate", "operator/api-tokens");
        if (!model.containsAttribute("issued")) {
            model.addAttribute("issued", null);
        }
    }

    /** Issues a token from the form and puts its one-time display, or the refusal, into the redirect. */
    public void issue(RunwayUserDetails actor, Realm realm, String siteId, String name, Integer days, String preset,
                      List<String> keys, String cidrs, RedirectAttributes redirect) {
        Set<String> chosen = new LinkedHashSet<>(keys == null ? List.of() : keys);
        chosen.addAll(presetKeys(actor, realm, siteId, preset));
        List<String> ranges = cidrs == null ? List.of() : Arrays.stream(cidrs.split("[\\s,]+"))
                .filter(s -> !s.isBlank()).toList();
        try {
            ApiTokenService.Issued issued = tokens.issue(actor, new ApiTokenService.IssueRequest(name, realm, siteId,
                    chosen, days == null ? ApiTokenService.DEFAULT_DAYS : days, ranges));
            redirect.addFlashAttribute("issued", new Shown(issued.record().name(), issued.token()));
            redirect.addFlashAttribute("flash", message("op.tokens.issuedFlash", "Token issued."));
        } catch (ApiTokenException refused) {
            redirect.addFlashAttribute("error", message("op.tokens.error." + refused.code(), refused.getMessage()));
        }
    }

    /** Rotates a token and puts the new string's one-time display into the redirect. */
    public void rotate(RunwayUserDetails actor, Realm realm, String siteId, String id, RedirectAttributes redirect) {
        try {
            ApiTokenService.Issued rotated = tokens.rotate(actor, realm, siteId, id);
            redirect.addFlashAttribute("issued", new Shown(rotated.record().name(), rotated.token()));
            redirect.addFlashAttribute("flash", message("op.tokens.rotatedFlash", "Token rotated."));
        } catch (ApiTokenException refused) {
            redirect.addFlashAttribute("error", message("op.tokens.error." + refused.code(), refused.getMessage()));
        }
    }

    /** Revokes a token. */
    public void revoke(RunwayUserDetails actor, Realm realm, String siteId, String id, RedirectAttributes redirect) {
        try {
            tokens.revoke(actor, realm, siteId, id);
            redirect.addFlashAttribute("flash", message("op.tokens.revokedFlash", "Token revoked."));
        } catch (ApiTokenException refused) {
            redirect.addFlashAttribute("error", message("op.tokens.error." + refused.code(), refused.getMessage()));
        }
    }

    /** Reactivates a suspended token. */
    public void reactivate(RunwayUserDetails actor, Realm realm, String siteId, String id,
                           RedirectAttributes redirect) {
        try {
            tokens.reactivate(actor, realm, siteId, id);
            redirect.addFlashAttribute("flash", message("op.tokens.reactivatedFlash", "Token reactivated."));
        } catch (ApiTokenException refused) {
            redirect.addFlashAttribute("error", message("op.tokens.error." + refused.code(), refused.getMessage()));
        }
    }

    /** The keys a preset adds, limited to what the issuer holds. "read-only" is every VIEW_ and READ_ key. */
    Set<String> presetKeys(RunwayUserDetails actor, Realm realm, String siteId, String preset) {
        Set<String> keys = new LinkedHashSet<>();
        if (preset == null || preset.isBlank() || !PRESETS.get(realm).containsKey(preset)) {
            return keys;
        }
        List<String> held = tokens.issuableKeys(actor, realm, siteId).stream().map(Permission::key).toList();
        if (preset.equals("read-only")) {
            held.stream().filter(k -> k.startsWith("VIEW_") || k.startsWith("READ_")).forEach(keys::add);
        } else {
            PRESETS.get(realm).get(preset).stream().filter(held::contains).forEach(keys::add);
        }
        return keys;
    }

    private Row row(ApiToken token, String siteId, RunwayUserDetails actor) {
        String state = token.state() == ApiTokenState.ACTIVE && token.expiredAt(OffsetDateTime.now())
                ? "expired" : token.state().name().toLowerCase(java.util.Locale.ROOT);
        String reason = token.state() == ApiTokenState.ACTIVE ? null : token.stateReason();
        String lastUsed = tokens.lastUse(token.id())
                .map(use -> shown(use.at()) + " · " + use.address() + " · " + use.node()).orElse(null);
        return new Row(token.id(), token.name(), token.permissions(), token.cidrs(), issuerName(token, siteId),
                shown(token.expires()), lastUsed, state, reason, token.issuer().equals(actor.principalId()));
    }

    private String issuerName(ApiToken token, String siteId) {
        java.util.Optional<User> user = token.realm() == Realm.APPLICATION
                ? appUsers.findByPrincipalId(token.issuer())
                : siteUsers.findByPrincipalId(siteId, token.issuer())
                        .or(() -> tenantMasters.findByPrincipalId(token.issuer()));
        return user.map(User::username).orElse(token.issuer());
    }

    private String endpoint(Realm realm, String siteId) {
        if (!listener.enabled()) {
            return message("op.tokens.listenerOff", "The loopback listener is off (runway.api.listen).");
        }
        String path = realm == Realm.APPLICATION ? ApiPaths.APP : ApiPaths.SITES + "/" + siteId;
        int port = listener.boundPort();
        return "http://127.0.0.1:" + (port > 0 ? port : 8091) + path;
    }

    private String label(String key) {
        return messages.getMessage("op.perm." + key, null, key, LocaleContextHolder.getLocale());
    }

    private static String warning(Permission permission) {
        String key = permission.key();
        if (key.equals(Permissions.MANAGE_PLUGINS.key())) {
            return "full-control";
        }
        if (key.equals(Permissions.SET_CREDENTIALS.key()) || key.equals(Permissions.SET_SITE_CREDENTIALS.key())) {
            return "credentials";
        }
        if (key.equals(Permissions.RESTORE_SITES.key()) || key.equals(Permissions.RESTORE_SITE.key())) {
            return "restore";
        }
        if (key.equals(Permissions.DOWNLOAD_FULL_BACKUPS.key()) || key.equals(Permissions.DOWNLOAD_FULL_BACKUP.key())) {
            return "full-archive";
        }
        return null;
    }

    private static String shown(String iso) {
        try {
            return OffsetDateTime.parse(iso).format(SHOWN);
        } catch (RuntimeException e) {
            return iso;
        }
    }

    private String message(String key, String fallback) {
        return messages.getMessage(key, null, fallback, LocaleContextHolder.getLocale());
    }
}
