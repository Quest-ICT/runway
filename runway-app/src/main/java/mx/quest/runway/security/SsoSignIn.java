package mx.quest.runway.security;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import mx.quest.runway.sso.OidcClient;
import mx.quest.runway.sso.OidcException;
import mx.quest.runway.sso.ProvenIdentity;
import mx.quest.runway.sso.SsoLinkStore;
import mx.quest.runway.sso.SsoSecrets;
import mx.quest.runway.sso.SsoSettings;
import mx.quest.runway.sso.SsoSettingsStore;
import mx.quest.runway.web.ClientIp;
import mx.quest.runway.web.RequestOrigin;
import mx.quest.runway.web.RequestPaths;

/**
 * One realm's sign-in through a provider. It has the sign-in path, as the code step does, and one
 * path below it per provider:
 *
 * <ol>
 *   <li>{@code GET <sign-in path>?sso=<provider>} keeps a {@link SsoAttempt} in the session and goes to the provider. It is
 *       a link, since the consoles' {@code form-action 'self'} stops a form that ends elsewhere;</li>
 *   <li>the provider comes back to {@code <sign-in path>/sso/<provider>} with {@code state} and {@code code}. Without the
 *       attempt in this very session, nothing is asked of the provider: that is what keeps somebody from finishing their own
 *       sign-in in another person's browser. Each provider has its own address, so that one cannot send the browser on to
 *       another and have that one's code brought to itself;</li>
 *   <li>who the provider proved it is leads to an account ({@link SsoAccounts}), and from there on it is the same as after a
 *       right password ({@link SecondFactorSignIn#afterProvider}).</li>
 * </ol>
 *
 * <p>With {@code &link} the signed-in person links their own account instead, once the Account screen allowed it
 * ({@link #allowLinking}).
 */
public final class SsoSignIn {

    private static final Logger log = LoggerFactory.getLogger(SsoSignIn.class);

    static final String START_PARAM = "sso";
    static final String LINK_PARAM = "link";
    public static final String PROBLEM_PARAM = "sso-problem";
    private static final String ATTEMPT_KEY = "RUNWAY_SSO_ATTEMPT::";
    private static final String LINKING_KEY = "RUNWAY_SSO_LINKING::";
    private static final String NEW_KEY = "RUNWAY_SSO_NEW_ACCOUNT::";
    static final String CREATE_PARAM = "sso-create";
    /** The {@link SsoNewAccount} the sign-in page asks about, for {@link SsoSignIns#show}. */
    static final String OFFER_ATTRIBUTE = SsoSignIn.class.getName() + ".offer";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Why it did not work, as the page says it; the message keys are {@code op.sso.problem.<key>}. */
    public enum Problem {
        /** It took too long, was started in another browser, or was sent twice. */
        EXPIRED,
        /** The person said no at the provider, or the provider did. */
        DENIED,
        /** The provider cannot be reached now. */
        UNAVAILABLE,
        /** The provider refused Runway, or its answer proves nothing: somebody must look at the settings. */
        MISCONFIGURED,
        /** No account belongs to this person. */
        UNKNOWN,
        /** The same, on a console that refuses the password they would link one with. */
        UNKNOWN_REQUIRED,
        /** The person's account was made by a rule that no longer admits them. */
        NOT_ADMITTED,
        /** An account with the person's name exists already. */
        NAME_TAKEN,
        /** The same, on a console that refuses the password they would link it with. */
        NAME_TAKEN_REQUIRED,
        /** The account is suspended. */
        SUSPENDED,
        /** The person is linked to another account here. */
        LINKED_ELSEWHERE,
        /** The account is linked to somebody else at that provider. */
        ALREADY_LINKED;

        public String key() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }

