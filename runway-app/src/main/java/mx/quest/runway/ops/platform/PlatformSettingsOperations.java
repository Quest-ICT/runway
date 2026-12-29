package mx.quest.runway.ops.platform;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.mail.MessagingException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.crypto.SecretCipher;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.mail.OAuth2TokenClient;
import mx.quest.runway.mail.PlatformMailer;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.sites.LinkOrigin;
import mx.quest.runway.recovery.RecoveryTokenStore;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.platform.HostSettings;
import mx.quest.runway.platform.PlatformSettings;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.security.PasswordStrength;
import mx.quest.runway.security.RunwaySecurityProperties;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.web.CompressionFilter;
import org.springframework.stereotype.Service;

/**
 * Platform settings ({@code external/platform.yml}, the console's Settings → Platform settings): the default site,
 * the password strength, the node name, response compression and the platform mail account, plus the mail test.
 * Shared by the console and the admin API; each operation checks its caller itself.
 *
 * <p><b>Who.</b> Reading needs {@code READ_SETTINGS} or {@code CONFIGURE_PLATFORM}; changing and the mail test need
 * {@code CONFIGURE_PLATFORM}, which for a person means the application master or a wildcard administrator, as the
 * console has always required.
 *
 * <p><b>Secrets never come back.</b> A read says whether the mail password and the OAuth2 client secret are set, never
 * their values. <b>A stored secret follows its server</b>: it is kept on a change that does not name it only while
 * the settings that say where it is sent stay the same (the password: host, port and username; the client secret:
 * token endpoint and client ID, and for an OAuth2 account also host, port and scope). Otherwise someone allowed to
 * change these settings who does not know the secret could point the account at a server of theirs and have Runway
 * send it there. A secret dropped this way is reported in {@link Saved#cleared()}; an OAuth2 account whose client
 * secret was dropped is refused, since it cannot sign in without one.
 *
 * <p><b>Platform mail carries password-reset links</b>, so whoever says where it goes can read them. A change of the
 * mail account other than of its password or client secret therefore (1) needs {@code SET_CREDENTIALS} as well,
 * (2) revokes every reset link already sent, and (3), made by anyone but the application superadmin in the console,
 * stops reset links for that account until they confirm it ({@link #confirmMail}).
 */
@Service
public class PlatformSettingsOperations {

    /** The action written to the platform activity log for a change (the console's, since 0.x). */
    public static final String SETTINGS_CHANGED = "platform.settings-changed";
    /** The action written to the platform activity log for a mail test. */
    public static final String TEST_EMAIL = "platform.test-email";
    /** The action written when the application superadmin confirms a mail account someone else changed. */
    public static final String MAIL_CONFIRMED = "platform.mail-confirmed";

    /** The host-settable keys behind the three compression switches. */
    public static final String COMPRESSION_ENABLED = "runway.compression.enabled";
    public static final String BROTLI_ENABLED = "runway.compression.brotli.enabled";
    public static final String GZIP_ENABLED = "runway.compression.gzip.enabled";

    private final OperationGuard guard;
    private final PlatformSettingsStore platform;
    private final SiteStore sites;
    private final RunwaySecurityProperties security;
    private final CompressionFilter compression;
    private final SecretCipher cipher;
    private final PlatformMailer mailer;
    private final AppActivityLog activity;
    private final HostSettings host;
    private final RecoveryTokenStore recoveryTokens;

    public PlatformSettingsOperations(OperationGuard guard, PlatformSettingsStore platform, SiteStore sites,
                                      RunwaySecurityProperties security, CompressionFilter compression,
                                      SecretCipher cipher, PlatformMailer mailer, AppActivityLog activity,
                                      HostSettings host, RecoveryTokenStore recoveryTokens) {
        this.recoveryTokens = recoveryTokens;
        this.guard = guard;
        this.platform = platform;
        this.sites = sites;
        this.security = security;
        this.compression = compression;
        this.cipher = cipher;
        this.mailer = mailer;
        this.activity = activity;
        this.host = host;
    }

    // ---- read ----------------------------------------------------------------------------------------------

