package mx.quest.protection;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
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
 * <p><b>Secrets never come back:</b> the CAPTCHA secret is reported only as set or not. <b>Safety rails:</b> a
 * lockout value outside its range is refused, so no change can lock clients out after one typo or for longer than a
 * day, nor switch the lockout off; a block refuses the caller's own address, an allowlisted or loopback one, a
 * malformed one, and a range that covers every address alone or together with the manual blocks in force. A range
 * wider than {@code /8} (IPv4) or {@code /32} (IPv6), and ranges that together pass a share of the addresses, need
 * {@code MANAGE_PROTECTION}; at most {@value #MAX_BLOCKS} manual blocks, {@value #MAX_RANGES} of them ranges, are in
 * force at once, and a reason is at most {@value #MAX_REASON} characters. The rate limiter's automatic blocks count
 * for none of these rules.
 *
 * <p><b>One form.</b> A block target is taken in any written form and kept, answered and journaled in the canonical
 * one ({@link IpAddresses}).
 *
 * <p><b>Changes are atomic.</b> A change of settings is merged into the settings in force under the store's lock,
 * so two partial changes made at the same moment both apply; blocks are checked and applied one at a time. Both
 * start from the stored file. On a cluster the other nodes take a change over within seconds.
 *
 * <p>Applied changes are written to the activity logs: {@code protection.settings-changed} (platform, or the
 * site's audit log for a site) with the names of the changed fields, and only when a field changed;
 * {@code protection.ip-blocked} and {@code protection.ip-unblocked}. The console screens act through these same
 * operations ({@link #consoleCaller(String)}), so they apply the same rules and write the same lines.
 */
public class ProtectionOperations {

    /** The plugin's app-realm control point for its settings and screens. */
    static final Permission APP_SETTINGS = new Permission("protection|settings", Realm.APPLICATION);

    /** The most manual blocks in force at once. The automatic ones have their own limit and never use this up. */
    static final int MAX_BLOCKS = 10_000;

    /** The most ranges among the manual blocks in force: each one is compared on every request. */
    static final int MAX_RANGES = 1_000;

    /** The longest reason a block keeps, in characters. */
    static final int MAX_REASON = 500;

    /** Without {@code MANAGE_PROTECTION}, the shortest IPv4 prefix a block may have. */
    static final int WIDEST_IPV4_PREFIX = 8;

    /**
     * Without {@code MANAGE_PROTECTION}, the shortest IPv6 prefix a block may have: {@code /32}, what a provider
     * normally gets.
     */
    static final int WIDEST_IPV6_PREFIX = 32;

    /**
     * Without {@code MANAGE_PROTECTION}, the largest share of the IPv4 addresses the ranges in force may cover
     * together: one sixteenth (sixteen {@code /8}s). Each range alone is bounded by the widest prefix; this bounds
     * many of them side by side, which could otherwise block almost everyone.
     */
    static final double MAX_IPV4_COVERAGE = 1.0 / 16;

    /**
     * The same for IPv6: a {@code /24} in all, that is 256 networks of {@code /32}. It is not a sixteenth of the
     * family, because IPv6 visitors do not spread over 2^128 addresses. They sit in a dozen regional pools of a
     * {@code /12} or less, and within those in a few thousand provider networks: a share of the whole family that
     * looks tiny would hold all of them. A {@code /24} is a 4096th part of one such {@code /12}.
     */
    static final double MAX_IPV6_COVERAGE = 1.0 / (1 << 24);

    /** The page size of {@link #blocks} when none is asked for, which is also the largest. */
    static final int MAX_PAGE = 500;

    /** What an activity line adds when the change could not be written to the stored file. */
    private static final String UNSAVED = " (not saved yet)";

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
     * Changes the fields {@code change} names; the others keep their value. A lockout value of 0 or less is its
     * default, and one outside its range is refused. The CAPTCHA secret is write-only: left out, {@code null} or blank keeps the stored one. Applied, it
     * writes {@code protection.settings-changed} with the changed fields' names. A dry run checks and saves nothing.
     *
     * @throws OperationException {@code protection.invalid-lockout} (400) for a lockout value out of range,
     *                            {@code protection.invalid-provider} or {@code protection.invalid-score} (400),
     *                            {@code settings.no-secret-key} (409) for a new secret without an encryption key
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

    /**
     * The busiest rate-limit offenders, a page of the blocks in force and the blocks that ended recently.
     *
     * @param manual {@code true} for the manual blocks only, {@code false} for the automatic ones, {@code null} for
     *               both
     * @param limit  the page size, 1 to {@value #MAX_PAGE}; {@code null} is the largest
     * @param cursor the page before's {@link Blocks#next()}, or {@code null} for the first
     * @throws OperationException {@code request.invalid-parameter} (400) for a limit out of range or a bad cursor
     */
    public Blocks blocks(Caller caller, Boolean manual, Integer limit, String cursor) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, APP_SETTINGS, Permissions.MANAGE_PROTECTION, Permissions.READ_SETTINGS);
        if (limit != null && (limit < 1 || limit > MAX_PAGE)) {
            throw new OperationException(Kind.INVALID, "request.invalid-parameter", "limit is 1 to " + MAX_PAGE
                    + ".", "limit", Map.of());
        }
        IpBlocklist.Page page;
        try {
            page = blocklist.page(manual, limit == null ? MAX_PAGE : limit, cursor);
        } catch (IllegalArgumentException badCursor) {
            throw new OperationException(Kind.INVALID, "request.invalid-parameter", "The cursor is not one this "
                    + "call gave. Start again without a cursor.", "cursor", Map.of());
        }
        List<Block> active = new ArrayList<>();
        for (IpBlocklist.Entry b : page.entries()) {
            active.add(new Block(b.ip(), b.reason(), b.manual(),
                    b.indefinite() ? null : Instant.ofEpochSecond(b.untilEpochSeconds()),
                    b.manual() && blocklist.isUnsaved(b.ip())));
        }
        List<Offender> offenders = new ArrayList<>();
        for (TokenBucketRateLimiter.Offender o : limiter.topOffenders(50)) {
            offenders.add(new Offender(o.ip(), o.requests(), o.throttled(), blocklist.isBlocked(o.ip())));
        }
        // Read last: listing the blocks is what notices the ones that have ended.
        List<EndedBlock> ended = new ArrayList<>();
        for (IpBlocklist.Lapsed e : blocklist.recentlyEnded()) {
            ended.add(new EndedBlock(e.ip(), e.reason(), e.manual(), Instant.ofEpochSecond(e.endedAt())));
        }
        return new Blocks(offenders, active, page.next(), page.manualTotal(), page.automaticTotal(), ended);
    }

    /**
     * Blocks an address or range for {@code seconds} (0: until unblocked). The block is kept across restarts, unless
     * the answer says it is {@link Block#unsaved() unsaved}: it then applies on this node only until it can be stored.
     * Applied, it writes {@code protection.ip-blocked}. A dry run checks and blocks nothing.
     *
     * @param address the address or range, in any written form; the answer and the activity line name it in the
     *                canonical one
     * @param self    the address the caller came from, which is never blocked
     * @param reason  why, shown on the console; blank is {@code "manual"}
     * @throws OperationException {@code protection.invalid-address} (400) for a malformed address or range, or one
     *                            that covers every address alone or with the manual blocks in force;
     *                            {@code protection.invalid-duration} or {@code protection.invalid-reason} (400);
     *                            {@code protection.range-too-wide} (403) for a range wider than {@code /8} (IPv4) or
     *                            {@code /32} (IPv6), and {@code protection.coverage-too-wide} (403) for one that
     *                            brings the ranges in force past a sixteenth of the IPv4 addresses or an IPv6
     *                            {@code /24}, both without {@code MANAGE_PROTECTION}; {@code protection.refused}
     *                            (409) for the caller's own address or an allowlisted one;
     *                            {@code protection.too-many-blocks} (409) when the manual blocks are at their limit
     */
    public Block block(Caller caller, String address, long seconds, String reason, String self, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, APP_SETTINGS, Permissions.MANAGE_PROTECTION);
        String target = IpAddresses.canonical(address);
        if (target == null) {
            throw new OperationException(Kind.INVALID, "protection.invalid-address", "'"
                    + (address == null ? "" : address.trim()) + "' is not an IP address or range, such as 203.0.113.7 "
                    + "or 203.0.113.0/24.", "ip", Map.of()).withConsoleMessage("dos.block.malformed");
        }
        synchronized (blocking) {
            // Manual blocks only: the rate limiter's automatic ones come and go with an attack. They must neither
            // leave an operator unable to block the attacking range exactly when it is needed, nor slow this down.
            List<IpBlocklist.Entry> manual = blocklist.manualBlocks();
            switch (checkAddress(target, self, manual)) {
                case CATCH_ALL -> throw new OperationException(Kind.INVALID, "protection.invalid-address", "A range "
                        + "that covers every address, alone or with the blocks in force, would block everyone; "
                        + "block a narrower one.", "ip", Map.of()).withConsoleMessage("dos.block.catchAll");
                case OWN_OR_ALLOWLISTED -> throw refusedOwn();
                case OK -> { }
            }
            if (!guard.may(caller, Permissions.MANAGE_PROTECTION)) {
                if (tooWide(target)) {
                    throw new OperationException(Kind.FORBIDDEN, "protection.range-too-wide", "A range wider than /"
                            + WIDEST_IPV4_PREFIX + " (IPv4) or /" + WIDEST_IPV6_PREFIX + " (IPv6) needs the "
                            + "permission MANAGE_PROTECTION.", "ip", Map.of()).withConsoleMessage("dos.block.tooWide");
                }
                if (tooMuch(target, manual)) {
                    throw new OperationException(Kind.FORBIDDEN, "protection.coverage-too-wide", "With the ranges "
                            + "in force this would block more than a sixteenth of the IPv4 addresses (sixteen /8 "
                            + "ranges), or more IPv6 addresses than a /24 holds (256 ranges of /32); that needs the "
                            + "permission MANAGE_PROTECTION.", "ip", Map.of())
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
            boolean replaces = manual.stream().anyMatch(entry -> entry.ip().equals(target));
            long ranges = manual.stream().filter(entry -> IpAddresses.isRange(entry.ip())).count();
            if (!replaces && (manual.size() >= MAX_BLOCKS
                    || (IpAddresses.isRange(target) && ranges >= MAX_RANGES))) {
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
                boolean unsaved = blocklist.isUnsaved(target);
                activity.record(caller.auditActor(), "protection.ip-blocked", caller.withAuditDetail(target + " "
                        + (seconds == 0 ? "indefinite" : seconds + "s") + (unsaved ? UNSAVED : "")));
                return new Block(target, why, true, until, unsaved);
            }
            return new Block(target, why, true, until, false);
        }
    }

    private static OperationException refusedOwn() {
        return new OperationException(Kind.CONFLICT, "protection.refused", "Refusing to block your own address or "
                + "an allowlisted one.", "ip", Map.of()).withConsoleMessage("dos.block.refused");
    }

    /**
     * Removes a block. Applied, it writes {@code protection.ip-unblocked}. A dry run changes nothing.
     *
     * @param address the address or range, in any written form. An IPv6 address without a block of its own names the
     *                automatic block of its {@code /64}
     * @return whether a block was in force, and which
     */
    public Unblocked unblock(Caller caller, String address, Mode mode) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, APP_SETTINGS, Permissions.MANAGE_PROTECTION);
        synchronized (blocking) {
            IpBlocklist.Entry block = blocklist.named(address);
            String target = block != null ? block.ip() : address == null ? "" : IpAddresses.key(address);
            boolean unsaved = false;
            if (mode.applies() && block != null) {
                blocklist.unblock(target);
                unsaved = block.manual() && blocklist.isUnsaved(target);
                activity.record(caller.auditActor(), "protection.ip-unblocked",
                        caller.withAuditDetail(target + (unsaved ? UNSAVED : "")));
            }
            return new Unblocked(target, block != null, mode.applies(), unsaved);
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

    /** What a well-formed block target is. */
    private enum AddressCheck { OK, CATCH_ALL, OWN_OR_ALLOWLISTED }

    /**
     * Checks a canonical block target: not one that covers every address, alone or together with the manual blocks in
     * force; not one that holds {@code self} (the caller's own address); and not allowlisted (loopback and trusted
     * ranges).
     */
    private AddressCheck checkAddress(String target, String self, List<IpBlocklist.Entry> manual) {
        List<String> together = new ArrayList<>(manual.size() + 1);
        manual.forEach(entry -> together.add(entry.ip()));
        together.add(target);
        if (CidrSet.of(together).hasCatchAll()) {
            return AddressCheck.CATCH_ALL;
        }
        String own = self == null ? "" : IpAddresses.key(self);
        if (target.equals(own) || CidrSet.of(List.of(target)).contains(own) || blocklist.isAllowlisted(target)) {
            return AddressCheck.OWN_OR_ALLOWLISTED;
        }
        return AddressCheck.OK;
    }

    /**
     * Whether blocking {@code target} would bring the ranges in force to more than their family's share
     * ({@link #MAX_IPV4_COVERAGE}, {@link #MAX_IPV6_COVERAGE}). A single address, a range inside one that counts and a
     * target of the other family add nothing, so they are never refused for what is already there.
     */
    private static boolean tooMuch(String target, List<IpBlocklist.Entry> manual) {
        if (!IpAddresses.isRange(target)) {
            return false;
        }
        boolean ipv4 = isIpv4(target);
        List<String> ranges = new ArrayList<>(manual.stream().map(IpBlocklist.Entry::ip).toList());
        double before = coverage(ranges, ipv4);
        ranges.add(target);
        double after = coverage(ranges, ipv4);
        return after > before && after > (ipv4 ? MAX_IPV4_COVERAGE : MAX_IPV6_COVERAGE);
    }

    /**
     * The share of the IPv4 ({@code ipv4}) or IPv6 address space the ranges among the targets cover together, from
     * 0 to 1: each range counts {@code 2^-prefix}, and a range inside another listed one is not counted twice. Single
     * addresses count nothing: {@link #MAX_BLOCKS} already bounds them, far below any share that matters. Neither
     * does a range wider than {@link #tooWide} allows: only a holder of {@code MANAGE_PROTECTION} can have set it, and
     * it must not use up what the others may block. The ranges inside it do count: it may end before they do.
     *
     * @param targets canonical addresses and ranges; anything else counts nothing
     */
    static double coverage(List<String> targets, boolean ipv4) {
        List<Network> networks = new ArrayList<>();
        for (String target : targets) {
            if (IpAddresses.isRange(target) && isIpv4(target) == ipv4
                    && target.equals(IpAddresses.canonical(target)) && !tooWide(target)) {
                networks.add(Network.of(target));
            }
        }
        // In this order a range comes right after the widest one that holds it, or after others that one holds.
        networks.sort(java.util.Comparator.comparing(Network::bits).thenComparingInt(Network::prefix));
        double total = 0;
        Network widest = null;
        for (Network network : networks) {
            if (widest != null && widest.holds(network)) {
                continue;
            }
            widest = network;
            total += Math.pow(2, -network.prefix());
        }
        return total;
    }

    /** One canonical range: its address bits, the family's width and its prefix length. */
    private record Network(java.math.BigInteger bits, int width, int prefix) {

        static Network of(String range) {
            int slash = range.indexOf('/');
            byte[] address = IpAddresses.bytes(range.substring(0, slash));
            return new Network(new java.math.BigInteger(1, address), address.length * 8,
                    Integer.parseInt(range.substring(slash + 1)));
        }

        /** Whether {@code other}, of the same family, lies inside this network. */
        boolean holds(Network other) {
            int shift = width - prefix;
            return other.prefix >= prefix && bits.shiftRight(shift).equals(other.bits.shiftRight(shift));
        }
    }

    private static boolean isIpv4(String canonical) {
        return canonical.indexOf(':') < 0;
    }

    private static int widestPrefix(boolean ipv4) {
        return ipv4 ? WIDEST_IPV4_PREFIX : WIDEST_IPV6_PREFIX;
    }

    /** Whether a canonical block target is wider than {@code /8} (IPv4) or {@code /32} (IPv6). */
    static boolean tooWide(String target) {
        int slash = target.indexOf('/');
        return slash >= 0 && Integer.parseInt(target.substring(slash + 1)) < widestPrefix(isIpv4(target));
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
                withLockout ? lockout("maxAttempts", change.maxAttempts(), current.maxAttempts(),
                        ProtectionSettings.FEWEST_ATTEMPTS, ProtectionSettings.MOST_ATTEMPTS) : 0,
                withLockout ? lockout("windowSeconds", change.windowSeconds(), current.windowSeconds(),
                        ProtectionSettings.SHORTEST_WINDOW_SECONDS, ProtectionSettings.LONGEST_WINDOW_SECONDS) : 0,
                withLockout ? lockout("lockoutSeconds", change.lockoutSeconds(), current.lockoutSeconds(),
                        ProtectionSettings.SHORTEST_LOCKOUT_SECONDS, ProtectionSettings.LONGEST_LOCKOUT_SECONDS) : 0,
                captchaOn, provider, change.siteKey().or(captcha.siteKey()), secret, score);
    }

    /**
     * A lockout value to save: 0 (its default) for {@code null}, 0 or less; refused outside its range, unless it is
     * the one in force already (a console save names every field).
     */
    private static int lockout(String name, Patch<Integer> patch, int current, int least, int most) {
        Integer value = patch.or(current);
        if (value == null || value <= 0) {
            return 0;
        }
        if (value != current && (value < least || value > most)) {
            throw new OperationException(Kind.INVALID, "protection.invalid-lockout", name + " is " + least + " to "
                    + most + ", or 0 for its default.", name, Map.of())
                    .withConsoleMessage("protection.screen.invalidLockout");
        }
        return value;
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
        /** Never the secret. */
        @Override
        public String toString() {
            return "Change[honeypotEnabled=" + honeypotEnabled + ", maxAttempts=" + maxAttempts + ", windowSeconds="
                    + windowSeconds + ", lockoutSeconds=" + lockoutSeconds + ", captchaEnabled=" + captchaEnabled
                    + ", provider=" + provider + ", siteKey=" + siteKey + ", secretKey="
                    + (secretKey.set() ? "***" : "kept") + ", scoreThreshold=" + scoreThreshold + "]";
        }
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
            @Schema(description = "Whether a usable secret is stored. Its value is never returned. `false` also when "
                    + "the stored one cannot be decrypted because the server's encryption key is missing or has "
                    + "changed; the CAPTCHA is then not asked, and the stored secret is kept.") boolean secretSet,
            @Schema(description = "For `recaptcha-v3`, the lowest score accepted, 0.0 to 1.0.")
            double scoreThreshold) {
    }

    /** What the abuse floor shows. */
    public record Blocks(
            @Schema(description = "The busiest addresses at the rate limiter, at most 50.") List<Offender> offenders,
            @Schema(description = "The blocks in force: indefinite ones first, then the latest to end. At most "
                    + "`limit` of them; `next` leads to the rest.") List<Block> blocks,
            @JsonInclude(JsonInclude.Include.NON_NULL)
            @Schema(description = "The cursor for the next page of `blocks`; absent on the last page.") String next,
            @Schema(description = "How many manual blocks are in force, on every page together.") int manualTotal,
            @Schema(description = "How many automatic blocks are in force, on every page together.")
            int automaticTotal,
            @Schema(description = "Blocks that ended recently, so a short automatic block still leaves a trace.")
            List<EndedBlock> ended) {
    }

    /** One rate-limit offender. */
    public record Offender(
            @Schema(description = "The client: an IPv4 address, or the /64 network of an IPv6 one.") String ip,
            @Schema(description = "Its requests counted.") long requests,
            @Schema(description = "How many were turned away with 429.") long throttled,
            @Schema(description = "Whether it is blocked now.") boolean blocked) {
    }

    /** One block in force. */
    public record Block(
            @Schema(description = "The address or range, in its canonical form (`2001:db8::1`, host bits cleared). "
                    + "An automatic block of an IPv6 client is its /64 network.") String ip,
            @Schema(description = "Why.") String reason,
            @Schema(description = "`true` for an operator's block (kept across restarts); `false` for an automatic "
                    + "one.") boolean manual,
            @Schema(description = "When it ends; `null` until unblocked.", nullable = true) Instant until,
            @Schema(description = "`true` when a manual block could not be written to the stored file yet: it applies "
                    + "on the node that took it, the other nodes do not know it, and a restart would lift it. The "
                    + "server tries again every few seconds; its log says what is wrong.") boolean unsaved) {
    }

    /** A block that is no longer in force. */
    public record EndedBlock(
            @Schema(description = "The address or range.") String ip,
            @Schema(description = "Why it was blocked.") String reason,
            @Schema(description = "Whether it was an operator's block.") boolean manual,
            @Schema(description = "When it ended.") Instant endedAt) {
    }

    /**
     * @param ip      the block's address or range
     * @param removed whether a block was in force for it
     * @param applied {@code false} for a dry run
     * @param unsaved whether the removal is not in the stored file yet
     */
    public record Unblocked(
            @Schema(description = "The address or range of the block, in its canonical form. For an IPv6 address "
                    + "without a block of its own it is its /64 network, when that is blocked automatically.")
            String ip,
            @Schema(description = "Whether a block was in force for exactly it (and, applied, is now removed).")
            boolean removed,
            @Schema(description = "`false` for a dry run.") boolean applied,
            @Schema(description = "`true` when the removal of a manual block could not be written to the stored file "
                    + "yet: the block is lifted on the node that took the call, stays on the others, and would come "
                    + "back at a restart. The server tries again every few seconds; its log says what is wrong.")
            boolean unsaved) {
    }
}