    /**
     * What differs between the realms.
     *
     * @param console {@link SsoSettings#PLATFORM}, or the id of the site bound to the request
     * @param passwordEnds whether this console no longer accepts sessions that this account opened with its password
     */
    record RealmRules(String loginPath, String accountPath, Supplier<Optional<String>> console,
                      Predicate<User> passwordEnds) {
    }

    /** Answers of a provider that proved nothing, by the address they came from; forgotten when the secret is typed anew. */
    static final int MAX_WRONG_ANSWERS = 10;
    private final Cache<String, AtomicInteger> wrongAnswers = Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterWrite(Duration.ofMinutes(10)).build();

    private final RealmRules realm;
    private final SsoSettingsStore settings;
    private final SsoSecrets secrets;
    private final OidcClient providers;
    private final SsoAccounts accounts;
    private final SecondFactorSignIn next;
    private final SignInJournal journal;

    SsoSignIn(RealmRules realm, SsoSettingsStore settings, SsoSecrets secrets, OidcClient providers, SsoAccounts accounts,
              SecondFactorSignIn next, SignInJournal journal) {
        this.realm = realm;
        this.settings = settings;
        this.secrets = secrets;
        this.providers = providers;
        this.accounts = accounts;
        this.next = next;
        this.journal = journal;
    }

    void handle(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean get = "GET".equals(request.getMethod());
        // The path first: the parameters of any other request are not this filter's to read.
        if (get && RequestPaths.eitherMatches(request, path -> path.startsWith(returnPath("")))) {
            back(request, response, chain);
        } else if ((get || "POST".equals(request.getMethod()))
                && RequestPaths.eitherMatches(request, realm.loginPath()::equals)) {
            String console = realm.console().get().orElse(null);
            if (console == null) {
                chain.doFilter(request, response);
            } else if (get && request.getParameter(START_PARAM) != null) {
                response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                start(request, response, console);
            } else if (!get && request.getParameter(CREATE_PARAM) != null) {
                create(request, response, console);
            } else {
                offer(request, console);
                chain.doFilter(request, response);
            }
        } else {
            chain.doFilter(request, response);
        }
    }

    private String returnPath(String providerId) {
        return realm.loginPath() + "/sso/" + providerId;
    }

    private void back(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String console = realm.console().get().orElse(null);
        if (console == null || request.getParameter("state") == null
                || request.getParameter("code") == null && request.getParameter("error") == null) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        finish(request, response, console);
    }

    // ---- to the provider --------------------------------------------------------------------------------------

    private void start(HttpServletRequest request, HttpServletResponse response, String console) throws IOException {
        String linkFor = null;
        String id = request.getParameter(START_PARAM);
        if (request.getParameter(LINK_PARAM) != null) {
            RunwayUserDetails person = signedIn();
            if (person == null || !linkingAllowed(request, person, console, id)) {
                failed(response, person != null, Problem.EXPIRED);
                return;
            }
            linkFor = person.principalId();
        }
        SsoSettings.Provider provider = usable(console, id).orElse(null);
        if (provider == null) { // switched off since the page was shown, or an address somebody made up
            log.info("a sign-in through '{}' was asked for, which is not offered on {} (ip={})", OidcException.oneLine(id),
                    console, ClientIp.of(request));
            failed(response, linkFor != null, Problem.EXPIRED);
            return;
        }
        SsoAttempt attempt = new SsoAttempt(provider.id(), provider.issuer(), provider.clientId(), random(), random(),
                random(), RequestOrigin.of(request) + returnPath(provider.id()), System.currentTimeMillis(), linkFor);
        String page;
        try {
            page = providers.signInPage(registration(provider), attempt.toProvider()).toString();
        } catch (OidcException problem) {
            failed(response, linkFor != null, said(provider, problem));
            return;
        }
        HttpSession session = request.getSession(true);
        session.removeAttribute(LINKING_KEY + console); // used
        session.setAttribute(ATTEMPT_KEY + console, attempt);
        response.sendRedirect(page);
    }

    // ---- and back ---------------------------------------------------------------------------------------------

