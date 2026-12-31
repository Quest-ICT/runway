package mx.quest.runway.ops.sites;

import mx.quest.runway.ops.users.ProviderLinks;
import mx.quest.runway.spi.model.Realm;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.console.ConsoleUserService;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.TenantProvisioning;
import mx.quest.runway.security.User;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.ops.users.SecondFactors;
import mx.quest.runway.security.UsernameTakenException;
import mx.quest.runway.site.SiteStore;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Site superadmins: the people who hold every power on the sites assigned to
 * them, managed from the platform. Shared by the console's Site superadmins screen and the admin API.
 *
 * <p><b>Who may.</b> Every change needs {@code MANAGE_TENANT_MASTERS}; reading needs it or {@code VIEW_TENANCIES}.
 * Creating one (it gets a password), resetting a password, assigning one to a site and (for a token) changing a recovery address also need
 * {@code SET_CREDENTIALS}: each of them hands someone a working sign-in to a site, which outlives any token.
 * For a person both keys mean the master or a wildcard administrator, as before.
 *
 * <p><b>Rules.</b> A site never loses its last superadmin: unassigning or deleting one is refused while they are a
 * site's only one ({@code superadmin.sole}). An assignment or a password reset is also written to each affected
 * site's audit log, so the site's own people can see who gained access.
 */
@Service
public class SiteSuperadminOperations {

    private final OperationGuard guard;
    private final TenantMasterStore masters;
    private final TenantProvisioning provisioning;
    private final SiteStore sites;
    private final PasswordEncoder passwords;
    private final ConsoleUserService users;
    private final AppActivityLog activity;
    private final SiteLogService siteLog;
    private final SecondFactors secondFactors;
    private final ProviderLinks providerLinks;

    public SiteSuperadminOperations(OperationGuard guard, TenantMasterStore masters, TenantProvisioning provisioning,
                                    SiteStore sites, PasswordEncoder passwords, ConsoleUserService users,
                                    AppActivityLog activity, SiteLogService siteLog, SecondFactors secondFactors, ProviderLinks providerLinks) {
        this.secondFactors = secondFactors;
        this.providerLinks = providerLinks;
        this.guard = guard;
        this.masters = masters;
        this.provisioning = provisioning;
        this.sites = sites;
        this.passwords = passwords;
        this.users = users;
        this.activity = activity;
        this.siteLog = siteLog;
    }

    /**
     * A site superadmin.
     *
     * @param id          the stable principal id
     * @param username    the login name
     * @param displayName the name shown in the console
     * @param email       the recovery address, or empty
     * @param enabled     may sign in
     * @param sites       the sites assigned
     */
    public record SuperadminView(
            @Schema(description = "The stable principal id.") String id,
            @Schema(description = "The login name.") String username,
            @Schema(description = "The name shown in the console.") String displayName,
            @Schema(description = "The recovery address, or empty.") String email,
            @Schema(description = "May sign in.") boolean enabled,
            @Schema(description = "The sites assigned.") List<String> sites,
            @Schema(description = "Whether the account has two-factor sign-in; `null` when that cannot be read.",
                    nullable = true) Boolean twoFactor,
            @Schema(description = "Whether the account is linked to a sign-in provider (single sign-on); `null` when that "
                    + "cannot be read.", nullable = true) Boolean providerLinked) {
    }

    private SuperadminView view(User user) {
        return new SuperadminView(user.principalId(), user.username(), user.displayName(), user.recoveryEmail(),
                user.enabled(), List.copyOf(user.sites()),
                secondFactors.active(AccountRef.platform(user.principalId())),
                providerLinks.linked(AccountRef.platform(user.principalId()), Realm.TENANT));
    }

