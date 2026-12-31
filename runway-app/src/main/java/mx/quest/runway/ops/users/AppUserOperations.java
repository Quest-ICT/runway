package mx.quest.runway.ops.users;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import mx.quest.runway.authz.AuthorizationAdminService;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.authz.Role;
import mx.quest.runway.authz.RoleStore;
import mx.quest.runway.console.ConsoleUserService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.User;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.security.UsernameTakenException;
import mx.quest.runway.spi.model.Realm;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * The platform's users: the operators who sign in to the application console. Shared by the console's App users
 * screen and the admin API; each operation checks its caller itself.
 *
 * <p><b>Who may.</b> Everything here needs {@code MANAGE_APP_USERS}: for a person the application master or a
 * wildcard administrator, as on the console; for a token the capability, which only such an issuer can put on it.
 * A token that creates a user, sets a password or changes a recovery address also needs {@code SET_CREDENTIALS}: each
 * hands someone a working sign-in that outlives the token.
 *
 * <p><b>Bounded authority</b> ({@link PlatformUserAuthorityRules}): a token reaches only users who hold nothing it
 * does not hold, never the pinned superadmin, and hands out a tier or role only when it holds every key it carries.
 * The pinned superadmin is never deleted, suspended or re-tiered; nobody changes their own tier or suspends
 * themselves (for a token: its issuer); a token cannot set its issuer's password or recovery address, which would
 * hand the program the issuer's console. A second superadmin is never created: the tiers are {@code SYSTEMADMIN} and
 * {@code SYSTEMOPERATOR}.
 *
 * <p>Every applied change is written to the platform activity log with the console's action names
 * ({@code appuser.created}, {@code appuser.updated}, {@code appuser.suspended}, {@code appuser.resumed},
 * {@code appuser.password-reset}, {@code appuser.deleted}).
 */
@Service
public class AppUserOperations {

    private static final Logger log = LoggerFactory.getLogger(AppUserOperations.class);

    /** The platform access tiers a user can be given. */
    public static final List<String> TIERS = List.of(Roles.SYSTEM_ADMIN, Roles.SYSTEM_OPERATOR);

    private final OperationGuard guard;
    private final PlatformUserAuthorityRules rules;
    private final AppUserStore users;
    private final RoleStore roles;
    private final AuthorizationAdminService admin;
    private final PasswordEncoder passwords;
    private final AppActivityLog activity;
    private final SecondFactors secondFactors;
    private final ProviderLinks providerLinks;

    public AppUserOperations(OperationGuard guard, PlatformUserAuthorityRules rules, AppUserStore users,
                             RoleStore roles, AuthorizationAdminService admin, PasswordEncoder passwords,
                             AppActivityLog activity, SecondFactors secondFactors, ProviderLinks providerLinks) {
        this.secondFactors = secondFactors;
        this.providerLinks = providerLinks;
        this.guard = guard;
        this.rules = rules;
        this.users = users;
        this.roles = roles;
        this.admin = admin;
        this.passwords = passwords;
        this.activity = activity;
    }

    /** A platform user as the API shows it. Never the password hash. */
    public record AppUserView(
            @Schema(description = "The stable principal id.") String id,
            @Schema(description = "The login name.") String username,
            @Schema(description = "The name shown in the console.") String displayName,
            @Schema(description = "The recovery address, or empty.") String email,
            @Schema(description = "May sign in.") boolean enabled,
            @Schema(description = "The access tier: `SYSTEMSUPERADMIN` (the pinned superadmin only), `SYSTEMADMIN` or "
                    + "`SYSTEMOPERATOR`.") String tier,
            @Schema(description = "Whether this is the pinned application superadmin, which can be neither deleted, "
                    + "suspended nor re-tiered.") boolean pinned,
            @Schema(description = "Whether the caller may act on this user (the bounded-authority rule).")
            boolean manageable,
            @Schema(description = "Whether the account has two-factor sign-in; `null` when that cannot be read.",
                    nullable = true) Boolean twoFactor,
            @Schema(description = "Whether the account is linked to a sign-in provider (single sign-on); `null` when that "
                    + "cannot be read.", nullable = true) Boolean providerLinked) {

    }

