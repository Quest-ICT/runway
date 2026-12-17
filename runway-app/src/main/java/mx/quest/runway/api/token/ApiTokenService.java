package mx.quest.runway.api.token;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import mx.quest.runway.authz.AuthorizationService;
import mx.quest.runway.authz.Permission;
import mx.quest.runway.authz.PermissionCatalog;
import mx.quest.runway.log.AppActivityLog;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.security.AppUserStore;
import mx.quest.runway.security.RunwayUserDetails;
import mx.quest.runway.security.SiteUserStore;
import mx.quest.runway.security.TenantMasterStore;
import mx.quest.runway.security.User;
import mx.quest.runway.site.SiteChangedEvent;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.spi.model.Realm;
import mx.quest.runway.web.CidrSet;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Issuing and managing API tokens. Only a signed-in person reaches these
 * methods, through the console: no token can issue, rotate, reactivate or revoke a token, which is what keeps
 * "a person approves through token issuance" true.
 *
 * <h2>Who may issue</h2>
 * <ul>
 *   <li>A <b>platform token</b>: a person of the application realm who is the master or a wildcard admin.</li>
 *   <li>A <b>site token</b>: the site's superadmin, or an ADMIN-tier user of that site, i.e. its master or a wildcard
 *       admin there.</li>
 * </ul>
 * Either way the token may hold only keys the issuer passes right now, capabilities included: a capability can be
 * given only by an issuer who holds that power. The same rule, re-checked on every call ({@link
 * ApiTokenVerifier}), keeps a token from outliving its issuer's authority.
 *
 * <h2>Audit</h2>
 * Every change is written to the realm's audit log ({@code api-token.issued}, {@code .rotated}, {@code
 * .reactivated}, {@code .revoked}, {@code .suspended}): the platform activity log for platform tokens, the site's
 * audit log for site tokens.
 */
@Service
public class ApiTokenService {

    /** The allowed shape of a token's name. */
    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /** The default and maximum lifetime of a token, in days. */
    public static final int DEFAULT_DAYS = 90;
    public static final int MAX_DAYS = 366;

    private final ApiTokenStore store;
    private final ApiTokenUsage usage;
    private final SiteIncarnations incarnations;
    private final AuthorizationService authorization;
    private final PermissionCatalog catalog;
    private final AppUserStore appUsers;
    private final SiteUserStore siteUsers;
    private final TenantMasterStore tenantMasters;
    private final SiteStore sites;
    private final AppActivityLog activity;
    private final SiteLogService siteLogs;

    public ApiTokenService(ApiTokenStore store, ApiTokenUsage usage, SiteIncarnations incarnations,
                           AuthorizationService authorization, PermissionCatalog catalog, AppUserStore appUsers,
                           SiteUserStore siteUsers, TenantMasterStore tenantMasters, SiteStore sites,
                           AppActivityLog activity, SiteLogService siteLogs) {
        this.store = store;
        this.usage = usage;
        this.incarnations = incarnations;
        this.authorization = authorization;
        this.catalog = catalog;
        this.appUsers = appUsers;
        this.siteUsers = siteUsers;
        this.tenantMasters = tenantMasters;
        this.sites = sites;
        this.activity = activity;
        this.siteLogs = siteLogs;
    }

    /** What issuing returns: the stored record and the token string, which is shown once and never again. */
    public record Issued(ApiToken record, String token) {
        @Override
        public String toString() {
            return "Issued[" + record.id() + ", token=<hidden>]";
        }
    }

    /** A request to issue a token. {@code siteId} is {@code null} for a platform token. */
    public record IssueRequest(String name, Realm realm, String siteId, Set<String> permissions, int days,
                               List<String> cidrs) {
    }

    /** Whether {@code issuer} may manage the tokens of {@code realm} (and, for a site, of {@code siteId}). */
    public boolean mayManage(RunwayUserDetails issuer, Realm realm, String siteId) {
        if (issuer == null || issuer.realm() != realm) {
            return false;
        }
        String tenancy = realm == Realm.TENANT ? siteId : null;
        if (realm == Realm.TENANT && (siteId == null || !sites.exists(siteId) || !belongsTo(issuer, siteId))) {
            return false;
        }
        return authorization.isMaster(issuer, tenancy) || authorization.isWildcard(issuer, tenancy);
    }