    /** The platform settings as they are now, secrets redacted. Changes nothing. */
    public SettingsView read(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.READ_SETTINGS, Permissions.CONFIGURE_PLATFORM);
        return view(platform.get());
    }

    /**
     * Whether {@code key} (one of the three compression keys) is set by the server itself, and where; {@code null}
     * when the console decides it. The console shows such a switch locked and does not submit it.
     */
    public String lockedBy(String key) {
        return host.origin(key).orElse(null);
    }

    private SettingsView view(PlatformSettings current) {
        PlatformSettings.Smtp smtp = current.smtp();
        SmtpView mail = smtp == null ? null : new SmtpView(smtp.host(), smtp.port(), Boolean.TRUE.equals(smtp.auth()),
                smtp.username(), smtp.from(), Boolean.TRUE.equals(smtp.starttls()), Boolean.TRUE.equals(smtp.ssl()),
                PlatformSettings.Smtp.AUTH_OAUTH2.equals(smtp.authMethod()) ? PlatformSettings.Smtp.AUTH_OAUTH2
                        : PlatformSettings.Smtp.AUTH_PASSWORD,
                smtp.oauthTokenUrl(), smtp.oauthClientId(), smtp.oauthScope(),
                smtp.password() != null && !smtp.password().isBlank(),
                smtp.oauthClientSecret() != null && !smtp.oauthClientSecret().isBlank(), smtp.isConfigured());
        return new SettingsView(current.defaultSite().orElse(null), current.strength().orElse(null),
                security.getPasswordStrength().name(), current.node().orElse(null),
                new CompressionView(compression.enabled(), compression.brotliOn(), compression.gzipOn(),
                        lockedBy(COMPRESSION_ENABLED), lockedBy(BROTLI_ENABLED), lockedBy(GZIP_ENABLED),
                        compression.brotliNativeAvailable()),
                mail, current.mailChangedBy());
    }

    // ---- change --------------------------------------------------------------------------------------------

    /**
     * Changes the fields {@code change} names; the others stay as they are now. One atomic change of
     * {@code platform.yml} against the latest stored settings, so a save made at the same moment on another screen
     * (kernel settings, quotas, embed hosts, log levels) is not lost. The default site's existence is checked inside
     * the change, so a site deleted while this saves cannot become the default after its deletion cleared the
     * pointer.
     *
     * <p>Applied, it writes {@value #SETTINGS_CHANGED} with the names of the fields that changed, never a value. A
     * dry run checks everything and reports what would change, writing nothing.
     *
     * @throws OperationException {@code settings.invalid} (with the field) for a refused value,
     *                            {@code settings.locked-by-host} for a value for a compression switch the server itself
     *                            sets ({@code null} is accepted and drops a value stored before);
     *                            {@code auth.forbidden} for a change of the mail account without
     *                            {@code SET_CREDENTIALS} (see the class comment); {@code site.link-origin} for
     *                            another default site without {@code MANAGE_TENANCIES} ({@link LinkOrigin})
     */
    public Saved update(Caller caller, Change change, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        Objects.requireNonNull(change, "change");
        lockedSwitch(change.compressionEnabled(), COMPRESSION_ENABLED, "compression.enabled");
        lockedSwitch(change.brotliEnabled(), BROTLI_ENABLED, "compression.brotli");
        lockedSwitch(change.gzipEnabled(), GZIP_ENABLED, "compression.gzip");
        String strength = strength(change.passwordStrength());
        List<String> cleared = new ArrayList<>();
        AtomicReference<PlatformSettings> before = new AtomicReference<>();
        AtomicReference<PlatformSettings> after = new AtomicReference<>();
        UnaryOperator<PlatformSettings> apply = current -> {
            String site = change.defaultSiteId().set() ? normalize(change.defaultSiteId().value())
                    : current.defaultSiteId();
            if (change.defaultSiteId().set() && site != null && !sites.exists(site)) {
                throw invalid("defaultSiteId", "There is no site '" + site + "'. Send the id of an existing site, or "
                        + "null for no default site.");
            }
            LinkOrigin.requireDefaultSite(guard, caller, normalize(current.defaultSiteId()), normalize(site));
            cleared.clear();
            PlatformSettings.Smtp smtp = current.smtp();
            if (change.smtp().set()) {
                smtp = change.smtp().value() == null ? null : smtp(current.smtp(), change.smtp().value(), cleared);
            }
            boolean moved = mailMoved(current.smtp(), smtp);
            if (moved) {
                guard.requireAny(caller, Permissions.SET_CREDENTIALS);
            }
            PlatformSettings next = new PlatformSettings(site,
                    change.passwordStrength().set() ? strength : current.passwordStrength(),
                    change.nodeName().set() ? normalize(change.nodeName().value()) : current.nodeName(),
                    change.compressionEnabled().or(current.compressionEnabled()),
                    change.brotliEnabled().or(current.brotliEnabled()),
                    change.gzipEnabled().or(current.gzipEnabled()),
                    smtp, current.settings(), current.siteQuotas(), current.embedHosts(), current.logLevels(),
                    current.siteStorageCeilings(),
                    !moved ? current.mailChangedBy() : isSuperadmin(caller) ? null : caller.auditActor(),
                    current.scriptHosts(), current.siteScriptHosts());
            before.set(current);
            after.set(next);
            return next;
        };
        if (mode.applies()) {
            platform.update(apply);
            if (mailMoved(before.get().smtp(), after.get().smtp())) {
                recoveryTokens.revokeAll(); // after the change: a link issued before it is gone (PasswordRecoveryService)
            }
        } else {
            apply.apply(platform.get());
        }
        List<String> changed = changedFields(before.get(), after.get());
        if (mode.applies() && !(changed.isEmpty() && cleared.isEmpty())) { // a change that changes nothing: no line
            String detail = String.join(", ", changed)
                    + (cleared.isEmpty() ? "" : " (cleared " + String.join(", ", cleared) + ")");
            activity.record(caller.auditActor(), SETTINGS_CHANGED, caller.withAuditDetail(detail));
        }
        return new Saved(view(mode.applies() ? platform.get() : before.get()), List.copyOf(changed),
                List.copyOf(cleared), mode.applies());
    }

    /**
     * Confirms the platform mail account as the application superadmin, after someone else changed it, so "Forgot your
     * password?" mails that account links again. Only that person, in the console: never an administrator or a token.
     *
     * @param shown the {@link #mailFingerprint} of the account the person was shown: one changed since is not confirmed
     * @return whether there was anything to confirm
     */
    public boolean confirmMail(Caller caller, String shown) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        if (!isSuperadmin(caller)) {
            throw new OperationException(OperationException.Kind.FORBIDDEN, "settings.superadmin-only",
                    "Only the application superadmin can confirm the platform mail account.")
                    .withConsoleMessage("op.settings.platform.smtp.confirm.refused");
        }
        AtomicReference<String> by = new AtomicReference<>();
        platform.update(current -> {
            by.set(current.mailChangedBy());
            if (current.mailChangedBy() != null && !mailFingerprint(current.smtp()).equals(shown)) {
                throw new OperationException(OperationException.Kind.CONFLICT, "settings.mail-changed-again",
                        "The mail account was changed again after you opened the page, so it was not confirmed. Check it, "
                                + "then confirm.").withConsoleMessage("op.settings.platform.smtp.confirm.changed");
            }
            return current.withMailChangedBy(null);
        });
        if (by.get() == null) {
            return false;
        }
        activity.record(caller.auditActor(), MAIL_CONFIRMED, caller.withAuditDetail("changed by " + by.get()));
        return true;
    }

    /** A digest of what {@link #mailMoved} compares, for a page to say which account it showed. Holds no secret. */
    public static String mailFingerprint(PlatformSettings.Smtp smtp) {
        String text = smtp == null ? "" : String.join("\n",
                String.valueOf(normalize(smtp.host())).toLowerCase(Locale.ROOT), // as sameHost compares it
                String.valueOf(smtp.port()), String.valueOf(on(smtp.auth())), String.valueOf(on(smtp.starttls())),
                String.valueOf(on(smtp.ssl())), String.valueOf(smtp.usesOAuth2()),
                String.valueOf(normalize(smtp.username())), String.valueOf(normalize(smtp.from())),
                String.valueOf(normalize(smtp.oauthTokenUrl())), String.valueOf(normalize(smtp.oauthClientId())),
                String.valueOf(normalize(smtp.oauthScope())));
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required but unavailable", e);
        }
    }

    /** Whether the caller is the application superadmin in person; a token of theirs is not. */
    private boolean isSuperadmin(Caller caller) {
        String pin = security.getAppMasterId();
        return caller instanceof Caller.Person && pin != null && !pin.isBlank()
                && pin.equals(caller.actingPerson().principalId());
    }

    /**
     * Whether platform mail goes somewhere else, or as someone else, after a change: anything of the account but its
     * stored secrets. The From address counts too: a message that cannot be delivered is returned to it, link included.
     */
    static boolean mailMoved(PlatformSettings.Smtp before, PlatformSettings.Smtp after) {
        if (after == null) {
            return false; // no account, no mail; setting one again is a move from none
        }
        return before == null || !sameHost(before.host(), after.host()) || !Objects.equals(before.port(), after.port())
                || on(before.auth()) != on(after.auth()) || on(before.starttls()) != on(after.starttls())
                || on(before.ssl()) != on(after.ssl())
                || before.usesOAuth2() != after.usesOAuth2()
                || !same(before.username(), after.username()) || !same(before.from(), after.from())
                || !same(before.oauthTokenUrl(), after.oauthTokenUrl())
                || !same(before.oauthClientId(), after.oauthClientId())
                || !same(before.oauthScope(), after.oauthScope());
    }

    private static boolean on(Boolean value) {
        return Boolean.TRUE.equals(value);
    }

    private static boolean same(String a, String b) {
        return Objects.equals(normalize(a), normalize(b));
    }

    private void lockedSwitch(Patch<Boolean> patch, String key, String field) {
        // null is allowed: it drops a value the console stored before the server took the switch over, so the
        // setting has one home. Only a value is refused, since it would never apply.
        if (patch.set() && patch.value() != null && host.setOnHost(key)) {
            throw new OperationException(OperationException.Kind.CONFLICT, "settings.locked-by-host",
                    "'" + field + "' is set by the server itself (" + lockedBy(key) + "), whose value wins; it cannot "
                            + "be changed here. Leave it out of the change.", field, Map.of());
        }
    }

    private static String strength(Patch<String> patch) {
        String value = patch.set() ? normalize(patch.value()) : null;
        if (value == null) {
            return null;
        }
        try {
            // Validated against the enum so a bad value never reaches the encoder factory at startup.
            return PasswordStrength.valueOf(value.toUpperCase(Locale.ROOT)).name();
        } catch (IllegalArgumentException unknown) {
            throw invalid("passwordStrength", "'" + value + "' is not a password strength. Send one of "
                    + String.join(", ", java.util.Arrays.stream(PasswordStrength.values()).map(Enum::name).toList())
                    + ", or null for the server's default.");
        }
    }

    /**
     * The sign-in method: {@code password} (also for blank: the default) or {@code oauth2}, in any case; anything else
     * is refused, so a typo is answered here rather than as a failing mail much later.
     */
    private static String authMethod(String value) {
        String wanted = value == null ? "" : value.strip().toLowerCase(java.util.Locale.ROOT);
        if (wanted.isEmpty() || wanted.equals(PlatformSettings.Smtp.AUTH_PASSWORD)) {
            return PlatformSettings.Smtp.AUTH_PASSWORD;
        }
        if (wanted.equals(PlatformSettings.Smtp.AUTH_OAUTH2)) {
            return PlatformSettings.Smtp.AUTH_OAUTH2;
        }
        throw invalid("smtp.authMethod", "SMTP authMethod is `password` or `oauth2`.");
    }

    /**
     * The mail account after {@code change}: each field it names replaces the current one, the others are kept. A
     * newly entered password or OAuth2 client secret is encrypted; one left out is kept only while its server stays
     * the same (see the class comment), else named in {@code cleared}. Returns {@code null} when nothing is left
     * set, so an emptied account does not leave an all-blank block in {@code platform.yml}.
     */
    private PlatformSettings.Smtp smtp(PlatformSettings.Smtp current, SmtpChange change, List<String> cleared) {
        String h = normalize(change.host().or(current == null ? null : current.host()));
        Integer p = change.port().or(current == null ? null : current.port());
        if (p != null && (p < 1 || p > 65535)) {
            throw invalid("smtp.port", "SMTP port must be in 1..65535.");
        }
        boolean auth = Boolean.TRUE.equals(change.auth().or(current == null ? null : current.auth()));
        String u = normalize(change.username().or(current == null ? null : current.username()));
        String f = normalize(change.from().or(current == null ? null : current.from()));
        boolean starttls = Boolean.TRUE.equals(change.starttls().or(current == null ? null : current.starttls()));
        boolean ssl = Boolean.TRUE.equals(change.ssl().or(current == null ? null : current.ssl()));
        // Only a value sent is checked: a stored one keeps reading as it always has (anything but oauth2: password).
        String method = change.authMethod().set() ? authMethod(change.authMethod().value())
                : PlatformSettings.Smtp.AUTH_OAUTH2.equals(normalize(current == null ? null : current.authMethod()))
                ? PlatformSettings.Smtp.AUTH_OAUTH2 : PlatformSettings.Smtp.AUTH_PASSWORD;
        String tokenUrl = normalize(change.oauthTokenUrl().or(current == null ? null : current.oauthTokenUrl()));
        String clientId = normalize(change.oauthClientId().or(current == null ? null : current.oauthClientId()));
        String scope = normalize(change.oauthScope().or(current == null ? null : current.oauthScope()));
        // The password follows the server it was given for, over the protection it was given with: turning TLS off
        // drops it too, or a change by someone who never knew it could send it to that server in clear text.
        boolean tlsDropped = current != null && (Boolean.TRUE.equals(current.starttls())
                || Boolean.TRUE.equals(current.ssl())) && !starttls && !ssl;
        boolean passwordMoved = current != null && (!sameHost(current.host(), h) || !Objects.equals(current.port(), p)
                || !Objects.equals(normalize(current.username()), u) || tlsDropped);
        // The client secret goes to the token endpoint; the token minted from it goes to the mail server, for the
        // scope asked: both follow it. Only for an OAuth2 account, so a password account whose hidden OAuth2 fields
        // ride along is not told a secret was cleared when its host moves.
        boolean oauthAccount = current != null && (PlatformSettings.Smtp.AUTH_OAUTH2.equals(current.authMethod())
                || PlatformSettings.Smtp.AUTH_OAUTH2.equals(method));
        boolean clientSecretMoved = current != null && (!Objects.equals(normalize(current.oauthTokenUrl()), tokenUrl)
                || !Objects.equals(normalize(current.oauthClientId()), clientId)
                || oauthAccount && (!sameHost(current.host(), h) || !Objects.equals(current.port(), p)
                        || !Objects.equals(normalize(current.oauthScope()), scope)));
        String secret = secret(entered(change.password()), current != null ? current.password() : null,
                "an SMTP password", "smtp.password", passwordMoved, "SMTP password", cleared);
        String clientSecret = secret(entered(change.oauthClientSecret()),
                current != null ? current.oauthClientSecret() : null, "an OAuth2 client secret",
                "smtp.oauthClientSecret", clientSecretMoved, "OAuth2 client secret", cleared);
        if (auth && method.equals(PlatformSettings.Smtp.AUTH_OAUTH2)) {
            if (cleared.contains("OAuth2 client secret")) {
                throw invalid("smtp.oauthClientSecret", "Enter the OAuth2 client secret again: the token endpoint, "
                        + "client ID, mail server or scope changed, and neither the stored secret nor a token minted "
                        + "from it goes to a new one.");
            }
            if (!starttls && !ssl) {
                throw invalid("smtp.starttls", "OAuth2 sign-in needs STARTTLS or implicit TLS.");
            }
            try {
                // The stored secret stays encrypted; only its presence matters for this check.
                OAuth2TokenClient.endpoint(new OAuth2TokenClient.Request(tokenUrl, clientId, clientSecret, scope));
            } catch (MessagingException refused) {
                throw invalid("smtp.oauthTokenUrl", "Platform mail: " + refused.getMessage() + ".");
            }
        }
        boolean oauthEmpty = tokenUrl == null && clientId == null && clientSecret == null && scope == null;
        boolean empty = h == null && f == null && u == null
                && (secret == null || secret.isBlank()) && !auth && !starttls && !ssl && p == null && oauthEmpty;
        if (empty) {
            return null;
        }
        return new PlatformSettings.Smtp(h, p, auth, u, secret, f, starttls, ssl, method, tokenUrl, clientId,
                clientSecret, scope);
    }

    /** A secret the change enters: {@code null} when it names none (left out, {@code null} or blank). */
    private static String entered(Patch<String> secret) {
        return secret.set() ? normalize(secret.value()) : null;
    }

    /**
     * A newly entered secret, encrypted; or, when none was entered, the stored ciphertext, unless the server it is
     * sent to {@code moved}: then nothing, and {@code name} is added to {@code cleared}.
     */
    private String secret(String entered, String stored, String what, String field, boolean moved, String name,
                          List<String> cleared) {
        if (entered == null) {
            if (stored == null || stored.isBlank()) {
                return null;
            }
            if (moved) {
                cleared.add(name);
                return null;
            }
            return stored;
        }
        if (!cipher.isAvailable()) {
            throw new OperationException(OperationException.Kind.CONFLICT, "settings.no-secret-key",
                    "Cannot store " + what + ": no encryption key is configured (set runway.security.secret-key on "
                            + "the server).", field, Map.of());
        }
        return cipher.encrypt(entered);
    }

    private static boolean sameHost(String a, String b) {
        String x = normalize(a);
        String y = normalize(b);
        return x == null ? y == null : y != null && x.equalsIgnoreCase(y);
    }

    /**
     * The names of the settings a change changed (never their values), for the activity log and the answer: the
     * platform fields and each field of the mail account.
     */
    public static List<String> changedFields(PlatformSettings before, PlatformSettings after) {
        List<String> changed = new ArrayList<>();
        if (before == null || after == null) {
            return changed;
        }
        diff(changed, "default site", before.defaultSiteId(), after.defaultSiteId());
        diff(changed, "password strength", before.passwordStrength(), after.passwordStrength());
        diff(changed, "node name", before.nodeName(), after.nodeName());
        diff(changed, "compression", before.compressionEnabled(), after.compressionEnabled());
        diff(changed, "brotli", before.brotliEnabled(), after.brotliEnabled());
        diff(changed, "gzip", before.gzipEnabled(), after.gzipEnabled());
        PlatformSettings.Smtp b = before.smtp();
        PlatformSettings.Smtp a = after.smtp();
        diff(changed, "mail host", b == null ? null : b.host(), a == null ? null : a.host());
        diff(changed, "mail port", b == null ? null : b.port(), a == null ? null : a.port());
        diff(changed, "mail sign-in", b == null ? null : b.auth(), a == null ? null : a.auth());
        diff(changed, "mail sign-in method", b == null ? null : b.authMethod(), a == null ? null : a.authMethod());
        diff(changed, "mail username", b == null ? null : b.username(), a == null ? null : a.username());
        diff(changed, "mail password", b == null ? null : b.password(), a == null ? null : a.password());
        diff(changed, "mail from", b == null ? null : b.from(), a == null ? null : a.from());
        diff(changed, "mail STARTTLS", b == null ? null : b.starttls(), a == null ? null : a.starttls());
        diff(changed, "mail TLS", b == null ? null : b.ssl(), a == null ? null : a.ssl());
        diff(changed, "OAuth2 token endpoint", b == null ? null : b.oauthTokenUrl(),
                a == null ? null : a.oauthTokenUrl());
        diff(changed, "OAuth2 client ID", b == null ? null : b.oauthClientId(), a == null ? null : a.oauthClientId());
        diff(changed, "OAuth2 client secret", b == null ? null : b.oauthClientSecret(),
                a == null ? null : a.oauthClientSecret());
        diff(changed, "OAuth2 scope", b == null ? null : b.oauthScope(), a == null ? null : a.oauthScope());
        return changed;
    }

    private static void diff(List<String> changed, String name, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            changed.add(name);
        }
    }

    // ---- mail test -----------------------------------------------------------------------------------------

    /**
     * Sends a diagnostic message through the platform mail account, to {@code to} or, when blank, to the account's
     * From address. Needs {@code CONFIGURE_PLATFORM}. Applied, it writes {@value #TEST_EMAIL} with the recipient. A
     * dry run checks the caller, that an account is configured and that the recipient is one address, and sends
     * nothing: whether the mail server takes the message is known only by sending it.
     *
     * @throws OperationException {@code mail.not-configured} when no account is set; {@code mail.token-failed} when
     *                            the OAuth2 token could not be had; {@code mail.send-failed} when the recipient is
     *                            not one address, or the mail server refused or could not be reached
     */
    public TestEmailSent testEmail(Caller caller, String to, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.CONFIGURE_PLATFORM);
        PlatformSettings.Smtp smtp = platform.get().smtp();
        if (smtp == null || !smtp.isConfigured()) {
            throw new OperationException(OperationException.Kind.CONFLICT, "mail.not-configured",
                    "Configure and save the platform mail account first (at least its host and From address).");
        }
        String recipient = normalize(to) != null ? normalize(to) : smtp.from();
        try {
            PlatformMailer.recipient(recipient); // in a dry run too: it refuses what sending would refuse
            if (!mode.applies()) {
                return new TestEmailSent(recipient, false);
            }
            mailer.send(recipient, "Runway platform mail test",
                    "This is a test message from Runway.\n\n"
                            + "If you received it, the platform mail account is configured correctly and can be "
                            + "used for password recovery and other application messages.");
        } catch (OAuth2TokenClient.TokenException e) {
            // Its own message already names the endpoint and the cause; the root cause alone would not say OAuth2.
            throw new OperationException(OperationException.Kind.UNPROCESSABLE, "mail.token-failed",
                    "Test email failed before reaching the mail server: no OAuth2 token. " + e.getMessage());
        } catch (MessagingException e) {
            throw new OperationException(OperationException.Kind.UNPROCESSABLE, "mail.send-failed",
                    "Test email failed: " + rootMessage(e));
        }
        activity.record(caller.auditActor(), TEST_EMAIL, caller.withAuditDetail(recipient));
        return new TestEmailSent(recipient, true);
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    /** Trims and maps blank to {@code null} (blank = "unset this setting"). */
    static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * Parses a port typed on a form: blank is {@code null} (the default), anything else must be 1..65535.
     *
     * @throws OperationException {@code settings.invalid} for anything else
     */
    public static Integer port(String raw) {
        String value = normalize(raw);
        if (value == null) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw invalid("smtp.port", "SMTP port must be a number (1..65535).");
        }
    }

    private static OperationException invalid(String field, String detail) {
        return new OperationException(OperationException.Kind.INVALID, "settings.invalid", detail, field, Map.of());
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String m = cur.getMessage();
        return m == null || m.isBlank() ? cur.getClass().getSimpleName() : m;
    }

    // ---- records -------------------------------------------------------------------------------------------

    /**
     * A change of the platform settings: each field left {@link Patch#keep()} stays as it is.
     *
     * @param defaultSiteId      the catch-all site; {@code null} for none
     * @param passwordStrength   {@code STANDARD} or {@code HIGH}; {@code null} for the server's default
     * @param nodeName           this node's name; {@code null} for {@code runway.node.name}, else the host name
     * @param compressionEnabled the compression master switch; {@code null} for the server's default
     * @param brotliEnabled      the Brotli switch; {@code null} for the server's default
     * @param gzipEnabled        the gzip switch; {@code null} for the server's default
     * @param smtp               the mail account's change; {@code null} removes the account, secrets included
     */
    public record Change(Patch<String> defaultSiteId, Patch<String> passwordStrength, Patch<String> nodeName,
                         Patch<Boolean> compressionEnabled, Patch<Boolean> brotliEnabled, Patch<Boolean> gzipEnabled,
                         Patch<SmtpChange> smtp) {
    }

    /**
     * A change of the mail account: each field left {@link Patch#keep()} stays as it is. {@code password} and
     * {@code oauthClientSecret} are write-only: left out, {@code null} or blank keeps the stored one while its server
     * stays the same.
     */
    public record SmtpChange(Patch<String> host, Patch<Integer> port, Patch<Boolean> auth, Patch<String> username,
                             Patch<String> password, Patch<String> from, Patch<Boolean> starttls, Patch<Boolean> ssl,
                             Patch<String> authMethod, Patch<String> oauthTokenUrl, Patch<String> oauthClientId,
                             Patch<String> oauthClientSecret, Patch<String> oauthScope) {
        /** Which fields are set, and never a value: two of them are secrets. */
        @Override
        public String toString() {
            return "SmtpChange[password=" + (password.set() ? "***" : "kept") + ", oauthClientSecret="
                    + (oauthClientSecret.set() ? "***" : "kept") + ", …]";
        }
    }

    /**
     * The platform settings, secrets redacted.
     *
     * @param defaultSiteId           the catch-all site, or {@code null}
     * @param passwordStrength        the stored choice, or {@code null} for the server's default
     * @param defaultPasswordStrength the server's default
     * @param nodeName                the stored node name, or {@code null}
     * @param compression             response compression as this node runs it
     * @param smtp                    the platform mail account, or {@code null} when none is set
     * @param mailChangedBy           who changed the mail account, while the superadmin has not confirmed it
     */
    public record SettingsView(
            @Schema(description = "The catch-all site that answers hosts no other site claims, or `null`.",
                    nullable = true)
            String defaultSiteId,
            @Schema(description = "The stored password-hashing strength, `STANDARD` or `HIGH`, or `null` for the "
                    + "server's default. Applies to new hashes after the next restart.",
                    nullable = true) String passwordStrength,
            @Schema(description = "The server's default strength, used when none is stored.")
            String defaultPasswordStrength,
            @Schema(description = "The stored node name, or `null` (then `runway.node.name`, else the host name).",
                    nullable = true)
            String nodeName,
            @Schema(description = "Response compression as this node runs it.") CompressionView compression,
            @Schema(description = "The platform mail account, or `null` when none is set.",
                    nullable = true) SmtpView smtp,
            @Schema(description = "Who last changed the mail account, while the application superadmin has not "
                    + "confirmed it in the console: until then their own account is mailed no password-reset link. "
                    + "`null` when nothing awaits them.", nullable = true) String mailChangedBy) {
    }

    /**
     * Response compression as this node runs it.
     *
     * @param enabled               the master switch
     * @param brotli                Brotli
     * @param gzip                  gzip
     * @param enabledLockedBy       where the server sets the master switch, or {@code null}
     * @param brotliLockedBy        where the server sets Brotli, or {@code null}
     * @param gzipLockedBy          where the server sets gzip, or {@code null}
     * @param brotliNativeAvailable whether the Brotli native library loaded on this node
     */
    public record CompressionView(
            @Schema(description = "The master switch, as it applies now.") boolean enabled,
            @Schema(description = "Brotli, as it applies now.") boolean brotli,
            @Schema(description = "gzip, as it applies now.") boolean gzip,
            @Schema(description = "Where the server itself sets the master switch (then it cannot be changed "
                    + "here), or `null`.", nullable = true) String enabledLockedBy,
            @Schema(description = "Where the server itself sets Brotli, or `null`.",
                    nullable = true) String brotliLockedBy,
            @Schema(description = "Where the server itself sets gzip, or `null`.", nullable = true) String gzipLockedBy,
            @Schema(description = "Whether the Brotli native library loaded on this node; without it only gzip is "
                    + "sent.") boolean brotliNativeAvailable) {
    }

    /** The platform mail account, without its secrets. */
    public record SmtpView(
            @Schema(description = "The mail server's host name.") String host,
            @Schema(description = "Its port, or `null` for the default of the chosen TLS mode.",
                    nullable = true) Integer port,
            @Schema(description = "Whether Runway signs in.") boolean auth,
            @Schema(description = "The sign-in user name.") String username,
            @Schema(description = "The From address of every platform message.") String from,
            @Schema(description = "Whether the connection is upgraded with STARTTLS.") boolean starttls,
            @Schema(description = "Whether the connection is TLS from the start (port 465).") boolean ssl,
            @Schema(description = "`password` or `oauth2` (SASL XOAUTH2 with a client-credentials token).")
            String authMethod,
            @Schema(description = "The OAuth2 token endpoint, or `null`.", nullable = true) String oauthTokenUrl,
            @Schema(description = "The OAuth2 client ID, or `null`.", nullable = true) String oauthClientId,
            @Schema(description = "The OAuth2 scope, or `null`.", nullable = true) String oauthScope,
            @Schema(description = "Whether a password is stored. Its value is never returned.") boolean passwordSet,
            @Schema(description = "Whether an OAuth2 client secret is stored. Its value is never returned.")
            boolean oauthClientSecretSet,
            @Schema(description = "Whether enough is set to send: a host and a From address.") boolean configured) {
    }

    /**
     * What a change did.
     *
     * @param settings the settings now; for a dry run, as they still are
     * @param changed  the names of the settings that changed, or would change
     * @param cleared  the stored secrets dropped because the server they are sent to changed
     * @param applied  {@code false} for a dry run
     */
    @Schema(name = "PlatformSettingsSaved")
    public record Saved(
            @Schema(description = "The settings now; for a dry run, as they still are.") SettingsView settings,
            @Schema(description = "The names of the settings that changed, or would change; never a value.")
            List<String> changed,
            @Schema(description = "Stored secrets dropped because the server they are sent to changed: enter them "
                    + "again.") List<String> cleared,
            @Schema(description = "`false` for a dry run.") boolean applied) {
    }

    /**
     * @param to   the recipient
     * @param sent {@code false} for a dry run
     */
    public record TestEmailSent(
            @Schema(description = "The recipient.") String to,
            @Schema(description = "`true` once the mail server accepted the message; `false` for a dry run.")
            boolean sent) {
    }
}
