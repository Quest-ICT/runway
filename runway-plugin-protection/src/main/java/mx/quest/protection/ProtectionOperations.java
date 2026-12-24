package mx.quest.protection;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.console.ConsoleCallers;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.web.CidrSet;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Login protection and the abuse floor as operations shared by the protection screens and the admin API: the
 * platform's login protection (honeypot, per-IP lockout, CAPTCHA for the operator sign-in), a site's (honeypot and
 * CAPTCHA for its sign-in), and the IP blocklist with the busiest rate-limit offenders. Each operation checks its
 * caller itself. Every change applies at once.
 *
 * <p><b>Who.</b> The platform's protection and the blocklist need the plugin's own {@code protection|settings}
 * permission or the {@code MANAGE_PROTECTION} capability; reading also accepts {@code READ_SETTINGS}. A site's
 * protection needs {@code CONFIGURE_SITE} (reading also {@code READ_SITE_SETTINGS}), as its console screen does.
 *
 * <p><b>Secrets never come back:</b> the CAPTCHA secret is reported only as set or not. <b>Safety rails:</b> the
 * lockout thresholds are floored to sane positives, so no change can lock every operator out; a block refuses the
 * caller's own address, an allowlisted or loopback one, a malformed one, and a range that covers every address
 * alone or together with the blocks in force. A range wider than {@code /8} (IPv4) or {@code /16} (IPv6) needs
 * {@code MANAGE_PROTECTION}; at most {@value #MAX_BLOCKS} manual blocks, {@value #MAX_RANGES} of them ranges, are in force
 * at once, and a reason is at most {@value #MAX_REASON} characters.
 *
 * <p><b>Changes are atomic.</b> A change of settings is merged into the settings in force under the store's lock,
 * so two partial changes made at the same moment both apply; blocks are checked and applied one at a time.
 *
 * <p>Applied changes are written to the activity logs: {@code protection.settings-changed} (platform, or the
 * site's audit log for a site) with the names of the changed fields, and only when a field changed;
 * {@code protection.ip-blocked} and {@code protection.ip-unblocked}. The console screens act through these same
 * operations ({@link #consoleCaller(String)}), so they apply the same rules and write the same lines.
 */
public class ProtectionOperations {

    /** The plugin's app-realm control point for its settings and screens. */
    static final Permission APP_SETTINGS = new Permission("protection|settings", Realm.APPLICATION);

    /** The most blocks in force at once, manual and automatic together. */
    static final int MAX_BLOCKS = 10_000;

    /** The most ranges among the blocks in force: each one is compared on every request. */
    static final int MAX_RANGES = 1_000;

    /** The longest reason a block keeps, in characters. */
    static final int MAX_REASON = 500;

    /** Without {@code MANAGE_PROTECTION}, the shortest IPv4 prefix a block may have. */
    static final int WIDEST_IPV4_PREFIX = 8;

    /** Without {@code MANAGE_PROTECTION}, the shortest IPv6 prefix a block may have. */
    static final int WIDEST_IPV6_PREFIX = 16;

    /**
     * Without {@code MANAGE_PROTECTION}, the largest share of each address family the ranges in force may cover
     * together: one sixteenth (sixteen {@code /8}s of IPv4). Each range alone is bounded by the widest prefix; this
     * bounds many of them side by side, which could otherwise block almost everyone.
     */
    static final double MAX_COVERAGE = 1.0 / 16;

    /** The longest block, in seconds: a year. */
    static final long MAX_BLOCK_SECONDS = 366L * 24 * 3600;

    private final OperationGuard guard;
    private final ProtectionConfigStore store;
    private final IpBlocklist blocklist;
    private final TokenBucketRateLimiter limiter;
    private final AppActivityLog activity;
    private final SiteLogService siteLog;

    /** Held while a block is checked against the blocks in force and applied, so two blocks never race. */
    private final Object blocking = new Object();

    public ProtectionOperations(OperationGuard guard, ProtectionConfigStore store, IpBlocklist blocklist,
                                TokenBucketRateLimiter limiter, AppActivityLog activity, SiteLogService siteLog) {
        this.guard = guard;
        this.store = store;
        this.blocklist = blocklist;
        this.limiter = limiter;
        this.activity = activity;
        this.siteLog = siteLog;
    }

    // ---- the platform's login protection ----------------------------------------------------------------------

    /** The platform's login protection, secret redacted. */
    public AppProtectionView app(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, APP_SETTINGS, Permissions.MANAGE_PROTECTION, Permissions.READ_SETTINGS);
        return appView(store.appSettings());
    }

    /**
     * Changes the fields {@code change} names; the others keep their value. A threshold of 0 or less falls back to
     * its default. The CAPTCHA secret is write-only: left out, {@code null} or blank keeps the stored one. Applied, it
     * writes {@code protection.settings-changed} with the changed fields' names. A dry run checks and saves nothing.
     */
    public AppProtectionView updateApp(Caller caller, Change change, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, APP_SETTINGS, Permissions.MANAGE_PROTECTION);
        UnaryOperator<ProtectionSettings> merge = current -> merged(current, change, true);
        if (!mode.applies()) {
            return appView(merge.apply(store.appSettings()));
        }
        ProtectionConfigStore.Update update = save(() -> store.updateApp(merge));
        List<String> changed = changed(update.before(), update.after(), true);
        if (!changed.isEmpty()) {
            activity.record(caller.auditActor(), "protection.settings-changed",
                    caller.withAuditDetail(String.join(", ", changed)));
        }
        return appView(update.after());
    }

    // ---- a site's login protection ------------------------------------------------------------------------

    /** A site's login protection (honeypot and CAPTCHA), secret redacted. */
    public SiteProtectionView site(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE, Permissions.READ_SITE_SETTINGS);
        return siteView(store.perSiteSettings(siteId));
    }

    /**
     * Changes the named fields of a site's login protection. The per-IP lockout is the platform's alone (it is keyed
     * by address, platform-wide), so a change naming it is refused. Applied, it writes
     * {@code protection.settings-changed} to the site's audit log. A dry run checks and saves nothing.
     *
     * @throws OperationException {@code protection.lockout-is-platform} (400) for a lockout field
     */
    public SiteProtectionView updateSite(Caller caller, String siteId, Change change, Mode mode) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
        if (change.maxAttempts().set() || change.windowSeconds().set() || change.lockoutSeconds().set()) {
            throw new OperationException(Kind.INVALID, "protection.lockout-is-platform", "The per-IP lockout is set "
                    + "for the whole platform, not per site; leave maxAttempts, windowSeconds and lockoutSeconds out.");
        }
        UnaryOperator<ProtectionSettings> merge = current -> merged(current, change, false);
        if (!mode.applies()) {
            return siteView(merge.apply(store.perSiteSettings(siteId)));
        }
        ProtectionConfigStore.Update update = save(() -> store.updatePerSite(siteId, merge));
        List<String> changed = changed(update.before(), update.after(), false);
        if (!changed.isEmpty()) {
            siteLog.auditNow(siteId, caller.auditActor(), "protection.settings-changed",
                    caller.withAuditDetail(String.join(", ", changed)));
        }
        return siteView(update.after());
    }

    // ---- the blocklist ------------------------------------------------------------------------------------

    /** The busiest rate-limit offenders, the blocks in force and the blocks that ended recently. */
    public Blocks blocks(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, APP_SETTINGS, Permissions.MANAGE_PROTECTION, Permissions.READ_SETTINGS);
        List<Offender> offenders = new ArrayList<>();
        for (TokenBucketRateLimiter.Offender o : limiter.topOffenders(50)) {
            offenders.add(new Offender(o.ip(), o.requests(), o.throttled(), blocklist.isBlocked(o.ip())));
        }
        List<Block> active = new ArrayList<>();
        for (IpBlocklist.Entry b : blocklist.list()) {
            active.add(new Block(b.ip(), b.reason(), b.manual(),
                    b.indefinite() ? null : Instant.ofEpochSecond(b.untilEpochSeconds())));
        }
        List<EndedBlock> ended = new ArrayList<>();
        for (IpBlocklist.Lapsed e : blocklist.recentlyEnded()) {
            ended.add(new EndedBlock(e.ip(), e.reason(), e.manual(), Instant.ofEpochSecond(e.endedAt())));
        }
        return new Blocks(offenders, active, ended);
    }

    /**
     * Blocks an address or range for {@code seconds} (0: until unblocked). The block is kept across restarts.
     * Applied, it writes {@code protection.ip-blocked}. A dry run checks and blocks nothing.
     *
     * @param self the address the caller came from, which is never blocked
     * @param reason why, shown on the console; blank is {@code "manual"}
     * @throws OperationException {@code protection.invalid-address} (400) for a malformed address or range, or one
     *                            that covers every address alone or with the blocks in force;
     *                            {@code protection.invalid-duration} or {@code protection.invalid-reason} (400);
     *                            {@code protection.range-too-wide} (403) for a range wider than {@code /8} (IPv4) or
     *                            {@code /16} (IPv6) without {@code MANAGE_PROTECTION}; {@code protection.refused}
     *                            (409) for the caller's own address or an allowlisted one;
     *                            {@code protection.too-many-blocks} (409) when the blocks in force are at their limit
     */
    public Block block(Caller caller, String address, long seconds, String reason, String self, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, APP_SETTINGS, Permissions.MANAGE_PROTECTION);
        String target = address == null ? "" : address.trim();
        synchronized (blocking) {
            List<IpBlocklist.Entry> active = blocklist.list();
            switch (checkAddress(target, self, active)) {
                case MALFORMED -> throw new OperationException(Kind.INVALID, "protection.invalid-address", "'"
                        + target + "' is not an IP address or range, such as 203.0.113.7 or 203.0.113.0/24.", "ip",
                        Map.of()).withConsoleMessage("dos.block.malformed");
                case CATCH_ALL -> throw new OperationException(Kind.INVALID, "protection.invalid-address", "A range "
                        + "that covers every address, alone or with the blocks in force, would block everyone; "
                        + "block a narrower one.", "ip", Map.of()).withConsoleMessage("dos.block.catchAll");
                case OWN_OR_ALLOWLISTED -> throw refusedOwn();
                case OK -> { }
            }
            if (tooWide(target) && !guard.may(caller, Permissions.MANAGE_PROTECTION)) {
                throw new OperationException(Kind.FORBIDDEN, "protection.range-too-wide", "A range wider than /"
                        + WIDEST_IPV4_PREFIX + " (IPv4) or /" + WIDEST_IPV6_PREFIX + " (IPv6) needs the permission "
                        + "MANAGE_PROTECTION.", "ip", Map.of()).withConsoleMessage("dos.block.tooWide");
            }
            if (!guard.may(caller, Permissions.MANAGE_PROTECTION)) {
                List<String> together = new ArrayList<>(active.size() + 1);
                active.forEach(entry -> together.add(entry.ip()));
                together.add(target);
                if (coverage(together, true) > MAX_COVERAGE || coverage(together, false) > MAX_COVERAGE) {
                    throw new OperationException(Kind.FORBIDDEN, "protection.coverage-too-wide", "With the blocks "
                            + "in force this would block more than a sixteenth of all addresses (sixteen /8 ranges of "
                            + "IPv4); that needs the permission MANAGE_PROTECTION.", "ip", Map.of())
                            .withConsoleMessage("dos.block.tooMuch");
                }
            }
            if (seconds < 0 || seconds > MAX_BLOCK_SECONDS) {
                throw new OperationException(Kind.INVALID, "protection.invalid-duration", "seconds is 0 (until "
                        + "unblocked) to " + MAX_BLOCK_SECONDS + " (a year).", "seconds", Map.of())
                        .withConsoleMessage("dos.block.invalidDuration");
            }
            String why = reason == null || reason.isBlank() ? "manual" : reason.trim();
            if (why.length() > MAX_REASON) {
                throw new OperationException(Kind.INVALID, "protection.invalid-reason", "reason is at most "
                        + MAX_REASON + " characters.", "reason", Map.of())
                        .withConsoleMessage("dos.block.reasonTooLong");
            }
            // Manual blocks only: the rate limiter's automatic ones come and go with an attack, and must never
            // leave an operator unable to block the attacking range exactly when it is needed.
            List<IpBlocklist.Entry> manual = active.stream().filter(IpBlocklist.Entry::manual).toList();
            boolean replaces = manual.stream().anyMatch(entry -> entry.ip().equals(target));
            long ranges = manual.stream().filter(entry -> isRange(entry.ip())).count();
            if (!replaces && (manual.size() >= MAX_BLOCKS || (isRange(target) && ranges >= MAX_RANGES))) {
                throw new OperationException(Kind.CONFLICT, "protection.too-many-blocks", "At most " + MAX_BLOCKS
                        + " manual blocks, " + MAX_RANGES + " of them ranges, are in force at once; unblock some "
                        + "first.",
                        "ip", Map.of()).withConsoleMessage("dos.block.tooMany");
            }
            Instant until = seconds == 0 ? null : Instant.now().plusSeconds(seconds);
            if (mode.applies()) {
                if (!blocklist.block(target, seconds, why, true)) {
                    throw refusedOwn();
                }
                activity.record(caller.auditActor(), "protection.ip-blocked", caller.withAuditDetail(target + " "
                        + (seconds == 0 ? "indefinite" : seconds + "s")));
            }
            return new Block(target, why, true, until);
        }
    }

    private static OperationException refusedOwn() {
        return new OperationException(Kind.CONFLICT, "protection.refused", "Refusing to block your own address or "
                + "an allowlisted one.", "ip", Map.of()).withConsoleMessage("dos.block.refused");
    }

    /**
     * Removes a block. Applied, it writes {@code protection.ip-unblocked}. A dry run changes nothing.
     *
     * @return whether a block was in force for exactly that address or range
     */
    public Unblocked unblock(Caller caller, String address, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, APP_SETTINGS, Permissions.MANAGE_PROTECTION);
        String target = address == null ? "" : address.trim();
        synchronized (blocking) {
            boolean present = blocklist.list().stream().anyMatch(entry -> entry.ip().equals(target));
            if (mode.applies() && present) {
                blocklist.unblock(target);
                activity.record(caller.auditActor(), "protection.ip-unblocked", caller.withAuditDetail(target));
            }
            return new Unblocked(target, present, mode.applies());
        }
    }

    /**
     * The signed-in person a console screen acts for, as these operations' caller: in the site realm for
     * {@code siteId}, or the platform realm when it is {@code null}. Refuses with {@code 403} when no one is signed
     * in, which a gated screen never sees.
     */
    static Caller.Person consoleCaller(String siteId) {
        return ConsoleCallers.person(SecurityContextHolder.getContext().getAuthentication(), siteId);
    }

    /** What a block target is. */
    private enum AddressCheck { OK, MALFORMED, CATCH_ALL, OWN_OR_ALLOWLISTED }

    /**
     * Checks a block target: an IP address or a range; not one that covers every address, alone or together with
     * the blocks in force ({@code active}); not one that holds {@code self} (the caller's own address); and not
     * allowlisted (loopback and trusted ranges).
     */
    private AddressCheck checkAddress(String target, String self, List<IpBlocklist.Entry> active) {
        CidrSet.Parsed parsed = CidrSet.parse(List.of(target));
        if (target.isBlank() || !parsed.rejected().isEmpty()) {
            return AddressCheck.MALFORMED;
        }
        List<String> together = new ArrayList<>(active.size() + 1);
        active.forEach(entry -> together.add(entry.ip()));
        together.add(target);
        if (CidrSet.parse(together).set().hasCatchAll()) {
            return AddressCheck.CATCH_ALL;
        }
        if (target.equals(self) || (self != null && !self.isBlank() && parsed.set().contains(self))
                || blocklist.isAllowlisted(target)) {
            return AddressCheck.OWN_OR_ALLOWLISTED;
        }
        return AddressCheck.OK;
    }

    /**
     * The share of the IPv4 ({@code ipv4}) or IPv6 address space the ranges among the targets cover together, from
     * 0 to 1: each range counts {@code 2^-prefix}, and a range inside another listed one is not counted twice. Single
     * addresses count nothing: {@link #MAX_BLOCKS} already bounds them, far below any share that matters. An
     * IPv4-mapped IPv6 range counts as the IPv4 range it holds; a malformed target counts nothing (it is refused
     * before this is asked).
     */
    static double coverage(List<String> targets, boolean ipv4) {
        List<Network> networks = new ArrayList<>();
        for (String target : new java.util.LinkedHashSet<>(targets)) {
            Network network = Network.of(target);
            if (network == null || network.ipv4() != ipv4) {
                continue;
            }
            if (network.prefix() < (ipv4 ? 32 : 128)) {
                networks.add(network); // at most MAX_RANGES of them, so the pairwise check stays small
            }
        }
        double total = 0;
        for (int i = 0; i < networks.size(); i++) {
            Network one = networks.get(i);
            boolean inside = false;
            for (int j = 0; j < networks.size() && !inside; j++) {
                Network other = networks.get(j);
                // Inside a wider one, or a duplicate of one listed earlier (an address written two ways).
                inside = j != i && other.holds(one) && (other.prefix() < one.prefix() || j < i);
            }
            if (!inside) {
                total += Math.pow(2, -one.prefix());
            }
        }
        return total;
    }

    /** One block target as a network: its family, its address bits and its prefix length. */
    private record Network(boolean ipv4, java.math.BigInteger bits, int prefix) {

        static Network of(String target) {
            String text = target == null ? "" : target.trim();
            int slash = text.indexOf('/');
            String host = slash < 0 ? text : text.substring(0, slash).trim();
            int zone = host.indexOf('%');
            if (zone >= 0) {
                host = host.substring(0, zone);
            }
            try {
                byte[] address = InetAddress.ofLiteral(host).getAddress();
                boolean v4 = address.length == 4;
                int width = v4 ? 32 : 128;
                int prefix = slash < 0 ? width : Integer.parseInt(text.substring(slash + 1).trim());
                if (v4 && host.indexOf(':') >= 0) {
                    prefix -= 96; // ::ffff:a.b.c.d/N is the IPv4 range /N-96
                }
                if (prefix < 0 || prefix > width) {
                    return null;
                }
                return new Network(v4, new java.math.BigInteger(1, address), prefix);
            } catch (RuntimeException malformed) {
                return null;
            }
        }

        /** Whether {@code other} lies inside this network. */
        boolean holds(Network other) {
            if (other.ipv4 != ipv4 || other.prefix < prefix) {
                return false;
            }
            int shift = (ipv4 ? 32 : 128) - prefix;
            return bits.shiftRight(shift).equals(other.bits.shiftRight(shift));
        }
    }

    /** Whether a block target is a range, as the blocklist counts one: written with a prefix length. */
    private static boolean isRange(String target) {
        return target != null && target.indexOf('/') >= 0;
    }

    /**
     * Whether a well-formed block target is wider than {@code /8} (IPv4) or {@code /16} (IPv6). An IPv4-mapped
     * IPv6 range ({@code ::ffff:10.0.0.0/104}) counts as the IPv4 range it holds.
     */
    static boolean tooWide(String target) {
        int slash = target.indexOf('/');
        if (slash < 0) {
            return false;
        }
        String host = target.substring(0, slash).trim();
        int zone = host.indexOf('%');
        if (zone >= 0) {
            host = host.substring(0, zone);
        }
        int bits;
        byte[] address;
        try {
            bits = Integer.parseInt(target.substring(slash + 1).trim());
            address = InetAddress.ofLiteral(host).getAddress();
        } catch (RuntimeException malformed) {
            return false; // refused as malformed before this is asked
        }
        if (address.length == 4) {
            return (host.indexOf(':') >= 0 ? bits - 96 : bits) < WIDEST_IPV4_PREFIX;
        }
        return bits < WIDEST_IPV6_PREFIX;
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private ProtectionSettings merged(ProtectionSettings current, Change change, boolean withLockout) {
        ProtectionSettings.Captcha captcha = current.captcha();
        String provider = change.provider().or(captcha.provider());
        if (change.provider().set() && provider != null && !ProtectionForm.PROVIDERS.contains(provider.trim())) {
            throw new OperationException(Kind.INVALID, "protection.invalid-provider", "'" + provider + "' is not a "
                    + "CAPTCHA mode; send " + String.join(" or ", ProtectionForm.PROVIDERS) + ".", "provider",
                    Map.of()).withConsoleMessage("protection.screen.invalidProvider");
        }
        Double score = change.scoreThreshold().or(captcha.scoreThreshold());
        if (score == null || score < 0 || score > 1) {
            throw new OperationException(Kind.INVALID, "protection.invalid-score", "scoreThreshold is 0.0 to 1.0.",
                    "scoreThreshold", Map.of()).withConsoleMessage("protection.screen.invalidScore");
        }
        boolean captchaOn = Boolean.TRUE.equals(change.captchaEnabled().or(captcha.enabled()));
        String secret = change.secretKey().set() && change.secretKey().value() != null
                && !change.secretKey().value().isBlank() ? change.secretKey().value() : null;
        if (secret != null && !store.secretStorable()) {
            throw new OperationException(Kind.CONFLICT, "settings.no-secret-key", "Cannot store the CAPTCHA secret: "
                    + "no encryption key is configured (runway.security.secret-key on the server).", "secretKey",
                    Map.of()).withConsoleMessage("protection.screen.noCipher");
        }
        return ProtectionForm.merge(current,
                Boolean.TRUE.equals(change.honeypotEnabled().or(current.honeypotEnabled())),
                withLockout ? number(change.maxAttempts(), current.maxAttempts()) : 0,
                withLockout ? number(change.windowSeconds(), current.windowSeconds()) : 0,
                withLockout ? number(change.lockoutSeconds(), current.lockoutSeconds()) : 0,
                captchaOn, provider, change.siteKey().or(captcha.siteKey()), secret, score);
    }

    private static int number(Patch<Integer> patch, int current) {
        Integer value = patch.or(current);
        return value == null ? 0 : value;
    }

    /** The names of the fields that differ, as the audit line lists them; the screens use it too. */
    static List<String> changed(ProtectionSettings before, ProtectionSettings after, boolean withLockout) {
        List<String> out = new ArrayList<>();
        diff(out, "honeypot", before.honeypotEnabled(), after.honeypotEnabled());
        if (withLockout) {
            diff(out, "maxAttempts", before.maxAttempts(), after.maxAttempts());
            diff(out, "windowSeconds", before.windowSeconds(), after.windowSeconds());
            diff(out, "lockoutSeconds", before.lockoutSeconds(), after.lockoutSeconds());
        }
        diff(out, "captcha", before.captcha().enabled(), after.captcha().enabled());
        diff(out, "provider", before.captcha().provider(), after.captcha().provider());
        diff(out, "siteKey", before.captcha().siteKey(), after.captcha().siteKey());
        diff(out, "secretKey", before.captcha().secretKey(), after.captcha().secretKey());
        diff(out, "scoreThreshold", before.captcha().scoreThreshold(), after.captcha().scoreThreshold());
        return out;
    }

    private static void diff(List<String> out, String name, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            out.add(name);
        }
    }

    private interface Save {
        ProtectionConfigStore.Update run() throws IOException;
    }

    private static ProtectionConfigStore.Update save(Save save) {
        try {
            return save.run();
        } catch (IllegalStateException noKey) {
            throw new OperationException(Kind.CONFLICT, "settings.no-secret-key", "Cannot store the CAPTCHA secret: "
                    + "no encryption key is configured (runway.security.secret-key on the server).")
                    .withConsoleMessage("protection.screen.noCipher");
        } catch (IOException failed) {
            throw new OperationException(Kind.UNAVAILABLE, "protection.save-failed", "The protection settings "
                    + "could not be saved; the server log says why.").withConsoleMessage("protection.screen.failed");
        }
    }

    private static AppProtectionView appView(ProtectionSettings s) {
        return new AppProtectionView(s.honeypotEnabled(), s.maxAttempts(), s.windowSeconds(), s.lockoutSeconds(),
                captcha(s.captcha()));
    }

    private static SiteProtectionView siteView(ProtectionSettings s) {
        return new SiteProtectionView(s.honeypotEnabled(), captcha(s.captcha()));
    }

    private static CaptchaView captcha(ProtectionSettings.Captcha c) {
        return new CaptchaView(c.enabled(), c.provider(), c.siteKey(), c.secretKey() != null
                && !c.secretKey().isBlank(), c.scoreThreshold());
    }

    // ---- records ------------------------------------------------------------------------------------------

    /**
     * A change of login protection: each field left {@link Patch#keep()} stays as it is.
     *
     * @param secretKey write-only; {@code null} or blank keeps the stored secret
     */
    public record Change(Patch<Boolean> honeypotEnabled, Patch<Integer> maxAttempts, Patch<Integer> windowSeconds,
                         Patch<Integer> lockoutSeconds, Patch<Boolean> captchaEnabled, Patch<String> provider,
                         Patch<String> siteKey, Patch<String> secretKey, Patch<Double> scoreThreshold) {
    }

    /** The platform's login protection (the operator sign-in). */
    public record AppProtectionView(
            @Schema(description = "Whether the hidden honeypot field turns away form-filling robots.")
            boolean honeypotEnabled,
            @Schema(description = "Failed sign-ins from one address, within the window, that lock it out.")
            int maxAttempts,
            @Schema(description = "The window for counting failures, in seconds.") int windowSeconds,
            @Schema(description = "How long a locked-out address waits, in seconds.") int lockoutSeconds,
            @Schema(description = "The CAPTCHA on the operator sign-in.") CaptchaView captcha) {
    }

    /** A site's login protection. The per-IP lockout is the platform's. */
    public record SiteProtectionView(
            @Schema(description = "Whether the hidden honeypot field turns away form-filling robots.")
            boolean honeypotEnabled,
            @Schema(description = "The CAPTCHA on the site's sign-in.") CaptchaView captcha) {
    }

    /** A CAPTCHA's settings, without its secret. */
    public record CaptchaView(
            @Schema(description = "Whether sign-in requires the CAPTCHA.") boolean enabled,
            @Schema(description = "`recaptcha-v2` (checkbox) or `recaptcha-v3` (invisible, scored).") String provider,
            @Schema(description = "The public site key shown in the page.") String siteKey,
            @Schema(description = "Whether the secret is stored. Its value is never returned.") boolean secretSet,
            @Schema(description = "For `recaptcha-v3`, the lowest score accepted, 0.0 to 1.0.")
            double scoreThreshold) {
    }

    /** What the abuse floor shows. */
    public record Blocks(
            @Schema(description = "The busiest addresses at the rate limiter, at most 50.") List<Offender> offenders,
            @Schema(description = "The blocks in force.") List<Block> blocks,
            @Schema(description = "Blocks that ended recently, so a short automatic block still leaves a trace.")
            List<EndedBlock> ended) {
    }

    /** One rate-limit offender. */
    public record Offender(
            @Schema(description = "The address.") String ip,
            @Schema(description = "Its requests counted.") long requests,
            @Schema(description = "How many were turned away with 429.") long throttled,
            @Schema(description = "Whether it is blocked now.") boolean blocked) {
    }

    /** One block in force. */
    public record Block(
            @Schema(description = "The address or range.") String ip,
            @Schema(description = "Why.") String reason,
            @Schema(description = "`true` for an operator's block (kept across restarts); `false` for an automatic "
                    + "one.") boolean manual,
            @Schema(description = "When it ends; `null` until unblocked.") Instant until) {
    }

    /** A block that is no longer in force. */
    public record EndedBlock(
            @Schema(description = "The address or range.") String ip,
            @Schema(description = "Why it was blocked.") String reason,
            @Schema(description = "Whether it was an operator's block.") boolean manual,
            @Schema(description = "When it ended.") Instant endedAt) {
    }

    /**
     * @param ip      the address or range
     * @param removed whether a block was in force for it
     * @param applied {@code false} for a dry run
     */
    public record Unblocked(
            @Schema(description = "The address or range.") String ip,
            @Schema(description = "Whether a block was in force for exactly it (and, applied, is now removed).")
            boolean removed,
            @Schema(description = "`false` for a dry run.") boolean applied) {
    }
}