    /**
     * Whether a tenant-realm person belongs to {@code siteId}: a user stored in that site, or a tenant master
     * assigned to it. {@code AuthorizationService} answers for whatever tenancy it is asked about and leaves this to
     * the caller (the console's sessions are per site), so token issuing checks it here.
     */
    private boolean belongsTo(RunwayUserDetails person, String siteId) {
        return siteUsers.findByPrincipalId(siteId, person.principalId()).isPresent()
                || tenantMasters.findByPrincipalId(person.principalId()).map(m -> m.assignedTo(siteId)).orElse(false);
    }

    /**
     * The keys {@code issuer} could put on a token now: every declared permission of the realm (grantable keys and
     * capabilities) that the issuer passes. Plugin control points are included.
     */
    public List<Permission> issuableKeys(RunwayUserDetails issuer, Realm realm, String siteId) {
        String tenancy = realm == Realm.TENANT ? siteId : null;
        return catalog.all().stream()
                .filter(permission -> permission.realm() == realm)
                .filter(permission -> authorization.mayAccess(issuer, permission, tenancy))
                .sorted(Comparator.comparing(Permission::key))
                .toList();
    }

    /** Whether {@code permission} is a capability: declared but never grantable to a role or a person. */
    public boolean isCapability(Permission permission) {
        return !catalog.isGrantable(permission);
    }

    /**
     * Issues a token.
     *
     * @throws ApiTokenException {@code forbidden}, {@code name-invalid}, {@code name-taken}, {@code no-permissions},
     *                           {@code permission-not-held}, {@code days-invalid}, {@code cidr-invalid},
     *                           {@code site-not-found}
     */
    public Issued issue(RunwayUserDetails issuer, IssueRequest request) {
        requireManage(issuer, request.realm(), request.siteId());
        String name = request.name() == null ? "" : request.name().trim();
        if (!NAME.matcher(name).matches()) {
            throw new ApiTokenException("name-invalid",
                    "a token name is 1-64 letters, digits, dots, underscores or hyphens");
        }
        if (request.days() < 1 || request.days() > MAX_DAYS) {
            throw new ApiTokenException("days-invalid", "a token lasts 1 to " + MAX_DAYS + " days");
        }
        Set<String> keys = new LinkedHashSet<>(request.permissions() == null ? Set.of() : request.permissions());
        if (keys.isEmpty()) {
            throw new ApiTokenException("no-permissions", "a token needs at least one permission");
        }
        String tenancy = request.realm() == Realm.TENANT ? request.siteId() : null;
        for (String key : keys) {
            Optional<Permission> permission = catalog.find(key);
            if (permission.isEmpty() || permission.get().realm() != request.realm()
                    || !authorization.mayAccess(issuer, permission.get(), tenancy)) {
                throw new ApiTokenException("permission-not-held",
                        "the permission '" + key + "' is not one you hold in this realm");
            }
        }
        List<String> cidrs = request.cidrs() == null ? List.of()
                : request.cidrs().stream().map(String::trim).filter(c -> !c.isEmpty()).distinct().toList();
        CidrSet.Parsed parsed = CidrSet.parse(cidrs);
        if (!parsed.rejected().isEmpty()) {
            throw new ApiTokenException("cidr-invalid", "not an address range: " + parsed.rejected());
        }
        if (parsed.set().hasCatchAll()) {
            throw new ApiTokenException("cidr-invalid",
                    "a range that covers every address would make the token usable from anywhere");
        }
        String siteIncarnation = request.realm() == Realm.TENANT ? incarnations.currentOrMint(request.siteId()) : null;
        OffsetDateTime now = OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        ApiTokenFormat.Generated generated = ApiTokenFormat.generate(uniqueId());
        ApiToken record = new ApiToken(generated.id(), name, request.realm(), request.siteId(), siteIncarnation,
                List.copyOf(keys), issuer.principalId(), ApiTokenFormat.credentialFingerprint(storedHash(issuer, request)),
                ApiTokenFormat.hash(generated.secret()), now.toString(), now.plusDays(request.days()).toString(),
                cidrs, ApiTokenState.ACTIVE, null);
        store.update(tokens -> {
            boolean taken = tokens.stream().anyMatch(t -> t.realm() == record.realm()
                    && java.util.Objects.equals(t.site(), record.site()) && t.name().equals(record.name())
                    && t.state() != ApiTokenState.REVOKED);
            if (taken) {
                throw new ApiTokenException("name-taken", "a token named '" + name + "' already exists here");
            }
            List<ApiToken> next = new ArrayList<>(tokens);
            next.add(record);
            return next;
        });
        audit(record, issuer.getUsername(), "api-token.issued", "token=" + record.name() + " id=" + record.id()
                + " expires=" + record.expires() + " keys=" + String.join(",", record.permissions())
                + (cidrs.isEmpty() ? " source=loopback" : " cidrs=" + String.join(",", cidrs)));
        return new Issued(record, generated.token());
    }