    /** Every site superadmin, by username. Needs {@code MANAGE_TENANT_MASTERS} or {@code VIEW_TENANCIES}. */
    public List<SuperadminView> list(Caller caller) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_TENANT_MASTERS, Permissions.VIEW_TENANCIES);
        return masters.list().stream().sorted(Comparator.comparing(User::username)).map(this::view).toList();
    }

    /** One site superadmin. Needs {@code MANAGE_TENANT_MASTERS} or {@code VIEW_TENANCIES}. */
    public SuperadminView get(Caller caller, String id) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_TENANT_MASTERS, Permissions.VIEW_TENANCIES);
        return view(existing(id));
    }

    /**
     * Creates a site superadmin assigned to {@code siteId}. Needs {@code MANAGE_TENANT_MASTERS} and
     * {@code SET_CREDENTIALS}. The username must be free among superadmins and among the site's users.
     */
    public SuperadminView create(Caller caller, String username, String password, String displayName, String email,
                                 String siteId, Mode mode) {
        requireWriter(caller, true);
        String name = username == null ? "" : username.trim();
        if (name.isEmpty()) {
            throw new OperationException(Kind.INVALID, "user.invalid-username", "A superadmin needs a username.",
                    "username", Map.of());
        }
        if (User.reservedUsername(name)) {
            throw new OperationException(Kind.INVALID, "user.invalid-username", "A username cannot start with `api:`, "
                    + "nor be `system` or `cli`: the audit log writes API tokens and the server itself that way.", "username", Map.of())
                    .withConsoleMessage("op.users.error.reservedName");
        }
        if (password == null || password.isBlank()) {
            throw new OperationException(Kind.INVALID, "user.invalid-password", "A superadmin needs a password.",
                    "password", Map.of());
        }
        String site = existingSite(siteId);
        if (masters.findByUsername(name).isPresent()) {
            throw taken(name);
        }
        String shown = displayName == null || displayName.isBlank() ? name : displayName.trim();
        String mail = profileChecked(() -> ConsoleUserService.recoveryEmail(email));
        User draft = new User("draft", name, "", shown, mail, true, true,
                mx.quest.runway.spi.model.Realm.TENANT, java.util.Set.of(mx.quest.runway.security.Roles.SUPERADMIN),
                List.of(site));
        profileChecked(() -> ConsoleUserService.withProfile(draft, shown, mail));
        if (!mode.applies()) {
            return view(draft);
        }
        User created;
        try {
            created = provisioning.provisionMaster(UUID.randomUUID().toString(), name, passwords.encode(password),
                    site, shown, mail);
        } catch (UsernameTakenException e) {
            throw taken(e.username());
        }
        activity.record(caller.auditActor(), "master.created", caller.withAuditDetail(name + " @ " + site));
        siteLog.auditNow(site, caller.auditActor(), "master.assigned", caller.withAuditDetail(name));
        return view(created);
    }

    /** Changes a superadmin's display name and recovery address; an unset field keeps. Needs {@code MANAGE_TENANT_MASTERS}. */
    public SuperadminView edit(Caller caller, String id, Patch<String> displayName, Patch<String> email, Mode mode) {
        requireWriter(caller, false);
        User updated = change(id, mode, user -> {
            User next = profileChecked(() -> ConsoleUserService.withProfile(user,
                    displayName.set() ? displayName.value() : user.displayName(),
                    email.set() ? email.value() : user.recoveryEmail()));
            if (caller instanceof mx.quest.runway.ops.Caller.Token
                    && !next.recoveryEmail().equals(user.recoveryEmail())) {
                guard.requireAny(caller, Permissions.SET_CREDENTIALS); // the address receives password-reset links
            }
            return next;
        });
        if (mode.applies()) {
            activity.record(caller.auditActor(), "master.edited", caller.withAuditDetail(updated.username()));
        }
        return view(updated);
    }

    /**
     * Gives a superadmin every power on another site. Needs {@code MANAGE_TENANT_MASTERS} and {@code SET_CREDENTIALS}.
     * Refused when a user of that site already has the superadmin's username ({@code user.username-taken}).
     */
    public SuperadminView assign(Caller caller, String id, String siteId, Mode mode) {
        requireWriter(caller, true);
        User user = existing(id);
        String site = existingSite(siteId);
        if (user.sites().contains(site)) {
            return view(user);
        }
        User updated;
        try {
            updated = change(id, mode, stored -> {
                if (stored.sites().contains(site)) {
                    return stored;
                }
                List<String> assigned = new ArrayList<>(stored.sites());
                assigned.add(site);
                return withSites(stored, assigned);
            });
        } catch (UsernameTakenException e) {
            throw taken(e.username());
        }
        if (mode.applies()) {
            activity.record(caller.auditActor(), "master.assigned", caller.withAuditDetail(user.username() + " @ "
                    + site));
            siteLog.auditNow(site, caller.auditActor(), "master.assigned", caller.withAuditDetail(user.username()));
        }
        return view(updated);
    }

    /** Takes a site away from a superadmin; refused when they are its only one. Needs {@code MANAGE_TENANT_MASTERS}. */
    public SuperadminView unassign(Caller caller, String id, String siteId, Mode mode) {
        requireWriter(caller, false);
        User user = existing(id);
        String site = siteId == null ? "" : siteId.trim();
        if (!user.sites().contains(site)) {
            throw new OperationException(Kind.NOT_FOUND, "superadmin.not-assigned", "'" + user.username()
                    + "' is not a superadmin of '" + site + "'.", "siteId", Map.of());
        }
        requireNotSole(user, site);
        User updated = change(id, mode, stored -> {
            // Checked again under the store's lock: of two calls that each take one of a site's last two superadmins
            // away, the second finds the other gone.
            requireNotSole(stored, site);
            List<String> assigned = new ArrayList<>(stored.sites());
            assigned.remove(site);
            return withSites(stored, assigned);
        });
        if (mode.applies()) {
            activity.record(caller.auditActor(), "master.unassigned", caller.withAuditDetail(user.username() + " @ "
                    + site));
            if (sites.exists(site)) {
                siteLog.auditNow(site, caller.auditActor(), "master.unassigned", caller.withAuditDetail(user.username()));
            }
        }
        return view(updated);
    }

    /**
     * Lets a superadmin sign in again ({@code enabled}) or stops them, ending their open sessions on their next
     * request; password and sites are kept. Needs {@code MANAGE_TENANT_MASTERS}.
     */
    public SuperadminView setEnabled(Caller caller, String id, boolean enabled, Mode mode) {
        requireWriter(caller, false);
        User user = existing(id);
        if (!mode.applies()) {
            return view(user.withEnabled(enabled));
        }
        User updated;
        try {
            updated = users.setTenantMasterEnabled(caller.actingPerson(), user.principalId(), enabled);
        } catch (ConsoleUserService.UserEditException refused) {
            throw new OperationException(Kind.CONFLICT, "user." + kebab(refused.code()), refused.getMessage())
                    .withConsoleMessage("op.users.error." + refused.code());
        }
        activity.record(caller.auditActor(), enabled ? "master.resumed" : "master.suspended",
                caller.withAuditDetail(user.username()));
        return view(updated);
    }

    /**
     * Sets a superadmin's password. Their API tokens are suspended until reactivated, like after any password change.
     * Needs {@code MANAGE_TENANT_MASTERS} and {@code SET_CREDENTIALS}. Written to each of their sites' audit logs.
     */
    public SuperadminView resetPassword(Caller caller, String id, String password, Mode mode) {
        requireWriter(caller, true);
        User user = existing(id);
        if (password == null || password.isBlank()) {
            throw new OperationException(Kind.INVALID, "user.invalid-password", "Send the new password.", "password",
                    Map.of());
        }
        if (mode.applies()) {
            String hash = passwords.encode(password); // before the change, which holds the store's lock
            change(id, mode, stored -> stored.withPasswordHash(hash));
            activity.record(caller.auditActor(), "master.password-reset", caller.withAuditDetail(user.username()));
            for (String site : user.sites()) {
                if (sites.exists(site)) {
                    siteLog.auditNow(site, caller.auditActor(), "master.password-reset",
                            caller.withAuditDetail(user.username()));
                }
            }
        }
        return view(user);
    }

    /**
     * Removes an account's links to sign-in providers, for someone whose account at the provider is no longer theirs. The
     * sessions made through them end on their next request. Needs what {@link #removeTwoFactor} needs.
     */
    public SuperadminView removeProviderLinks(Caller caller, String id, Mode mode) {
        requireWriter(caller, true);
        User user = existing(id);
        AccountRef account = AccountRef.platform(user.principalId());
        providerLinks.requireLinked(account, Realm.TENANT);
        if (mode.applies()) {
            providerLinks.remove(account, Realm.TENANT);
            activity.record(caller.auditActor(), "master.provider-links-removed", caller.withAuditDetail(user.username()));
            for (String site : user.sites()) {
                if (sites.exists(site)) {
                    siteLog.auditNow(site, caller.auditActor(), "master.provider-links-removed",
                            caller.withAuditDetail(user.username()));
                }
            }
        }
        return view(user);
    }

    /**
     * Removes a superadmin's second factor, on every site they manage, for someone who lost their phone and their recovery
     * codes ({@code AppUserOperations.removeTwoFactor}). Needs {@code MANAGE_TENANT_MASTERS} and {@code SET_CREDENTIALS}.
     * Written to each of their sites' audit logs.
     */
    public SuperadminView removeTwoFactor(Caller caller, String id, Mode mode) {
        requireWriter(caller, true);
        User user = existing(id);
        AccountRef account = AccountRef.platform(user.principalId());
        secondFactors.requireActive(account);
        if (mode.applies()) {
            secondFactors.remove(account, user);
            activity.record(caller.auditActor(), "master.two-factor-removed", caller.withAuditDetail(user.username()));
            for (String site : user.sites()) {
                if (sites.exists(site)) {
                    siteLog.auditNow(site, caller.auditActor(), "master.two-factor-removed",
                            caller.withAuditDetail(user.username()));
                }
            }
        }
        return view(user);
    }

    /** Deletes a superadmin; refused while they are any site's only one. Needs {@code MANAGE_TENANT_MASTERS}. */
    public SuperadminView delete(Caller caller, String id, Mode mode) {
        requireWriter(caller, false);
        User user = existing(id);
        for (String site : user.sites()) {
            requireNotSole(user, site);
        }
        SuperadminView gone = view(user); // before its second factor and its links go too
        if (mode.applies()) {
            if (!masters.delete(user.principalId(), stored -> stored.sites().forEach(site -> requireNotSole(stored,
                    site)))) {
                throw notFound(id);
            }
            secondFactors.forget(AccountRef.platform(user.principalId()));
            providerLinks.forget(AccountRef.platform(user.principalId()), Realm.TENANT);
            activity.record(caller.auditActor(), "master.deleted", caller.withAuditDetail(user.username()));
        }
        return gone;
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private void requireWriter(Caller caller, boolean setsCredentials) {
        guard.requirePlatform(caller);
        guard.requireAny(caller, Permissions.MANAGE_TENANT_MASTERS);
        if (setsCredentials) {
            guard.requireAny(caller, Permissions.SET_CREDENTIALS);
        }
    }

    private User existing(String id) {
        return masters.findByPrincipalId(id == null ? "" : id).orElseThrow(() -> notFound(id));
    }

    private static OperationException notFound(String id) {
        return new OperationException(Kind.NOT_FOUND, "superadmin.not-found", "There is no site superadmin with the id '"
                + id + "'.").withConsoleMessage("op.users.error.noSuchUser");
    }

    /**
     * Applies {@code change} to the superadmin as stored at that moment ({@link TenantMasterStore#update}), so another
     * change made since the call began stands; a dry run applies it to the stored record and keeps nothing.
     */
    private User change(String id, Mode mode, java.util.function.UnaryOperator<User> change) {
        return mode.applies() ? masters.update(id == null ? "" : id, change).orElseThrow(() -> notFound(id))
                : change.apply(existing(id));
    }

    private String existingSite(String siteId) {
        String site = siteId == null ? "" : siteId.trim();
        if (!sites.exists(site)) {
            throw new OperationException(Kind.UNPROCESSABLE, "site.not-found", "There is no site '" + site + "'.",
                    "siteId", Map.of());
        }
        return site;
    }

    private void requireNotSole(User user, String site) {
        boolean another = masters.assignedTo(site).stream()
                .anyMatch(other -> !other.principalId().equals(user.principalId()));
        if (!another) {
            throw new OperationException(Kind.CONFLICT, "superadmin.sole", "'" + user.username() + "' is the only "
                    + "superadmin of '" + site + "'. Assign another superadmin to it first.", null,
                    Map.of("siteId", site));
        }
    }

    private static OperationException taken(String username) {
        return new OperationException(Kind.CONFLICT, "user.username-taken", "'" + username + "' is already a "
                + "superadmin's or a site user's username. Choose another.", "username", Map.of())
                .withConsoleMessage("op.masters.error.usernameTaken", username);
    }

    private static <T> T profileChecked(java.util.function.Supplier<T> check) {
        try {
            return check.get();
        } catch (ConsoleUserService.UserEditException invalid) {
            String field = invalid.code().toLowerCase(java.util.Locale.ROOT).contains("email") ? "email"
                    : "displayName";
            throw new OperationException(Kind.INVALID, "user." + kebab(invalid.code()), invalid.getMessage(), field,
                    Map.of()).withConsoleMessage("op.users.error." + invalid.code());
        }
    }

    private static String kebab(String camel) {
        return camel.replaceAll("([a-z])([A-Z])", "$1-$2").toLowerCase(java.util.Locale.ROOT);
    }

    private static User withSites(User user, List<String> assigned) {
        return new User(user.principalId(), user.username(), user.passwordHash(), user.displayName(),
                user.recoveryEmail(), user.enabled(), user.master(), user.realm(), user.roles(), List.copyOf(assigned));
    }
}