    private void finish(HttpServletRequest request, HttpServletResponse response, String console) throws IOException {
        SsoAttempt attempt = take(request, console, request.getParameter("state"));
        if (attempt == null) {
            log.info("an answer of a provider came to {} without a sign-in under way in that browser: it took too long, was sent "
                    + "twice, or the session's cookie did not come with it (ip={})", console, ClientIp.of(request));
            failed(response, false, Problem.EXPIRED);
            return;
        }
        if (!RequestPaths.normalized(request).equals(returnPath(attempt.providerId()))) {
            log.warn("the answer to a sign-in through '{}' came to another provider's address on {}; it is refused (ip={})",
                    attempt.providerId(), console, ClientIp.of(request));
            failed(response, attempt.linkFor() != null, Problem.MISCONFIGURED);
            return;
        }
        boolean linking = attempt.linkFor() != null;
        SsoSettings.Provider provider = usable(console, attempt.providerId()).filter(now ->
                now.issuer().equals(attempt.issuer()) && now.clientId().equals(attempt.clientId())).orElse(null);
        if (provider == null) {
            failed(response, linking, Problem.EXPIRED);
            return;
        }
        String code = request.getParameter("code");
        if (code == null) {
            log.info("provider '{}' ended a sign-in: {}", provider.id(), OidcException.oneLine(request.getParameter("error")));
            failed(response, linking, Problem.DENIED);
            return;
        }
        String visitor = ClientIp.of(request) + "|" + provider.id() + "|" + provider.clientSecret().hashCode();
        AtomicInteger wrong = wrongAnswers.get(visitor, first -> new AtomicInteger());
        if (wrong.get() >= MAX_WRONG_ANSWERS) { // made-up codes: each would be a call that others wait behind
            failed(response, linking, Problem.UNAVAILABLE);
            return;
        }
        ProvenIdentity person;
        try {
            person = providers.identify(registration(provider), attempt.toProvider(), code, request.getParameter("iss"));
        } catch (OidcException problem) {
            if (!problem.temporary()) {
                wrong.incrementAndGet();
            }
            failed(response, linking, said(provider, problem));
            return;
        }
        try {
            if (linking) {
                link(request, response, console, provider, person, attempt.linkFor());
            } else {
                signIn(request, response, console, provider, person);
            }
        } catch (UncheckedIOException broken) {
            log.error("a sign-in through '{}' was refused: the accounts or their links cannot be read or written",
                    provider.id(), broken);
            failed(response, linking, Problem.UNAVAILABLE);
        }
    }

    private void signIn(HttpServletRequest request, HttpServletResponse response, String console,
                        SsoSettings.Provider provider, ProvenIdentity person) throws IOException {
        SsoAccounts.Result found = accounts.accountOf(console, provider, person);
        if (found.mayBeMade()) {
            request.getSession(true).setAttribute(NEW_KEY + console, new SsoNewAccount(random(), provider.id(), provider.issuer(),
                    provider.clientId(), person.subject(), person.accountName(), person.name(), person.shownAs(),
                    ruleOf(provider, console), System.currentTimeMillis()));
            response.sendRedirect(realm.loginPath());
            return;
        }
        enter(request, response, console, provider, found);
    }

    private void enter(HttpServletRequest request, HttpServletResponse response, String console,
                       SsoSettings.Provider provider, SsoAccounts.Result found) throws IOException {
        String facts = "provider=" + provider.id() + " ip=" + ClientIp.of(request);
        if (found.problem() != null) {
            Problem problem = found.problem();
            boolean noPassword = settings.current().requiredOn(console);
            if (noPassword && problem == Problem.UNKNOWN) {
                problem = Problem.UNKNOWN_REQUIRED;
            } else if (noPassword && problem == Problem.NAME_TAKEN) {
                problem = Problem.NAME_TAKEN_REQUIRED;
            }
            // By the account's name when there is one, never by one the provider sent: that could be somebody's here.
            journal.record(found.user() == null ? "-" : found.user().username(), "login.provider-refused",
                    "reason=" + problem.key() + " " + facts);
            failed(response, false, problem);
            return;
        }
        User user = found.user();
        journal.record(user.username(), "login.provider", facts);
        next.afterProvider(request, response, user, new SsoSession(provider.id(), found.link().id(),
                System.currentTimeMillis() + SsoSession.LONGEST.toMillis()), provider.checksSecondFactor());
    }