    /** Every platform user, by username. */
    public List<AppUserView> list(Caller caller) {
        require(caller);
        return users.list().stream().sorted(Comparator.comparing(User::username)).map(user -> view(caller, user))
                .toList();
    }

    /** One platform user. */
    public AppUserView get(Caller caller, String id) {
        require(caller);
        return view(caller, existing(id));
    }

    /**
     * A new platform user.
     *
     * @param username    the login name; must be free among the platform's users
     * @param password    the first password, chosen by the caller; never returned
     * @param tier        {@code SYSTEMOPERATOR} or {@code SYSTEMADMIN}
     * @param customRoles platform custom roles to layer on
     * @param displayName the name shown in the console; blank means the username
     * @param email       the recovery address, or blank
     */
    public record NewAppUser(String username, String password, String tier, List<String> customRoles,
                             String displayName, String email) {
        @Override
        public String toString() {
            return "NewAppUser[username=" + username + ", password=***, tier=" + tier + ", customRoles=" + customRoles + "]";
        }
    }

    /**
     * @param user  the created user
     * @param roles the custom roles assigned
     */
    @Schema(name = "AppUserCreated")
    public record Created(
            @Schema(description = "The created user.") AppUserView user,
            @Schema(description = "The custom roles assigned.") List<String> roles) {
    }

    /**
     * Creates a platform user. Needs {@code MANAGE_APP_USERS} (and {@code SET_CREDENTIALS} for a token). A dry run
     * checks everything, the free username included, and stores nothing. If a custom role cannot be assigned the user
     * is removed again, so a create never half-succeeds.
     */
    public Created create(Caller caller, NewAppUser input, Mode mode) {
        requireWriter(caller, true);
        String name = input.username() == null ? "" : input.username().trim();
        if (name.isEmpty()) {
            throw new OperationException(Kind.INVALID, "user.invalid-username", "A user needs a username.",
                    "username", Map.of());
        }
        if (User.reservedUsername(name)) {
            throw new OperationException(Kind.INVALID, "user.invalid-username", "A username cannot start with `api:`, "
                    + "nor be `system` or `cli`: the audit log writes API tokens and the server itself that way.", "username", Map.of())
                    .withConsoleMessage("op.users.error.reservedName");
        }
        if (input.password() == null || input.password().isBlank()) {
            throw new OperationException(Kind.INVALID, "user.invalid-password", "A user needs a password.",
                    "password", Map.of());
        }
        String tier = input.tier() == null ? "" : input.tier().trim();
        if (!TIERS.contains(tier)) {
            throw invalidTier(tier);
        }
        if (!admin.mayGrantRole(caller.actingPerson(), tier, null) || !rules.coversRole(caller, tier)) {
            throw tierNotAllowed(tier);
        }
        Set<String> custom = new LinkedHashSet<>(roles.appRoleList().stream().map(Role::name).toList());
        List<String> requested = new ArrayList<>();
        for (String role : input.customRoles() == null ? List.<String>of() : input.customRoles()) {
            if (role == null || role.isBlank() || requested.contains(role)) {
                continue;
            }
            if (!custom.contains(role)) {
                throw new OperationException(Kind.UNPROCESSABLE, "role.not-found", "There is no platform custom role '"
                        + role + "'.", "roles", Map.of());
            }
            rules.requireCovers(caller, role, "roles");
            requested.add(role);
        }
        String shown = input.displayName() == null || input.displayName().isBlank() ? name
                : input.displayName().trim();
        String mail = profileChecked(() -> ConsoleUserService.recoveryEmail(input.email()));
        User draft = new User(UUID.randomUUID().toString(), name, "", shown, mail, true, false, Realm.APPLICATION,
                Set.of(tier), List.of());
        profileChecked(() -> ConsoleUserService.withProfile(draft, shown, mail));
        if (!mode.applies()) {
            if (users.findByUsername(name).isPresent()) {
                throw taken(name);
            }
            return new Created(view(caller, draft), List.copyOf(requested));
        }
        User created = new User(draft.principalId(), name, passwords.encode(input.password()), shown, mail, true,
                false, Realm.APPLICATION, Set.of(tier), List.of());
        try {
            users.save(created);
        } catch (UsernameTakenException e) {
            throw taken(e.username());
        } catch (UncheckedIOException failed) {
            throw notStored(failed);
        }
        List<String> assigned = new ArrayList<>();
        for (String role : requested) {
            try {
                admin.assignRole(caller.actingPerson(), null, created.principalId(), role);
                assigned.add(role);
            } catch (RuntimeException failed) {
                for (String done : assigned) {
                    try {
                        admin.revokeRole(caller.actingPerson(), null, created.principalId(), done);
                    } catch (RuntimeException ignored) {
                        // best effort; deleting the user below removes the principal regardless
                    }
                }
                users.delete(created.principalId());
                throw new OperationException(Kind.CONFLICT, "role.assign-failed", "Could not assign the role '" + role
                        + "': " + failed.getMessage(), "roles", Map.of());
            }
        }
        activity.record(caller.auditActor(), "appuser.created", caller.withAuditDetail(name + " (" + tier + ")"
                + (assigned.isEmpty() ? "" : " roles=" + String.join(",", assigned))));
        return new Created(view(caller, created), List.copyOf(assigned));
    }