    /** The tokens of a realm (and site), newest first; revoked ones included for the record. */
    public List<ApiToken> list(Realm realm, String siteId) {
        return store.all().stream()
                .filter(t -> t.realm() == realm && java.util.Objects.equals(t.site(), siteId))
                .sorted(Comparator.comparing(ApiToken::created).reversed())
                .toList();
    }

    /** When and from where a token was last used, across nodes. */
    public Optional<ApiTokenUsage.Use> lastUse(String id) {
        return usage.lastUse(id);
    }

    /** Revokes a token at once, for good. */
    public ApiToken revoke(RunwayUserDetails actor, Realm realm, String siteId, String id) {
        requireManage(actor, realm, siteId);
        ApiToken revoked = change(realm, siteId, id, token -> token.withState(ApiTokenState.REVOKED, "revoked"));
        usage.forget(id);
        audit(revoked, actor.getUsername(), "api-token.revoked", "token=" + revoked.name() + " id=" + id
                + " reason=revoked");
        return revoked;
    }

    /**
     * Replaces a token's secret; the old string stops working at once. Returns the new string, shown once. Only the
     * token's issuer may rotate it: the new secret is bounded by the issuer, so handing it to another administrator
     * would let them keep the issuer's reach after losing their own.
     */
    public Issued rotate(RunwayUserDetails actor, Realm realm, String siteId, String id) {
        requireManage(actor, realm, siteId);
        ApiTokenFormat.Generated generated = ApiTokenFormat.generate(id);
        ApiToken rotated = change(realm, siteId, id, token -> {
            if (token.state() == ApiTokenState.REVOKED) {
                throw new ApiTokenException("revoked", "a revoked token cannot be rotated; issue a new one");
            }
            if (!token.issuer().equals(actor.principalId())) {
                // The new secret would be bounded by the issuer, not by the person holding it: only the issuer may
                // take it. Anyone who may manage tokens here may still revoke it.
                throw new ApiTokenException("not-issuer", "only the person who issued a token can rotate it; "
                        + "revoke it and issue a new one");
            }
            return token.withHash(ApiTokenFormat.hash(generated.secret()));
        });
        audit(rotated, actor.getUsername(), "api-token.rotated", "token=" + rotated.name() + " id=" + id);
        return new Issued(rotated, generated.token());
    }

    /**
     * Reactivates a suspended token, re-stamping it against its issuer as the issuer is now. Refused while the
     * issuer cannot hold the token: disabled, deleted, or no longer holding every key on it.
     */
    public ApiToken reactivate(RunwayUserDetails actor, Realm realm, String siteId, String id) {
        requireManage(actor, realm, siteId);
        ApiToken current = find(realm, siteId, id);
        if (current.state() != ApiTokenState.SUSPENDED) {
            throw new ApiTokenException("not-suspended", "only a suspended token can be reactivated");
        }
        RunwayUserDetails issuer = issuerOf(current)
                .filter(RunwayUserDetails::isEnabled)
                .orElseThrow(() -> new ApiTokenException("issuer-unavailable",
                        "the token's issuer is disabled or deleted; issue a new token instead"));
        if (!issuerHoldsAll(current, issuer)) {
            throw new ApiTokenException("issuer-lacks-permission",
                    "the token's issuer no longer holds every permission on it; issue a new token instead");
        }
        ApiToken reactivated = change(realm, siteId, id,
                token -> token.restamped(ApiTokenFormat.credentialFingerprint(issuer.getPassword())));
        audit(reactivated, actor.getUsername(), "api-token.reactivated", "token=" + reactivated.name() + " id=" + id);
        return reactivated;
    }

    /**
     * Suspends a token found unfit during a call (its issuer changed), and audits it once. Used by the verifier; a
     * token already suspended or revoked is left as it is.
     */
    void suspend(ApiToken token, String reason) {
        boolean[] changed = {false};
        store.update(tokens -> tokens.stream().map(t -> {
            if (t.id().equals(token.id()) && t.state() == ApiTokenState.ACTIVE) {
                changed[0] = true;
                return t.withState(ApiTokenState.SUSPENDED, reason);
            }
            return t;
        }).toList());
        if (changed[0]) {
            audit(token, "system", "api-token.suspended", "token=" + token.name() + " id=" + token.id()
                    + " reason=" + reason);
        }
    }