    // ---- a first sign-in that makes an account ----------------------------------------------------------------

    /** Tells the sign-in page whom to ask, if somebody is being asked. */
    private void offer(HttpServletRequest request, String console) {
        SsoNewAccount asked = pendingAccount(request, console);
        if (asked != null) {
            request.setAttribute(OFFER_ATTRIBUTE, asked);
        }
    }

    /** The answer to the question; the CSRF check has passed. */
    private void create(HttpServletRequest request, HttpServletResponse response, String console) throws IOException {
        SsoNewAccount asked = pendingAccount(request, console);
        if (asked == null || !same(asked.id(), request.getParameter(CREATE_PARAM))) { // another tab's question, or none
            failed(response, false, Problem.EXPIRED);
            return;
        }
        request.getSession(true).removeAttribute(NEW_KEY + console);
        SsoSettings.Provider provider = usable(console, asked.providerId()).filter(now ->
                now.issuer().equals(asked.issuer()) && now.clientId().equals(asked.clientId())
                        && asked.rule().equals(ruleOf(now, console))).orElse(null);
        if (provider == null) {
            failed(response, false, Problem.EXPIRED);
            return;
        }
        try {
            enter(request, response, console, provider, accounts.create(console, provider, asked));
        } catch (UncheckedIOException broken) {
            log.error("an account could not be made through '{}'", provider.id(), broken);
            failed(response, false, Problem.UNAVAILABLE);
        }
    }

    private static SsoNewAccount pendingAccount(HttpServletRequest request, String console) {
        HttpSession session = request.getSession(false);
        return session != null && session.getAttribute(NEW_KEY + console) instanceof SsoNewAccount asked
                && asked.aliveAt(System.currentTimeMillis()) ? asked : null;
    }

    private static String ruleOf(SsoSettings.Provider provider, String console) {
        return provider.use(console).map(SsoSettings.Use::create).map(SsoSettings.Creation::toString).orElse("");
    }

    // ---- linking ------------------------------------------------------------------------------------------------

    private void link(HttpServletRequest request, HttpServletResponse response, String console,
                      SsoSettings.Provider provider, ProvenIdentity person, String principalId) throws IOException {
        RunwayUserDetails self = signedIn();
        if (self == null || !self.principalId().equals(principalId)) { // signed out, or somebody else, meanwhile
            failed(response, self != null, Problem.EXPIRED);
            return;
        }
        String facts = "provider=" + provider.id() + " as=" + person.shownAs() + " ip=" + ClientIp.of(request);
        Problem problem = accounts.link(console, self.user(), person);
        if (problem != null) {
            journal.record(self.getUsername(), "login.provider-refused", "reason=" + problem.key() + " " + facts);
            failed(response, true, problem);
            return;
        }
        journal.record(self.getUsername(), "account.provider-linked", facts);
        next.tell(self.user(), SignInNotices.Kind.PROVIDER_LINKED);
        response.sendRedirect(realm.accountPath() + "?sso-linked#sso");
    }

    // ---- what the rest of the console asks --------------------------------------------------------------------