    /**
     * Changes a user's display name, recovery address and access tier; an unset field keeps. The pinned superadmin
     * keeps its tier, nobody changes their own, and a tier change needs the right to grant both the old and the new
     * tier. A token that changes a recovery address also needs {@code SET_CREDENTIALS}, and never its issuer's. The
     * pinned superadmin's recovery address is changed by that account only: it receives the links that reset the
     * password of the platform's top account.
     */
    public AppUserView edit(Caller caller, String id, Patch<String> displayName, Patch<String> email,
                            Patch<String> tier, Mode mode) {
        requireWriter(caller, false);
        User updated = change(id, mode, target -> edited(caller, target, displayName, email, tier));
        if (mode.applies()) {
            activity.record(caller.auditActor(), "appuser.updated", caller.withAuditDetail(updated.username()
                    + " (" + String.join(",", new TreeSet<>(updated.roles())) + ")"));
        }
        return view(caller, updated);
    }

    /** {@code target}, the record as stored now, with the changes of an edit; every rule is checked on it. */
    private User edited(Caller caller, User target, Patch<String> displayName, Patch<String> email,
                        Patch<String> tier) {
        rules.requireMayActOn(caller, target);
        User updated = profileChecked(() -> ConsoleUserService.withProfile(target,
                displayName.set() ? displayName.value() : target.displayName(),
                email.set() ? email.value() : target.recoveryEmail()));
        if (!updated.recoveryEmail().equals(target.recoveryEmail())) {
            requireNotPinned(target);
        }
        if (caller instanceof Caller.Token && !updated.recoveryEmail().equals(target.recoveryEmail())) {
            // The recovery address receives "Forgot your password?" links: changing it hands out a sign-in.
            guard.requireAny(caller, Permissions.SET_CREDENTIALS);
            if (caller.actingPerson().principalId().equals(target.principalId())) {
                throw new OperationException(Kind.FORBIDDEN, "user.issuer-password", "A token cannot change the "
                        + "recovery address of the person who issued it; they change it on their Account screen.",
                        "email", Map.of());
            }
        }
        String newTier = tier.set() && tier.value() != null && !tier.value().isBlank() ? tier.value().trim() : null;
        if (newTier != null && !target.hasRole(newTier)) {
            if (rules.isPinned(target.principalId())) {
                throw refused("pinnedTier", "the application superadmin's tier cannot be changed", Kind.CONFLICT);
            }
            updated = withTier(caller, updated, newTier);
        }
        return updated;
    }

