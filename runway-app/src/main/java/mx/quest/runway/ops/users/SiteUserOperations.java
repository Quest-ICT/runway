package mx.quest.runway.ops.users;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.security.Roles;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.security.UsernameTakenException;
import mx.quest.runway.spi.model.Realm;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * A site's users: the people who sign in to one site's console, below its
 * superadmins. Shared by the site console's Users screen and the admin API; every operation acts on the caller's own
 * site only ({@link OperationGuard#requireSite}).
 *
 * <p><b>Who may.</b> Reading needs {@code MANAGE_USERS} or {@code DELETE_USERS}; creating, editing, suspending,
 * resuming and resetting a password need {@code MANAGE_USERS}; deleting needs {@code DELETE_USERS}. A token that
 * creates a user, resets a password or changes a recovery address also needs {@code SET_SITE_CREDENTIALS}: each
 * hands someone a working sign-in that outlives the token (a recovery address receives password-reset links). A person needs no extra key for them, as before: the console already lets a
 * {@code MANAGE_USERS} holder do both, within the bound below.
 *
 * <p><b>Bounded authority.</b> Every action on an existing user, every access tier and every custom role handed out
 * passes {@link SiteUserAuthorityRules}: nobody reaches or makes an account more powerful than themselves. Custom
 * roles at creation are for the site's administrators only. Nobody changes their own tier or suspends themselves (for
 * a token: its issuer), and a token cannot reset its own issuer's password, which would hand the program the
 * issuer's console.
 *
 * <p>Every applied change is written to the site's audit log with the console's action names ({@code user.created},
 * {@code user.updated}, {@code user.suspended}, {@code user.resumed}, {@code user.password-reset},
 * {@code user.deleted}); a token's lines carry its name, issuer and address.
 */
@Service
public class SiteUserOperations {

    private static final Set<String> TIERS = Set.of(Roles.ADMIN, Roles.OPERATOR);

    private final OperationGuard guard;
    private final SiteUserAuthorityRules rules;
    private final SiteUserStore users;
    private final TenantMasterStore masters;
    private final RoleStore roles;
    private final AuthorizationAdminService admin;
    private final PasswordEncoder passwords;
    private final SiteLogService siteLog;
    private final SecondFactors secondFactors;
    private final ProviderLinks providerLinks;

    public SiteUserOperations(OperationGuard guard, SiteUserAuthorityRules rules, SiteUserStore users,
                              TenantMasterStore masters, RoleStore roles, AuthorizationAdminService admin,
                              PasswordEncoder passwords, SiteLogService siteLog, SecondFactors secondFactors, ProviderLinks providerLinks) {
        this.secondFactors = secondFactors;
        this.providerLinks = providerLinks;
        this.guard = guard;
        this.rules = rules;
        this.users = users;
        this.masters = masters;
        this.roles = roles;
        this.admin = admin;
        this.passwords = passwords;
        this.siteLog = siteLog;
    }

    /**
     * A site user as the API shows it. Never the password hash.
     *
     * @param id          the stable principal id
     * @param username    the login name
     * @param displayName the name shown in the console
     * @param email       the recovery address, or empty
     * @param enabled     may sign in
     * @param tier        the access tier: {@code ADMIN} or {@code OPERATOR}
     * @param manageable  whether the caller may act on this user (the bounded-authority rule)
     */
    public record SiteUserView(
            @Schema(description = "The stable principal id.") String id,
            @Schema(description = "The login name.") String username,
            @Schema(description = "The name shown in the console.") String displayName,
            @Schema(description = "The recovery address, or empty.") String email,
            @Schema(description = "May sign in.") boolean enabled,
            @Schema(description = "The access tier: `ADMIN` or `OPERATOR`.") String tier,
            @Schema(description = "Whether the caller may act on this user (the bounded-authority rule).")
                    boolean manageable,
            @Schema(description = "Whether the account has two-factor sign-in; `null` when that cannot be read.",
                    nullable = true) Boolean twoFactor,
            @Schema(description = "Whether the account is linked to a sign-in provider (single sign-on); `null` when that "
                    + "cannot be read.", nullable = true) Boolean providerLinked) {
    }

    /**
     * What the caller may do on the users list, so a client offers only what would be allowed.
     *
     * @param users     the site's users, by username
     * @param canManage holds {@code MANAGE_USERS}
     * @param canDelete holds {@code DELETE_USERS}
     * @param siteAdmin may choose the {@code ADMIN} tier for others and layer custom roles
     * @param customRoles the site's custom roles a creator may layer on (empty unless {@code siteAdmin})
     */
    public record UserList(List<SiteUserView> users, boolean canManage, boolean canDelete, boolean siteAdmin,
                           List<String> customRoles) {
    }

    /** The site's users and what the caller may do with them. Needs {@code MANAGE_USERS} or {@code DELETE_USERS}. */
    public UserList list(Caller caller, String siteId) {
        requireReader(caller, siteId);
        boolean siteAdmin = rules.isSiteAdmin(caller, siteId);
        List<SiteUserView> views = users.list(siteId).stream().sorted(Comparator.comparing(User::username))
                .map(user -> view(caller, siteId, user)).toList();
        return new UserList(views, guard.may(caller, Permissions.MANAGE_USERS, siteId),
                guard.may(caller, Permissions.DELETE_USERS, siteId), siteAdmin,
                siteAdmin ? roles.siteRoleList(siteId).stream().map(Role::name).toList() : List.of());
    }

    /** One user of the site. Needs {@code MANAGE_USERS} or {@code DELETE_USERS}. */
    public SiteUserView get(Caller caller, String siteId, String id) {
        requireReader(caller, siteId);
        return view(caller, siteId, existing(siteId, id));
    }

    /**
     * A new user to create.
     *
     * @param username    the login name; must be free on the site, among its users and its superadmins
     * @param password    the first password, chosen by the caller; never returned
     * @param tier        {@code OPERATOR} or {@code ADMIN}
     * @param customRoles the site's custom roles to layer on; administrators only
     * @param displayName the name shown in the console; blank means the username
     * @param email       the recovery address, or blank
     */
    public record NewSiteUser(String username, String password, String tier, List<String> customRoles,
                              String displayName, String email) {
        @Override
        public String toString() {
            return "NewSiteUser[username=" + username + ", password=***, tier=" + tier + ", customRoles=" + customRoles + "]";
        }
    }

    /**
     * The created user, and the custom roles it got.
     *
     * @param user  the user
     * @param roles the custom roles assigned
     */
    @Schema(name = "SiteUserCreated")
    public record Created(
            @Schema(description = "The created user.") SiteUserView user,
            @Schema(description = "The custom roles assigned.") List<String> roles) {
    }

    /**
     * Creates a user of the site. Needs {@code MANAGE_USERS} (and {@code SET_SITE_CREDENTIALS} for a token); the tier
     * and custom roles are bounded as the class says. A dry run checks everything, the free username included, and
     * stores nothing. If a custom role cannot be assigned the user is removed again, so a create never half-succeeds.
     */
    public Created create(Caller caller, String siteId, NewSiteUser input, Mode mode) {
        requireWriter(caller, siteId, Permissions.MANAGE_USERS, true);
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
        if (!admin.mayGrantRole(caller.actingPerson(), tier, siteId) || !rules.coversRole(caller, siteId, tier)) {
            throw tierNotAllowed(tier);
        }
        boolean siteAdmin = rules.isSiteAdmin(caller, siteId);
        Set<String> custom = new HashSet<>(roles.siteRoleList(siteId).stream().map(Role::name).toList());
        List<String> requested = new ArrayList<>();
        for (String role : input.customRoles() == null ? List.<String>of() : input.customRoles()) {
            if (role == null || role.isBlank() || requested.contains(role)) {
                continue;
            }
            if (!siteAdmin) {
                throw new OperationException(Kind.FORBIDDEN, "user.roles-admin-only", "Only the site's administrators "
                        + "can assign custom roles.", "roles", Map.of())
                        .withConsoleMessage("op.users.error.rolesAdminOnly");
            }
            if (!custom.contains(role)) {
                throw new OperationException(Kind.UNPROCESSABLE, "role.not-found", "There is no custom role '" + role
                        + "' on this site.", "roles", Map.of());
            }
            if (!rules.coversRole(caller, siteId, role)) {
                throw new OperationException(Kind.FORBIDDEN, "role.beyond-authority", "The role '" + role + "' "
                        + "carries a permission this token does not hold.", "roles", Map.of());
            }
            requested.add(role);
        }
        String shown = input.displayName() == null || input.displayName().isBlank() ? name : input.displayName().trim();
        String mail = profileChecked(() -> ConsoleUserService.recoveryEmail(input.email()));
        User draft = new User(UUID.randomUUID().toString(), name, "", shown, mail, true, false, Realm.TENANT,
                Set.of(tier), List.of());
        profileChecked(() -> ConsoleUserService.withProfile(draft, shown, mail));
        if (!mode.applies()) {
            if (nameTaken(siteId, name)) {
                throw taken(name);
            }
            return new Created(view(caller, siteId, draft), List.copyOf(requested));
        }
        User created = new User(draft.principalId(), name, passwords.encode(input.password()), shown, mail, true,
                false, Realm.TENANT, Set.of(tier), List.of());
        try {
            users.save(siteId, created);
        } catch (UsernameTakenException e) {
            throw taken(e.username());
        }
        List<String> assigned = new ArrayList<>();
        for (String role : requested) {
            try {
                admin.assignRole(caller.actingPerson(), siteId, created.principalId(), role);
                assigned.add(role);
            } catch (RuntimeException failed) {
                for (String done : assigned) {
                    try {
                        admin.revokeRole(caller.actingPerson(), siteId, created.principalId(), done);
                    } catch (RuntimeException ignored) {
                        // best effort; deleting the user below removes the principal regardless
                    }
                }
                users.delete(siteId, created.principalId());
                throw new OperationException(Kind.CONFLICT, "role.assign-failed", "Could not assign the role '" + role
                        + "': " + failed.getMessage(), "roles", Map.of());
            }
        }
        siteLog.auditNow(siteId, caller.auditActor(), "user.created", caller.withAuditDetail(name + " (" + tier + ")"
                + (assigned.isEmpty() ? "" : " roles=" + String.join(",", assigned))));
        return new Created(view(caller, siteId, created), List.copyOf(assigned));
    }

    /**
     * Changes a user's display name, recovery address and access tier; an unset field keeps. Needs
     * {@code MANAGE_USERS}; the user must be within the caller's reach, nobody changes their own tier, and a tier
     * change needs the right to grant both the old and the new tier.
     */
    public SiteUserView edit(Caller caller, String siteId, String id, Patch<String> displayName, Patch<String> email,
                             Patch<String> tier, Mode mode) {
        requireWriter(caller, siteId, Permissions.MANAGE_USERS, false);
        User updated = change(siteId, id, mode, target -> edited(caller, siteId, target, displayName, email, tier));
        if (mode.applies()) {
            siteLog.auditNow(siteId, caller.auditActor(), "user.updated", caller.withAuditDetail(updated.username()
                    + " (" + String.join(",", new TreeSet<>(updated.roles())) + ")"));
        }
        return view(caller, siteId, updated);
    }

    /** {@code target}, the record as stored now, with the changes of an edit; every rule is checked on it. */
    private User edited(Caller caller, String siteId, User target, Patch<String> displayName, Patch<String> email,
                        Patch<String> tier) {
        requireEditable(caller, siteId, target);
        User updated = profileChecked(() -> ConsoleUserService.withProfile(target,
                displayName.set() ? displayName.value() : target.displayName(),
                email.set() ? email.value() : target.recoveryEmail()));
        if (caller instanceof Caller.Token && !updated.recoveryEmail().equals(target.recoveryEmail())) {
            // The recovery address receives "Forgot your password?" links: changing it hands out a sign-in.
            guard.requireAny(caller, Permissions.SET_SITE_CREDENTIALS);
            if (caller.actingPerson().principalId().equals(target.principalId())) {
                throw new OperationException(Kind.FORBIDDEN, "user.issuer-password", "A token cannot change the "
                        + "recovery address of the person who issued it; they change it on their Account screen.",
                        "email", Map.of());
            }
        }
        String newTier = tier.set() && tier.value() != null && !tier.value().isBlank() ? tier.value().trim() : null;
        return newTier != null && !target.hasRole(newTier) ? withTier(caller, siteId, updated, newTier) : updated;
    }

    /**
     * Suspends ({@code enabled=false}) or resumes a user. Needs {@code MANAGE_USERS}, within reach; nobody suspends
     * themselves. A suspended user's open sessions end on their next request; the password is kept.
     */
    public SiteUserView setEnabled(Caller caller, String siteId, String id, boolean enabled, Mode mode) {
        requireWriter(caller, siteId, Permissions.MANAGE_USERS, false);
        User updated = change(siteId, id, mode, target -> {
            requireEditable(caller, siteId, target);
            if (!enabled && caller.actingPerson().principalId().equals(target.principalId())) {
                throw refused("selfSuspend", "you cannot suspend your own account", Kind.CONFLICT);
            }
            return target.withEnabled(enabled);
        });
        if (mode.applies()) {
            siteLog.auditNow(siteId, caller.auditActor(), enabled ? "user.resumed" : "user.suspended",
                    caller.withAuditDetail(updated.username()));
        }
        return view(caller, siteId, updated);
    }

    /**
     * Sets a user's password to one the caller chooses; nothing is generated or returned. Needs {@code MANAGE_USERS}
     * (and {@code SET_SITE_CREDENTIALS} for a token), within reach. Every open session of that user ends on its next
     * request. A token cannot set its own issuer's password.
     */
    public SiteUserView resetPassword(Caller caller, String siteId, String id, String password, Mode mode) {
        requireWriter(caller, siteId, Permissions.MANAGE_USERS, true);
        requirePasswordSettable(caller, siteId, existing(siteId, id), password);
        // Hashed before the change, which holds the store's lock: the hash takes long on purpose.
        String hash = mode.applies() ? passwords.encode(password) : "";
        User updated = change(siteId, id, mode, target -> {
            requirePasswordSettable(caller, siteId, target, password);
            return target.withPasswordHash(hash);
        });
        if (mode.applies()) {
            siteLog.auditNow(siteId, caller.auditActor(), "user.password-reset",
                    caller.withAuditDetail(updated.username()));
        }
        return view(caller, siteId, updated);
    }

    private void requirePasswordSettable(Caller caller, String siteId, User target, String password) {
        rules.requireMayActOn(caller, siteId, target);
        if (password == null || password.isBlank()) {
            throw new OperationException(Kind.INVALID, "user.invalid-password", "Send the new password.", "password",
                    Map.of());
        }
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
    public SiteUserView removeProviderLinks(Caller caller, String siteId, String id, Mode mode) {
        requireWriter(caller, siteId, Permissions.MANAGE_USERS, true);
        User target = existing(siteId, id);
        rules.requireMayActOn(caller, siteId, target);
        providerLinks.requireSomeoneElse(caller, target);
        AccountRef account = AccountRef.siteUser(siteId, target.principalId());
        providerLinks.requireLinked(account, Realm.TENANT);
        if (mode.applies()) {
            providerLinks.remove(account, Realm.TENANT);
            siteLog.auditNow(siteId, caller.auditActor(), "user.provider-links-removed",
                    caller.withAuditDetail(target.username()));
        }
        return view(caller, siteId, target);
    }

    /**
     * Removes a site user's second factor, for someone who lost their phone and their recovery codes
     * ({@link AppUserOperations#removeTwoFactor}). A token also needs {@code SET_SITE_CREDENTIALS}. Never the caller's own.
     */
    public SiteUserView removeTwoFactor(Caller caller, String siteId, String id, Mode mode) {
        requireWriter(caller, siteId, Permissions.MANAGE_USERS, true);
        User target = existing(siteId, id);
        rules.requireMayActOn(caller, siteId, target);
        secondFactors.requireSomeoneElse(caller, target);
        AccountRef account = AccountRef.siteUser(siteId, target.principalId());
        secondFactors.requireActive(account);
        if (mode.applies()) {
            secondFactors.remove(account, target);
            siteLog.auditNow(siteId, caller.auditActor(), "user.two-factor-removed",
                    caller.withAuditDetail(target.username()));
        }
        return view(caller, siteId, target);
    }

    /** Deletes a user. Needs {@code DELETE_USERS}, within reach. Not reversible except by restoring a backup. */
    public SiteUserView delete(Caller caller, String siteId, String id, Mode mode) {
        requireWriter(caller, siteId, Permissions.DELETE_USERS, false);
        User target = existing(siteId, id);
        rules.requireMayActOn(caller, siteId, target);
        SiteUserView gone = view(caller, siteId, target); // before its second factor and its links go too
        if (mode.applies() && users.delete(siteId, target.principalId(),
                stored -> rules.requireMayActOn(caller, siteId, stored))) {
            secondFactors.forget(AccountRef.siteUser(siteId, target.principalId()));
            providerLinks.forget(AccountRef.siteUser(siteId, target.principalId()), Realm.TENANT);
            siteLog.auditNow(siteId, caller.auditActor(), "user.deleted", caller.withAuditDetail(target.username()));
        }
        return gone;
    }

    /**
     * The stored record for a console adapter that must act after the change (the console re-binds its own session
     * when a person resets their own password). Checks nothing; call it only after the operation succeeded.
     */
    public java.util.Optional<User> record(String siteId, String id) {
        return users.findByPrincipalId(siteId, id == null ? "" : id);
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private void requireReader(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.MANAGE_USERS, Permissions.DELETE_USERS);
    }

    private void requireWriter(Caller caller, String siteId, mx.quest.runway.authz.Permission verb,
                               boolean setsCredentials) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, verb);
        if (setsCredentials && caller instanceof Caller.Token) {
            guard.requireAny(caller, Permissions.SET_SITE_CREDENTIALS);
        }
    }

    private User existing(String siteId, String id) {
        return users.findByPrincipalId(siteId, id == null ? "" : id).orElseThrow(() -> notFound(id));
    }

    private static OperationException notFound(String id) {
        return new OperationException(Kind.NOT_FOUND, "user.not-found", "There is no user with the id '" + id
                + "' on this site.").withConsoleMessage("op.users.error.noSuchUser");
    }

    /**
     * Applies {@code change} to the user as stored at that moment ({@link SiteUserStore#update}), so a suspension or a
     * deletion made since the call began stands; a dry run applies it to the stored record and keeps nothing.
     */
    private User change(String siteId, String id, Mode mode, UnaryOperator<User> change) {
        return mode.applies() ? users.update(siteId, id == null ? "" : id, change).orElseThrow(() -> notFound(id))
                : change.apply(existing(siteId, id));
    }

    /** Refuses a user the caller may not reach, or that this store may not edit (never a superadmin record). */
    private void requireEditable(Caller caller, String siteId, User target) {
        rules.requireMayActOn(caller, siteId, target);
        if (target.master() || target.hasRole(Roles.SUPERADMIN) || target.realm() != Realm.TENANT) {
            throw refused("protected", "this account cannot be edited here", Kind.CONFLICT);
        }
    }

    private User withTier(Caller caller, String siteId, User user, String newTier) {
        if (!TIERS.contains(newTier)) {
            throw invalidTier(newTier);
        }
        if (caller.actingPerson().principalId().equals(user.principalId())) {
            throw refused("selfTier", "you cannot change your own access tier", Kind.CONFLICT);
        }
        Set<String> held = new LinkedHashSet<>(user.roles());
        for (String old : TIERS) {
            if (held.contains(old) && (!admin.mayGrantRole(caller.actingPerson(), old, siteId)
                    || !rules.coversRole(caller, siteId, old))) {
                throw tierNotAllowed(old);
            }
        }
        if (!admin.mayGrantRole(caller.actingPerson(), newTier, siteId) || !rules.coversRole(caller, siteId, newTier)) {
            throw tierNotAllowed(newTier);
        }
        held.removeAll(TIERS);
        held.add(newTier);
        return user.withRoles(held);
    }

    private SiteUserView view(Caller caller, String siteId, User user) {
        String tier = user.roles().stream().filter(TIERS::contains).findFirst().orElse("");
        return new SiteUserView(user.principalId(), user.username(), user.displayName(), user.recoveryEmail(),
                user.enabled(), tier, rules.mayActOn(caller, siteId, user),
                secondFactors.active(AccountRef.siteUser(siteId, user.principalId())),
                providerLinks.linked(AccountRef.siteUser(siteId, user.principalId()), Realm.TENANT));
    }

    /** Whether {@code name} is held, case-insensitively, by a user of the site or a superadmin assigned to it. */
    private boolean nameTaken(String siteId, String name) {
        return users.list(siteId).stream().anyMatch(user -> user.username().equalsIgnoreCase(name))
                || masters.list().stream().anyMatch(master -> master.assignedTo(siteId)
                && master.username().equalsIgnoreCase(name));
    }

    private static OperationException taken(String username) {
        return new OperationException(Kind.CONFLICT, "user.username-taken", "The username '" + username + "' is "
                + "already in use on this site. Choose another.", "username", Map.of())
                .withConsoleMessage("op.users.error.usernameTaken", username);
    }

    private static OperationException invalidTier(String tier) {
        return new OperationException(Kind.INVALID, "user.invalid-tier", "'" + tier + "' is not an access tier; send "
                + "OPERATOR or ADMIN.", "tier", Map.of()).withConsoleMessage("op.users.error.invalidTier");
    }

    private static OperationException tierNotAllowed(String tier) {
        return new OperationException(Kind.FORBIDDEN, "user.tier-not-allowed", "You may not grant or remove the '"
                + tier + "' tier.", "tier", Map.of()).withConsoleMessage("op.users.error.tierNotAllowed");
    }

    private static OperationException refused(String code, String message, Kind kind) {
        return new OperationException(kind, "user." + kebab(code), message)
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
}