    /**
     * Whether a sign-in no longer counts: one through a provider when its time is up or its link or provider is gone, one with
     * the password where the console has come to refuse it. A file that cannot be read ends nobody's session.
     */
    boolean over(RunwayUserDetails principal) {
        SsoSession session = principal.sso();
        if (session == null) {
            return realm.passwordEnds().test(principal.user());
        }
        String console = realm.console().get().orElse(null);
        if (console == null || System.currentTimeMillis() >= session.until()) {
            return true;
        }
        try {
            SsoSettings.Provider provider = settings.strict().signInOn(console).stream()
                    .filter(offered -> offered.id().equals(session.providerId())).findFirst().orElse(null);
            return provider == null || accounts.link(console, principal.user(), session.linkId())
                    .filter(link -> link.issuer().equals(provider.issuer())).isEmpty();
        } catch (UncheckedIOException unreadable) {
            log.debug("the session of '{}' goes on: {}", principal.getUsername(), unreadable.getMessage());
            return false;
        }
    }

    /**
     * Lets {@code person} link their account to {@code providerId} on {@code console}, once, in the next minutes: they gave
     * their password just now. A second choice replaces the first.
     */
    public static void allowLinking(HttpServletRequest request, RunwayUserDetails person, String console,
                                    String providerId) {
        request.getSession(true).setAttribute(LINKING_KEY + console,
                new Linking(person.principalId(), providerId, System.currentTimeMillis()));
    }

    /** Whether {@link #allowLinking} was called a short while ago, and not used yet. */
    public static boolean linkingAllowed(HttpServletRequest request, RunwayUserDetails person, String console,
                                         String providerId) {
        HttpSession session = request.getSession(false);
        return session != null && session.getAttribute(LINKING_KEY + console) instanceof Linking allowed
                && allowed.principalId().equals(person.principalId()) && allowed.providerId().equals(providerId)
                && Math.abs(System.currentTimeMillis() - allowed.at()) < SsoAttempt.LIFETIME.toMillis();
    }

    private record Linking(String principalId, String providerId, long at) implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
    }

    // ---- shared -----------------------------------------------------------------------------------------------

    private Optional<SsoSettings.Provider> usable(String console, String id) {
        return settings.current().signInOn(console).stream().filter(provider -> provider.id().equals(id)).findFirst();
    }

    private OidcClient.Registration registration(SsoSettings.Provider provider) throws OidcException {
        return new OidcClient.Registration(provider.issuer(), provider.clientId(), secrets.clientSecret(provider)
                .orElseThrow(() -> new OidcException(OidcException.Kind.REFUSED, "its client secret is missing, or was "
                        + "stored with another secret key")));
    }

    private static Problem said(SsoSettings.Provider provider, OidcException problem) {
        log.warn("the sign-in through provider '{}' failed: {}", provider.id(), problem.getMessage());
        return problem.temporary() ? Problem.UNAVAILABLE : Problem.MISCONFIGURED;
    }

    private void failed(HttpServletResponse response, boolean onAccount, Problem problem) throws IOException {
        response.sendRedirect((onAccount ? realm.accountPath() : realm.loginPath()) + "?" + PROBLEM_PARAM + "="
                + problem.key() + (onAccount ? "#sso" : ""));
    }

    /**
     * The attempt under way on this console that {@code state} belongs to, which is then over: an answer counts once. Another
     * state leaves it alone, or anybody could end somebody's sign-in with a made-up address.
     */
    private static SsoAttempt take(HttpServletRequest request, String console, String state) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(ATTEMPT_KEY + console) instanceof SsoAttempt attempt)
                || !same(attempt.state(), state)) {
            return null;
        }
        session.removeAttribute(ATTEMPT_KEY + console);
        return attempt.aliveAt(System.currentTimeMillis()) ? attempt : null;
    }

    private static RunwayUserDetails signedIn() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getPrincipal() instanceof RunwayUserDetails person ? person : null;
    }

    private static boolean same(String kept, String sent) {
        return sent != null && MessageDigest.isEqual(kept.getBytes(StandardCharsets.UTF_8),
                sent.getBytes(StandardCharsets.UTF_8));
    }

    private static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