    /**
     * Suspends ({@code enabled=false}) or resumes a user. Never the pinned superadmin, and nobody suspends themselves.
     * A suspended user's open sessions end on their next request; the password is kept.
     */
    public AppUserView setEnabled(Caller caller, String id, boolean enabled, Mode mode) {
        requireWriter(caller, false);
        User updated = change(id, mode, target -> {
            rules.requireMayActOn(caller, target);
            if (!enabled && rules.isPinned(target.principalId())) {
                throw refused("pinnedSuspend", "the application superadmin cannot be suspended", Kind.CONFLICT);
            }
            if (!enabled && caller.actingPerson().principalId().equals(target.principalId())) {
                throw refused("selfSuspend", "you cannot suspend your own account", Kind.CONFLICT);
            }
            return target.withEnabled(enabled);
        });
        if (mode.applies()) {
            activity.record(caller.auditActor(), enabled ? "appuser.resumed" : "appuser.suspended",
                    caller.withAuditDetail(updated.username()));
        }
        return view(caller, updated);
    }

    /**
     * Sets a user's password to one the caller chooses; nothing is generated or returned. Needs
     * {@code SET_CREDENTIALS} as well for a token, which never sets its issuer's. The pinned superadmin's password
     * is set by that account only (a lost one: {@code --reset-superadmin-password} on the server). Every open session
     * of that user ends on its next request.
     */
    public AppUserView resetPassword(Caller caller, String id, String password, Mode mode) {
        requireWriter(caller, true);
        requirePasswordSettable(caller, reachable(caller, id), password);
        // Hashed before the change, which holds the store's lock: the hash takes long on purpose.
        String hash = mode.applies() ? passwords.encode(password) : "";
        User updated = change(id, mode, target -> {
            rules.requireMayActOn(caller, target);
            requirePasswordSettable(caller, target, password);
            return target.withPasswordHash(hash);
        });
        if (mode.applies()) {
            activity.record(caller.auditActor(), "appuser.password-reset", caller.withAuditDetail(updated.username()));
        }
        return view(caller, updated);
    }

    private void requirePasswordSettable(Caller caller, User target, String password) {
        if (password == null || password.isBlank()) {
            throw new OperationException(Kind.INVALID, "user.invalid-password", "Send the new password.", "password",
                    Map.of());
        }
        requireNotPinned(target);
        if (caller instanceof Caller.Token && caller.actingPerson().principalId().equals(target.principalId())) {
            throw new OperationException(Kind.FORBIDDEN, "user.issuer-password", "A token cannot set the password of "
                    + "the person who issued it; they change it on their Account screen.");
        }
    }

    /**
     * Removes an account's links to sign-in providers, for someone whose account at the provider is no longer theirs. The
     * sessions made through them end on their next request. Needs what {@link #removeTwoFactor} needs. Never
     * the caller's own (for a token: its issuer's).
     */
    public AppUserView removeProviderLinks(Caller caller, String id, Mode mode) {
        requireWriter(caller, true);
        User target = reachable(caller, id);
        providerLinks.requireSomeoneElse(caller, target);
        AccountRef account = AccountRef.platform(target.principalId());
        providerLinks.requireLinked(account, Realm.APPLICATION);
        if (mode.applies()) {
            providerLinks.remove(account, Realm.APPLICATION);
            activity.record(caller.auditActor(), "appuser.provider-links-removed", caller.withAuditDetail(target.username()));
        }
        return view(caller, target);
    }

