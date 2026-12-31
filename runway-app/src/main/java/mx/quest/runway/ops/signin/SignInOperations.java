package mx.quest.runway.ops.signin;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.twofactor.SignInSettings;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import org.springframework.stereotype.Service;

/**
 * What each console asks of its sign-in: whether a second factor is required, and for how many days a browser that gave a
 * code is not asked again. The platform's settings need {@code CONFIGURE_PLATFORM}, a site's {@code CONFIGURE_SITE}; a
 * site cannot undo what the platform requires of every site. They apply from the next sign-in.
 */
@Service
public class SignInOperations {

    public static final String PLATFORM_CHANGED = "platform.sign-in-changed";
    public static final String SITE_CHANGED = "site.sign-in-changed";

    private final OperationGuard guard;
    private final SignInSettingsStore settings;
    private final TwoFactorService twoFactor;
    private final SsoSettingsStore sso;
    private final AppActivityLog activity;
    private final SiteLogService siteLog;

    public SignInOperations(OperationGuard guard, SignInSettingsStore settings, TwoFactorService twoFactor,
                            SsoSettingsStore sso, AppActivityLog activity, SiteLogService siteLog) {
        this.guard = guard;
        this.settings = settings;
        this.twoFactor = twoFactor;
        this.sso = sso;
        this.activity = activity;
        this.siteLog = siteLog;
    }

    /** The platform's. */
    @Schema(name = "PlatformSignInView", description = "What the platform console's sign-in asks, and what it asks of "
            + "every site's.")
    public record PlatformView(
            @Schema(description = "Whether every platform account must have two-factor sign-in.") boolean twoFactorRequired,
            @Schema(description = "Whether every account of every site must have it, whatever the site says.")
            boolean twoFactorRequiredOnSites,
            @Schema(description = "For how many days a browser that gave a code is not asked again on the platform "
                    + "console; 0 = always asked. Each site has its own.") int rememberDays,
            @Schema(description = "Whether two-factor sign-in can be set up on this server at all: it needs "
                    + "`runway.security.secret-key`. While `false`, a requirement is not enforced.") boolean available,
            @Schema(description = "Whether the stored settings can be read. While `false`, two-factor sign-in is required "
                    + "and asked for at every sign-in; a change writes them anew.") boolean readable) {
    }

    /** One site's. */
    @Schema(name = "SiteSignInView", description = "What a site's console asks of its sign-in.")
    public record SiteView(
            @Schema(description = "Whether the site requires two-factor sign-in of its accounts.")
            boolean twoFactorRequired,
            @Schema(description = "Whether the platform requires it on every site, so that it applies here too.")
            boolean requiredByPlatform,
            @Schema(description = "For how many days a browser that gave a code is not asked again; 0 = always asked.")
            int rememberDays,
            @Schema(description = "Whether two-factor sign-in can be set up on this server at all. While `false`, a "
                    + "requirement is not enforced.") boolean available,
            @Schema(description = "Whether the site's stored settings can be read. While `false`, two-factor sign-in is "
                    + "required and asked for at every sign-in; a change writes them anew.") boolean readable,
            @Schema(description = "The providers people sign in to the site's console through (single sign-on). The "
                    + "platform sets this; the site cannot change it.") List<SiteProviderView> providers,
            @Schema(description = "Whether the platform has this site refuse passwords, so that people sign in only "
                    + "through a provider.") boolean passwordsRefused) {
    }

    /** One of the providers of a site's sign-in page. */
    @Schema(name = "SiteSignInProviderView", description = "A sign-in provider a site's console offers.")
    public record SiteProviderView(
            @Schema(description = "The provider's id.") String id,
            @Schema(description = "What its button says after \"Continue with\".") String name,
            @Schema(description = "Whether a rule of the platform's makes an account here for people of the provider who "
                    + "have none.") boolean createsAccounts) {
    }

