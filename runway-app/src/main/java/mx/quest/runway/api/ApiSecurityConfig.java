package mx.quest.runway.api;

import mx.quest.runway.api.token.ApiTokenFilter;
import mx.quest.runway.api.token.ApiTokenVerifier;
import mx.quest.runway.authz.AuthzStoreIntegrity;
import mx.quest.runway.security.SecurityHeaders;
import mx.quest.runway.site.SiteResolver;
import mx.quest.runway.web.ConsoleHostFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import mx.quest.runway.web.RequestPaths;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;

/**
 * The admin API's security chain, the fourth beside the wizard, application and tenant chains. It owns {@code /__api/**} and nothing else, and is consulted before the application chain.
 *
 * <ul>
 *   <li><b>Stateless.</b> No session is created or read and no security context is stored between requests: every
 *       call authenticates with its own {@code Authorization: Bearer} token. Cookies are ignored, so a signed-in
 *       browser cannot drive the API, which is why CSRF protection has nothing to protect here and is off.</li>
 *   <li><b>Problem documents.</b> An unauthenticated call is {@code 401 auth.required} (with
 *       {@code WWW-Authenticate: Bearer}), a refused one {@code 403 auth.forbidden}; never a redirect to a sign-in
 *       page.</li>
 *   <li><b>No Spring Security authentication events.</b> The token filter sets the context itself, so API traffic
 *       never touches the console's login lockout or login audit lines.</li>
 * </ul>
 *
 * <p>{@link ApiTokenFilter} authenticates the call; without a valid token every call is refused: the chain fails
 * closed.
 */
@Configuration(proxyBeanMethods = false)
public class ApiSecurityConfig {

    /** Consulted before the application chain ({@code @Order(1)}); the wizard chain, when present, still wins. */
    public static final int ORDER = 0;

    @Bean
    @Order(ORDER)
    public SecurityFilterChain apiChain(HttpSecurity http, RunwayApiProperties properties,
                                        ApiTokenVerifier verifier, SiteResolver sites,
                                        AuthzStoreIntegrity integrity,
                                        FilterRegistrationBean<ConsoleHostFilter> consoleHost) throws Exception {
        http.securityMatcher(ApiPaths.PREFIX, ApiPaths.PREFIX + "/**")
                // The host rule and the bearer token, before anything reads the body.
                .addFilterBefore(new ApiTokenFilter(verifier, sites, integrity,
                        host -> consoleHost.getFilter().allowsConsoleOn(host)), AuthorizationFilter.class)
                // Every body is held to runway.api.max-json-bytes, except upload chunks (their own caps).
                .addFilterBefore(new ApiBodyLimitFilter(properties.getMaxJsonBytes(), ApiUploads::isChunk),
                        AuthorizationFilter.class)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .securityContext(context -> context.securityContextRepository(
                        new RequestAttributeSecurityContextRepository()))
                .requestCache(cache -> cache.disable())
                .csrf(csrf -> csrf.disable())
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .logout(logout -> logout.disable())
                .rememberMe(remember -> remember.disable())
                .authorizeHttpRequests(authorize -> authorize.anyRequest().authenticated())
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, ex) -> {
                            response.setHeader("WWW-Authenticate", "Bearer realm=\"runway\"");
                            ApiProblems.write(response, ApiProblem.of(HttpStatus.UNAUTHORIZED, "auth.required",
                                    "This call needs an API token in the header 'Authorization: Bearer rwt_…'. "
                                            + "Tokens are issued in the console under Settings → API tokens.",
                                    RequestPaths.normalized(request)));
                        })
                        .accessDeniedHandler((request, response, ex) ->
                                ApiProblems.write(response, ApiProblem.of(HttpStatus.FORBIDDEN, "auth.forbidden",
                                        "This token may not make this call.", RequestPaths.normalized(request)))))
                .headers(SecurityHeaders.baseline());
        return http.build();
    }
}