    /**
     * Removes a user's second factor, for someone who lost their phone and their recovery codes: from then on their
     * password alone is enough, or they set it up again where it is required. Their open sessions end on their next
     * request, and they are told by mail. Needs {@code SET_CREDENTIALS} as well for a token. Never the caller's own (for a
     * token: its issuer's) nor the pinned superadmin's ({@code --reset-superadmin-two-factor} on the server).
     */
    public AppUserView removeTwoFactor(Caller caller, String id, Mode mode) {
        requireWriter(caller, true);
        User target = reachable(caller, id);
        if (rules.isPinned(target.principalId())) {
            throw refused("pinnedTwoFactor", "the application superadmin's two-factor sign-in is removed only on the server, "
                    + "with --reset-superadmin-two-factor", Kind.FORBIDDEN);
        }
        secondFactors.requireSomeoneElse(caller, target);
        AccountRef account = AccountRef.platform(target.principalId());
        secondFactors.requireActive(account);
        if (mode.applies()) {
            secondFactors.remove(account, target);
            activity.record(caller.auditActor(), "appuser.two-factor-removed", caller.withAuditDetail(target.username()));
        }
        return view(caller, target);
    }

    /**
     * Deletes a user; never the pinned superadmin, and never the caller's own account (for a token: its issuer, which
     * it cannot suspend either). Not reversible except by restoring a backup of the platform.
     */
    public AppUserView delete(Caller caller, String id, Mode mode) {
        requireWriter(caller, false);
        User target = reachable(caller, id);
        if (rules.isPinned(target.principalId())) {
            throw refused("pinnedDelete", "the application superadmin cannot be deleted", Kind.CONFLICT);
        }
        if (caller.actingPerson().principalId().equals(target.principalId())) {
            throw refused("selfDelete", "you cannot delete your own account", Kind.CONFLICT);
        }
        AppUserView gone = view(caller, target); // before its second factor and its links go too
        boolean deleted;
        try {
            deleted = mode.applies() && users.delete(target.principalId(),
                    stored -> rules.requireMayActOn(caller, stored));
        } catch (UncheckedIOException failed) {
            throw notStored(failed);
        }
        if (deleted) {
            secondFactors.forget(AccountRef.platform(target.principalId()));
            providerLinks.forget(AccountRef.platform(target.principalId()), Realm.APPLICATION);
            // The id follows in brackets, so a later user re-created under the same name stays distinguishable.
            activity.record(caller.auditActor(), "appuser.deleted", caller.withAuditDetail(target.username()
                    + " (id " + target.principalId() + ")"));
        }
        return gone;
    }

    /**
     * The stored record, for a console adapter that must act after the change (the console re-binds its own session
     * when a person resets their own password). Checks nothing; call it only after the operation succeeded.
     */
    public Optional<User> record(String id) {
        return users.findByPrincipalId(id == null ? "" : id);
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private void require(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_APP_USERS);
    }

    private void requireWriter(Caller caller, boolean setsCredentials) {
        require(caller);
        if (setsCredentials && caller instanceof Caller.Token) {
            guard.requireAny(caller, Permissions.SET_CREDENTIALS);
        }
    }

    private User existing(String id) {
        return users.findByPrincipalId(id == null ? "" : id).orElseThrow(() -> notFound(id));
    }

    private static OperationException notFound(String id) {
        return new OperationException(Kind.NOT_FOUND, "user.not-found", "There is no platform user with the id '" + id
                + "'.").withConsoleMessage("op.users.error.noSuchUser");
    }

    /**
     * Applies {@code change} to the user as stored at that moment ({@link AppUserStore#update}), so a suspension or a
     * deletion made since the call began stands; a dry run applies it to the stored record and keeps nothing.
     */
    private User change(String id, Mode mode, UnaryOperator<User> change) {
        if (!mode.applies()) {
            return change.apply(existing(id));
        }
        try {
            return users.update(id == null ? "" : id, change).orElseThrow(() -> notFound(id));
        } catch (UncheckedIOException failed) {
            throw notStored(failed);
        }
    }

    /** A failed write of the user file: said as such, with its reason in the server log. */
    private static OperationException notStored(UncheckedIOException failed) {
        log.error("could not write the platform's user file", failed);
        return new OperationException(Kind.UNAVAILABLE, "user.write-failed", "The server could not write its user "
                + "file, so nothing was changed. The server log has the reason.")
                .withConsoleMessage("op.users.error.writeFailed");
    }