    public PlatformView platform(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM);
        return view(settings.platform(), settings.readable(null));
    }

    public PlatformView editPlatform(Caller caller, Patch<Boolean> required, Patch<Boolean> requiredOnSites,
                                     Patch<Long> rememberDays, Mode mode) {
        requireConfigurer(caller);
        requireAvailable(required, "twoFactorRequired");
        requireAvailable(requiredOnSites, "twoFactorRequiredOnSites");
        Integer days = days(rememberDays);
        UnaryOperator<SignInSettings> change = now -> new SignInSettings(required.or(now.twoFactorRequired()),
                rememberDays.set() ? days : now.rememberDays(), requiredOnSites.or(now.twoFactorRequiredOnSites()));
        SignInSettings before = settings.platform();
        boolean damaged = !settings.readable(null);
        if (!mode.applies()) {
            return view(change.apply(before), true); // the change writes a damaged file anew
        }
        SignInSettings after = store(() -> settings.changePlatform(change));
        if (damaged || !after.equals(before)) {
            activity.record(caller.auditActor(), PLATFORM_CHANGED, caller.withAuditDetail("required=" + after.required()
                    + " onSites=" + after.requiredOnSites() + " rememberDays=" + after.days() + repaired(damaged)));
        }
        return view(after, true);
    }

    public SiteView site(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE, Permissions.READ_SITE_SETTINGS);
        return siteView(siteId, settings.site(siteId), settings.readable(siteId));
    }

    public SiteView editSite(Caller caller, String siteId, Patch<Boolean> required, Patch<Long> rememberDays, Mode mode) {
        requireConfigurer(caller, siteId);
        requireAvailable(required, "twoFactorRequired");
        Integer days = days(rememberDays);
        UnaryOperator<SignInSettings> change = now -> new SignInSettings(required.or(now.twoFactorRequired()),
                rememberDays.set() ? days : now.rememberDays(), null);
        SignInSettings before = settings.site(siteId);
        boolean damaged = !settings.readable(siteId);
        if (!mode.applies()) {
            return siteView(siteId, change.apply(before), true);
        }
        SignInSettings after = store(() -> settings.changeSite(siteId, change));
        if (damaged || !after.equals(before)) {
            siteLog.auditNow(siteId, caller.auditActor(), SITE_CHANGED, caller.withAuditDetail("required="
                    + after.required() + " rememberDays=" + after.days() + repaired(damaged)));
        }
        return siteView(siteId, after, true);
    }

    /** Values equal to the ones in force are recorded too when they replace a file that could not be read. */
    private static String repaired(boolean damaged) {
        return damaged ? " replaced=damaged-file" : "";
    }

    /** Asked before a call's body is read, as {@link #requireConfigurer(Caller, String)}. */
    public void requireConfigurer(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
    }

    /** Asked before a call's body is read, so that who may not change it learns nothing from it. */
    public void requireConfigurer(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
    }

    private PlatformView view(SignInSettings s, boolean readable) {
        return new PlatformView(s.required(), s.requiredOnSites(), s.days(), twoFactor.available(), readable);
    }

    private SiteView siteView(String siteId, SignInSettings s, boolean readable) {
        SsoSettings providers = sso.current();
        return new SiteView(s.required(), settings.platform().requiredOnSites(), s.days(), twoFactor.available(),
                readable, providers.signInOn(siteId).stream().map(provider -> new SiteProviderView(provider.id(),
                        provider.name(), provider.use(siteId).map(SsoSettings.Use::create).isPresent())).toList(),
                providers.requiredOn(siteId));
    }

    private void requireAvailable(Patch<Boolean> required, String field) {
        if (required.set() && Boolean.TRUE.equals(required.value()) && !twoFactor.available()) {
            throw new OperationException(Kind.CONFLICT, "sign-in.no-key", "Two-factor sign-in needs the server's secret "
                    + "key (runway.security.secret-key), which is not set.", field, Map.of())
                    .withConsoleMessage("op.twoFactor.noKey");
        }
    }

    /** The days sent; {@code null} goes back to the default. */
    private static Integer days(Patch<Long> sent) {
        Long value = sent.set() ? sent.value() : null;
        if (value == null) {
            return null;
        }
        if (value < 0 || value > SignInSettings.MAX_REMEMBER_DAYS) {
            throw new OperationException(Kind.INVALID, "sign-in.invalid-days", "Send 0 to "
                    + SignInSettings.MAX_REMEMBER_DAYS + " days; 0 asks at every sign-in.", "rememberDays", Map.of())
                    .withConsoleMessage("op.signIn.error.days");
        }
        return value.intValue();
    }

    @FunctionalInterface
    private interface Change {
        SignInSettings run() throws IOException;
    }

    private static SignInSettings store(Change change) {
        try {
            return change.run();
        } catch (IOException failed) {
            throw new UncheckedIOException("could not save the sign-in settings", failed);
        }
    }
}