    /** Revokes every token of a deleted site. */
    @EventListener
    @org.springframework.core.annotation.Order(mx.quest.runway.event.KernelEventOrder.STORES)
    public void onSiteChanged(SiteChangedEvent event) {
        if (event.kind() != SiteChangedEvent.Kind.DELETED) {
            return;
        }
        List<ApiToken> revoked = new ArrayList<>();
        store.update(tokens -> tokens.stream().map(t -> {
            if (t.realm() == Realm.TENANT && event.siteId().equals(t.site()) && t.state() != ApiTokenState.REVOKED) {
                ApiToken r = t.withState(ApiTokenState.REVOKED, "site.deleted");
                revoked.add(r);
                return r;
            }
            return t;
        }).toList());
        for (ApiToken token : revoked) {
            // The site's own log went with the site, so the record goes to the platform's.
            activity.record("system", "api-token.revoked", "token=" + token.name() + " id=" + token.id() + " site="
                    + event.siteId() + " reason=site.deleted");
        }
    }

    /** The issuer of {@code token} as stored now, or empty when deleted. */
    Optional<RunwayUserDetails> issuerOf(ApiToken token) {
        Optional<User> user = token.realm() == Realm.APPLICATION
                ? appUsers.findByPrincipalId(token.issuer())
                : siteUsers.findByPrincipalId(token.site(), token.issuer())
                        .or(() -> tenantMasters.findByPrincipalId(token.issuer())
                                .filter(master -> master.assignedTo(token.site())));
        return user.map(RunwayUserDetails::new);
    }

    /** The issuer's password hash as stored now (not the session's copy), for the token's fingerprint. */
    private String storedHash(RunwayUserDetails issuer, IssueRequest request) {
        Optional<User> user = request.realm() == Realm.APPLICATION
                ? appUsers.findByPrincipalId(issuer.principalId())
                : siteUsers.findByPrincipalId(request.siteId(), issuer.principalId())
                        .or(() -> tenantMasters.findByPrincipalId(issuer.principalId()));
        return user.map(User::passwordHash).orElseThrow(() -> new ApiTokenException("forbidden",
                "your account is no longer stored; sign in again"));
    }

    /** Whether {@code issuer} passes every key on {@code token} now. */
    boolean issuerHoldsAll(ApiToken token, RunwayUserDetails issuer) {
        String tenancy = token.realm() == Realm.TENANT ? token.site() : null;
        for (String key : token.permissions()) {
            Optional<Permission> permission = catalog.find(key);
            if (permission.isEmpty() || !authorization.mayAccess(issuer, permission.get(), tenancy)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Writes a token event to the realm's audit log. A site's lines are written at once, except a refused
     * authentication, which can come in floods and goes through the site log's queue like a failed sign-in.
     */
    void audit(ApiToken token, String actor, String action, String detail) {
        if (token.realm() == Realm.APPLICATION) {
            activity.record(actor, action, detail);
        } else if ("api.auth-failed".equals(action)) {
            siteLogs.audit(token.site(), actor, action, detail);
        } else {
            siteLogs.auditNow(token.site(), actor, action, detail);
        }
    }

    private void requireManage(RunwayUserDetails actor, Realm realm, String siteId) {
        if (!mayManage(actor, realm, siteId)) {
            throw new ApiTokenException("forbidden", "you may not manage the API tokens here");
        }
    }

    private ApiToken find(Realm realm, String siteId, String id) {
        return store.find(id)
                .filter(t -> t.realm() == realm && java.util.Objects.equals(t.site(), siteId))
                .orElseThrow(() -> new ApiTokenException("not-found", "no such token here"));
    }

    private ApiToken change(Realm realm, String siteId, String id, java.util.function.UnaryOperator<ApiToken> edit) {
        ApiToken[] result = new ApiToken[1];
        store.update(tokens -> tokens.stream().map(t -> {
            if (t.id().equals(id) && t.realm() == realm && java.util.Objects.equals(t.site(), siteId)) {
                result[0] = edit.apply(t);
                return result[0];
            }
            return t;
        }).toList());
        if (result[0] == null) {
            throw new ApiTokenException("not-found", "no such token here");
        }
        return result[0];
    }

    private String uniqueId() {
        Set<String> taken = new java.util.HashSet<>();
        store.all().forEach(t -> taken.add(t.id()));
        String id;
        do {
            id = ApiTokenFormat.newId();
        } while (taken.contains(id));
        return id;
    }
}