    private User reachable(Caller caller, String id) {
        User target = existing(id);
        rules.requireMayActOn(caller, target);
        return target;
    }

    private User withTier(Caller caller, User user, String newTier) {
        if (!TIERS.contains(newTier)) {
            throw invalidTier(newTier);
        }
        if (caller.actingPerson().principalId().equals(user.principalId())) {
            throw refused("selfTier", "you cannot change your own access tier", Kind.CONFLICT);
        }
        Set<String> held = new LinkedHashSet<>(user.roles());
        for (String old : TIERS) {
            if (held.contains(old) && (!admin.mayGrantRole(caller.actingPerson(), old, null)
                    || !rules.coversRole(caller, old))) {
                throw tierNotAllowed(old);
            }
        }
        if (!admin.mayGrantRole(caller.actingPerson(), newTier, null) || !rules.coversRole(caller, newTier)) {
            throw tierNotAllowed(newTier);
        }
        held.removeAll(TIERS);
        held.add(newTier);
        return user.withRoles(held);
    }

    private AppUserView view(Caller caller, User user) {
        String tier = user.roles().contains(Roles.SYSTEM_SUPERADMIN) ? Roles.SYSTEM_SUPERADMIN
                : user.roles().stream().filter(TIERS::contains).findFirst().orElse("");
        return new AppUserView(user.principalId(), user.username(), user.displayName(), user.recoveryEmail(),
                user.enabled(), tier, rules.isPinned(user.principalId()), rules.mayActOn(caller, user),
                secondFactors.active(AccountRef.platform(user.principalId())),
                providerLinks.linked(AccountRef.platform(user.principalId()), Realm.APPLICATION));
    }

    private static OperationException taken(String username) {
        return new OperationException(Kind.CONFLICT, "user.username-taken", "The username '" + username + "' is "
                + "already in use on the platform. Choose another.", "username", Map.of())
                .withConsoleMessage("op.users.error.usernameTaken", username);
    }

    private static OperationException invalidTier(String tier) {
        return new OperationException(Kind.INVALID, "user.invalid-tier", "'" + tier + "' is not a platform access "
                + "tier; send SYSTEMOPERATOR or SYSTEMADMIN.", "tier", Map.of())
                .withConsoleMessage("op.users.error.invalidTier");
    }

    private static OperationException tierNotAllowed(String tier) {
        return new OperationException(Kind.FORBIDDEN, "user.tier-not-allowed", "You may not grant or remove the '"
                + tier + "' tier.", "tier", Map.of()).withConsoleMessage("op.users.error.tierNotAllowed");
    }

    /**
     * Refuses a credential change (password, recovery address) of the pinned superadmin here, whoever asks: a wildcard
     * administrator could otherwise take the platform's top account over, and the account itself changes them on its
     * Account screen, which first asks for the current password (so a stolen session cannot). A recovery link and the
     * server's {@code --reset-superadmin-password} stay open to it.
     */
    private void requireNotPinned(User target) {
        if (rules.isPinned(target.principalId())) {
            throw refused("pinnedCredentials", "the application superadmin changes its password and recovery "
                    + "address on its own Account screen", Kind.FORBIDDEN);
        }
    }

    private static OperationException refused(String code, String message, Kind kind) {
        return new OperationException(kind, "user." + kebab(code), capitalized(message) + ".")
                .withConsoleMessage("op.users.error." + code);
    }

    private static <T> T profileChecked(Supplier<T> check) {
        try {
            return check.get();
        } catch (ConsoleUserService.UserEditException invalid) {
            String field = invalid.code().toLowerCase(Locale.ROOT).contains("email") ? "email" : "displayName";
            throw new OperationException(Kind.INVALID, "user." + kebab(invalid.code()), invalid.getMessage(), field,
                    Map.of()).withConsoleMessage("op.users.error." + invalid.code());
        }
    }

    private static String kebab(String camel) {
        return camel.replaceAll("([a-z])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);
    }

    private static String capitalized(String text) {
        return text == null || text.isEmpty() ? "" : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }
}
