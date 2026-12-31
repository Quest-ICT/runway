package mx.quest.runway.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import mx.quest.runway.twofactor.AccountRef;
import mx.quest.runway.twofactor.SignInSettingsStore;
import mx.quest.runway.twofactor.TwoFactorService;
import mx.quest.runway.web.ClientIp;
import mx.quest.runway.web.RequestPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.AuthenticationEventPublisher;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfTokenRepository;

/**
 * The second step of one realm's sign-in. It has three places in the realm's chain, and they share this object:
 *
 * <ol>
 *   <li>{@link #provider}: after the right password, an account that needs a code is <b>not</b> authenticated;
 *       {@link SecondFactorRequiredException} is raised instead.</li>
 *   <li>{@link #failureHandler}: keeps a {@link PendingSignIn} in the session and goes back to the sign-in page, or
 *       completes the sign-in at once for a browser that gave a code within the days allowed.</li>
 *   <li>{@link SecondFactorFilter}: shows what is asked on {@code GET} and checks the code on {@code POST}, both on the
 *       sign-in path itself: a path of its own could be the address of somebody's page.</li>
 * </ol>
 *
 * <p>Between the steps nobody is signed in. The per-address lockout counts a wrong code like a wrong password, and is
 * cleared only when the whole sign-in is complete: were the right password enough, whoever has it could alternate
 * password and guess without end.
 */
final class SecondFactorSignIn {

    private static final Logger log = LoggerFactory.getLogger(SecondFactorSignIn.class);

    static final String CODE_PARAM = "code";
    static final String REMEMBER_PARAM = "remember-browser";
    static final String RESTART_PARAM = "restart";
    private static final String PENDING_KEY = "RUNWAY_PENDING_SIGN_IN::";
    private static final String COOKIE_PREFIX = "runway_2f_";

    /**
     * What differs between the realms.
     *
     * @param loginPath   the sign-in page
     * @param target      where a completed sign-in goes
     * @param accountPath the Account screen, which shows new recovery codes
     * @param site        the site signed in to; {@code null} on the platform console, empty when none is bound
     * @param appName     how the console is called in the authenticator app
     * @param noticeName  how it is called in a notice: never by the request's host name, which its sender chooses
     * @param current     the account's record as stored now, if it may sign in here
     * @param account     where the account's second factor is kept
     */
    record RealmRules(String loginPath, String target, String accountPath, Supplier<Optional<String>> site,
                      Function<HttpServletRequest, String> appName, Supplier<String> noticeName,
                      Function<String, Optional<User>> current,
                      Function<User, AccountRef> account) {
    }

    private final RealmRules realm;
    private final Predicate<User> passwordRefused;
    private final SignInJournal journal;
    private final TwoFactorService twoFactor;
    private final SignInSettingsStore settings;
    private final LoginAttemptGate gate;
    private final SignInNotices notices;
    private final AuthenticationEventPublisher events;
    private final SecurityContextRepository contexts;
    private final CsrfTokenRepository csrf;

    /** @param passwordRefused whether this console no longer takes the account's password, right as it is */
    SecondFactorSignIn(RealmRules realm, Predicate<User> passwordRefused, SignInJournal journal, TwoFactorService twoFactor, SignInSettingsStore settings,
                       LoginAttemptGate gate, SignInNotices notices, AuthenticationEventPublisher events, SecurityContextRepository contexts,
                       CsrfTokenRepository csrf) {
        this.realm = realm;
        this.passwordRefused = passwordRefused;
        this.journal = journal;
        this.twoFactor = twoFactor;
        this.settings = settings;
        this.gate = gate;
        this.notices = notices;
        this.events = events;
        this.contexts = contexts;
        this.csrf = csrf;
    }

    /** The id of the enrolment of a signed-in account ({@link AccountStateFilter}). */
    String enrolmentId(RunwayUserDetails principal) {
        return twoFactor.enrolmentId(realm.account().apply(principal.user()));
    }

    // ---- the password step ------------------------------------------------------------------------------------

    /** {@code password}, with the accounts that need a code held back. */
    AuthenticationProvider provider(AuthenticationProvider password) {
        return new AuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication typed) throws AuthenticationException {
                Authentication checked = password.authenticate(typed);
                if (checked != null && checked.getPrincipal() instanceof RunwayUserDetails details) {
                    if (refused(details.user())) { // like a wrong one, so that the answer tells nothing
                        throw new BadCredentialsException("this console asks for single sign-on");
                    }
                    if (needsMore(details.user(), false)) {
                        throw new SecondFactorRequiredException(details.user());
                    }
                }
                return checked;
            }

            @Override
            public boolean supports(Class<?> type) {
                return password.supports(type);
            }
        };
    }

    /** @throws SecondFactorUnknownException when a file the answer depends on cannot be read */
    private boolean refused(User user) {
        try {
            return passwordRefused.test(user);
        } catch (UncheckedIOException unreadable) {
            log.error("the sign-in of '{}' was refused: what it depends on cannot be read", user.username(), unreadable);
            throw new SecondFactorUnknownException(unreadable);
        }
    }

    /** @param checkedElsewhere whether the provider asked for a second factor, which is enough where one is required */
    private boolean needsMore(User user, boolean checkedElsewhere) {
        try {
            if (twoFactor.status(realm.account().apply(user)).isPresent()) {
                return true;
            }
            if (checkedElsewhere || !required()) {
                return false;
            }
            if (!twoFactor.available()) {
                log.warn("'{}' signed in without the second factor this console requires: runway.security.secret-key is "
                        + "not configured, so none can be set up", user.username());
                return false;
            }
            return true;
        } catch (RuntimeException unreadable) {
            log.error("the sign-in of '{}' was refused: its second factor cannot be read", user.username(), unreadable);
            throw new SecondFactorUnknownException(unreadable);
        }
    }

    private boolean required() {
        Optional<String> site = realm.site() == null ? Optional.empty() : realm.site().get();
        return site.map(settings::requiredOn).orElseGet(() -> realm.site() == null && settings.platform().required());
    }

    private int rememberDays() {
        if (realm.site() == null) {
            return settings.platform().days();
        }
        return realm.site().get().map(id -> settings.site(id).days()).orElse(0);
    }

    /**
     * @param captchaCookie gives the browser the protection module's "remember this device" cookie when it was asked for;
     *                      it skips only the CAPTCHA, which was solved with the password
     */
    AuthenticationFailureHandler failureHandler(ResponseStep captchaCookie) {
        AuthenticationFailureHandler refused =
                new SimpleUrlAuthenticationFailureHandler(realm.loginPath() + "?error");
        return (request, response, problem) -> {
            if (problem instanceof SecondFactorUnknownException) {
                response.sendRedirect(realm.loginPath() + "?unavailable");
            } else if (problem instanceof SecondFactorRequiredException needed) {
                captchaCookie.apply(request, response);
                askForMore(request, response, needed.user(), null);
            } else {
                refused.onAuthenticationFailure(request, response, problem);
            }
        };
    }

    @FunctionalInterface
    interface ResponseStep {
        void apply(HttpServletRequest request, HttpServletResponse response);
    }

    /**
     * Goes on after a provider said who is signing in, as after a right password: to the code when the account needs one,
     * otherwise into the console.
     */
    void afterProvider(HttpServletRequest request, HttpServletResponse response, User user, SsoSession sso,
                       boolean checkedElsewhere) throws IOException {
        boolean more;
        try {
            more = needsMore(user, checkedElsewhere);
        } catch (SecondFactorUnknownException unreadable) {
            response.sendRedirect(realm.loginPath() + "?unavailable");
            return;
        }
        if (more) {
            askForMore(request, response, user, sso);
        } else {
            complete(request, response, user, sso, false, false);
            response.sendRedirect(realm.target());
        }
    }

    private void askForMore(HttpServletRequest request, HttpServletResponse response, User user, SsoSession sso)
            throws IOException {
        AccountRef account = realm.account().apply(user);
        boolean enrolled;
        try {
            enrolled = twoFactor.status(account).isPresent();
            if (enrolled && twoFactor.remembered(account, console(), user.passwordHash(), cookie(request), rememberDays())) {
                complete(request, response, user, sso, false, false);
                response.sendRedirect(realm.target());
                return;
            }
        } catch (UncheckedIOException unreadable) {
            log.error("the sign-in of '{}' was refused: its second factor cannot be read", user.username(), unreadable);
            response.sendRedirect(realm.loginPath() + "?unavailable");
            return;
        }
        request.getSession(true);
        request.changeSessionId();
        keep(request, new PendingSignIn(user.principalId(), user.passwordHash(), System.currentTimeMillis(), 0,
                enrolled ? null : twoFactor.newSealedSecret(), sso));
        journal.record(user.username(), enrolled ? "login.code-asked" : "login.two-factor-setup-asked",
                (sso == null ? "" : "provider=" + sso.providerId() + " ") + ip(request));
        response.sendRedirect(realm.loginPath());
    }

    // ---- the code step ----------------------------------------------------------------------------------------

    void handle(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!RequestPaths.eitherMatches(request, realm.loginPath()::equals)) {
            chain.doFilter(request, response);
            return;
        }
        PendingSignIn pending = pending(request);
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            if (pending != null) {
                prompt(pending).ifPresent(prompt -> request.setAttribute(SignInPrompt.ATTRIBUTE, prompt.apply(request)));
            }
            chain.doFilter(request, response);
            return;
        }
        String code = request.getParameter(CODE_PARAM);
        if (code == null && request.getParameter(RESTART_PARAM) == null) {
            drop(request); // a password again: whatever was half done is over
            chain.doFilter(request, response);
        } else if (code == null) {
            drop(request);
            response.sendRedirect(realm.loginPath());
        } else if (pending == null) {
            response.sendRedirect(realm.loginPath() + "?expired");
        } else if (gate.isLocked(ClientIp.of(request))) {
            response.sendRedirect(realm.loginPath() + "?locked");
        } else {
            check(request, response, pending, code);
        }
    }

    private void check(HttpServletRequest request, HttpServletResponse response, PendingSignIn pending, String code)
            throws IOException {
        User user;
        try {
            user = stillTheSame(pending).filter(now -> pending.sso() != null || !refused(now)).orElse(null);
        } catch (SecondFactorUnknownException unreadable) {
            response.sendRedirect(realm.loginPath() + "?unavailable");
            return;
        }
        if (user == null) {
            drop(request);
            response.sendRedirect(realm.loginPath() + "?expired");
            return;
        }
        try {
            if (pending.settingUp()) {
                setUp(request, response, pending, user, code);
                return;
            }
            TwoFactorService.Outcome outcome = twoFactor.verify(realm.account().apply(user), code);
            switch (outcome.result()) {
                case ACCEPTED, RECOVERY_USED -> {
                    if (outcome.result() == TwoFactorService.Result.RECOVERY_USED) {
                        journal.record(user.username(), "login.recovery-code-used",
                                "left=" + outcome.recoveryLeft() + " " + ip(request));
                    }
                    complete(request, response, user, pending.sso(), true, request.getParameter(REMEMBER_PARAM) != null);
                    response.sendRedirect(realm.target());
                }
                case NOT_ENROLLED -> { // removed by an administrator since the password: start again
                    drop(request);
                    response.sendRedirect(realm.loginPath() + "?expired");
                }
                case UNREADABLE -> response.sendRedirect(realm.loginPath() + "?code=unreadable");
                case REFUSED -> response.sendRedirect(realm.loginPath() + "?code=refused");
                case WRONG -> wrong(request, response, pending, user, outcome);
            }
        } catch (UncheckedIOException unreadable) { // or another node holds the file
            log.error("the code of '{}' could not be checked", user.username(), unreadable);
            response.sendRedirect(realm.loginPath() + "?unavailable");
        }
    }

    private void wrong(HttpServletRequest request, HttpServletResponse response, PendingSignIn pending, User user,
                       TwoFactorService.Outcome outcome) throws IOException {
        boolean over = pending(request) == null;
        if (over && !outcome.counted()) { // sent twice: the other request has just completed this sign-in with the same code
            response.sendRedirect(realm.target());
            return;
        }
        if (outcome.counted()) { // whatever became of the pending sign-in: its owner can end it, to hide a guess
            events.publishAuthenticationFailure(new BadCredentialsException("wrong two-factor code"),
                    authenticated(request, user, null)); // counts against the address and is journaled like a wrong password
        }
        if (outcome.refusalBegan()) {
            journal.record(user.username(), "login.codes-refused", ip(request));
            notices.tell(user, SignInNotices.Kind.GUESSING, realm.noticeName().get(),
                    LocaleContextHolder.getLocale());
        }
        PendingSignIn next = pending.oneMoreWrong();
        if (over || next.wrong() >= PendingSignIn.MAX_WRONG) {
            drop(request);
            response.sendRedirect(realm.loginPath() + "?expired");
            return;
        }
        keep(request, next);
        response.sendRedirect(realm.loginPath() + "?code=wrong");
    }

    private void setUp(HttpServletRequest request, HttpServletResponse response, PendingSignIn pending, User user,
                       String code) throws IOException {
        Optional<List<String>> codes;
        try {
            codes = twoFactor.enable(realm.account().apply(user), twoFactor.unseal(pending.setupSecret()), code);
        } catch (IllegalStateException doneElsewhere) { // set up in another window meanwhile
            drop(request);
            response.sendRedirect(realm.loginPath() + "?expired");
            return;
        }
        if (codes.isEmpty()) {
            response.sendRedirect(realm.loginPath() + "?code=wrong");
            return;
        }
        journal.record(user.username(), "account.two-factor-on", ip(request));
        notices.tell(user, SignInNotices.Kind.TURNED_ON, realm.noticeName().get(), LocaleContextHolder.getLocale());
        NewRecoveryCodes.keep(request, twoFactor, realm.account().apply(user), codes.get());
        complete(request, response, user, pending.sso(), true, request.getParameter(REMEMBER_PARAM) != null);
        response.sendRedirect(realm.accountPath() + "#two-factor"); // the recovery codes are there
    }

    /** Tells the account's owner by mail, naming this console. */
    void tell(User user, SignInNotices.Kind kind) {
        notices.tell(user, kind, realm.noticeName().get(), LocaleContextHolder.getLocale());
    }

    // ---- shared -----------------------------------------------------------------------------------------------

    /** Signs {@code user} in, as Spring Security's own form login does after the password. */
    private void complete(HttpServletRequest request, HttpServletResponse response, User user, SsoSession sso,
                          boolean codeGiven, boolean remember) {
        request.getSession(true);
        request.changeSessionId();
        drop(request);
        UsernamePasswordAuthenticationToken authentication = authenticated(request, user, sso);
        new CsrfAuthenticationStrategy(csrf).onAuthentication(authentication, request, response);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        events.publishAuthenticationSuccess(authentication);
        String secondFactorId = ((RunwayUserDetails) authentication.getPrincipal()).secondFactorId();
        if (codeGiven) {
            RecentConfirmation.record(request, secondFactorId);
        } else {
            RecentConfirmation.clear(request, secondFactorId);
        }
        int days = rememberDays();
        if (remember && days > 0) {
            rememberBrowser(request, response, user, days);
        }
    }

    /**
     * Never stops a sign-in that is complete: without it the browser is asked again next time. {@code Lax}, because the browser
     * comes back from a provider's page; it counts only once the password or the provider has proved the account.
     */
    private void rememberBrowser(HttpServletRequest request, HttpServletResponse response, User user, int days) {
        try {
            twoFactor.remember(realm.account().apply(user), console(), user.passwordHash())
                    .ifPresent(token -> response.addHeader(HttpHeaders.SET_COOKIE,
                            ResponseCookie.from(cookieName(), token).path("/").httpOnly(true).secure(request.isSecure())
                                    .sameSite("Lax").maxAge(Duration.ofDays(days)).build().toString()));
        } catch (RuntimeException failed) {
            log.warn("a browser of '{}' could not be remembered: {}", user.username(), failed.toString());
        }
    }

    /** Under the enrolment as it is now: when it changes, {@link AccountStateFilter} ends the session. */
    private UsernamePasswordAuthenticationToken authenticated(HttpServletRequest request, User user, SsoSession sso) {
        RunwayUserDetails details =
                new RunwayUserDetails(user, twoFactor.enrolmentId(realm.account().apply(user)), sso);
        UsernamePasswordAuthenticationToken token =
                UsernamePasswordAuthenticationToken.authenticated(details, null, details.getAuthorities());
        token.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        return token;
    }

    private Optional<Function<HttpServletRequest, SignInPrompt>> prompt(PendingSignIn pending) {
        return stillTheSame(pending).map(user -> request -> new SignInPrompt(user.username(),
                pending.settingUp() ? twoFactor.setup(realm.appName().apply(request), user.username(),
                        twoFactor.unseal(pending.setupSecret())) : null, rememberDays()));
    }

    /** The account, provided it may still sign in here with the password it gave. */
    private Optional<User> stillTheSame(PendingSignIn pending) {
        return realm.current().apply(pending.principalId())
                .filter(user -> user.enabled() && user.passwordHash().equals(pending.passwordHash()));
    }

    private PendingSignIn pending(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null || !(session.getAttribute(pendingKey()) instanceof PendingSignIn pending)) {
            return null;
        }
        if (!pending.aliveAt(System.currentTimeMillis())) {
            session.removeAttribute(pendingKey());
            return null;
        }
        return pending;
    }

    private void keep(HttpServletRequest request, PendingSignIn pending) {
        request.getSession(true).setAttribute(pendingKey(), pending);
    }

    private void drop(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.removeAttribute(pendingKey());
        }
    }

    /** The console a pending sign-in and a remembered browser belong to; no other one honours them. */
    private String console() {
        return realm.site() == null ? "app" : "site_" + realm.site().get().orElse("");
    }

    private String pendingKey() {
        return PENDING_KEY + console();
    }

    private String cookieName() {
        return COOKIE_PREFIX + console();
    }

    private String cookie(HttpServletRequest request) {
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if (cookieName().equals(cookie.getName())) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }

    private static String ip(HttpServletRequest request) {
        String ip = ClientIp.of(request);
        return ip == null ? "" : "ip=" + ip;
    }
}
