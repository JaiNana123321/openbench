package edu.cwru.openbench.security;

import edu.cwru.openbench.common.Problems;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.session.SessionRegistryImpl;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.session.HttpSessionEventPublisher;
import org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Session login for the same-origin client (design Section 7, Authentication and Sessions).
 *
 * <ul>
 *   <li>POST /api/login (form fields {@code username}, {@code password}) answers 200 with the body of
 *       GET /api/me, or 401 {@code BAD_CREDENTIALS}; POST /api/logout answers 204. After repeated
 *       failures, it answers 429 {@code SIGN_IN_THROTTLED} for a while ({@link SignInThrottle}).
 *   <li>Everything under /api needs a signed-in Member: 401 {@code UNAUTHENTICATED}, never a redirect.
 *       Roles are checked by {@code @PreAuthorize} on the services (403 {@code FORBIDDEN}). The one
 *       exception is GET /api/demo/accounts under the profile {@code demo} (quick sign-in).
 *   <li>CSRF is cookie to header: script reads the cookie {@code XSRF-TOKEN} and sends it back in
 *       {@code X-XSRF-TOKEN} on every POST, PUT, and DELETE, the login included (403
 *       {@code CSRF_REJECTED} otherwise).
 *   <li>Paths outside /api are the client's and are open.
 *   <li>Deactivating a Member, granting or revoking a role, and moving a Member to another Team end
 *       the Member's sessions ({@link SessionExpiry}); the next call answers 401 {@code UNAUTHENTICATED}.
 *   <li>Every response carries {@link #CONTENT_SECURITY_POLICY} (Swagger UI's pages
 *       {@link #SWAGGER_UI_POLICY}), {@code Referrer-Policy: same-origin}, and
 *       {@link #PERMISSIONS_POLICY}, besides Spring Security's defaults ({@code X-Content-Type-Options},
 *       {@code X-Frame-Options}, {@code Cache-Control}, and on HTTPS {@code Strict-Transport-Security}).
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity
class SecurityConfig {

    /**
     * Scripts, styles, fonts, and calls only from this origin, and no framing. The Vite build has no
     * inline script or style element, so neither {@code 'unsafe-inline'} nor a nonce is needed. React's
     * {@code style} props (the bar widths of the Resource timeline) are set through the CSSOM
     * ({@code element.style}), which {@code style-src} does not govern, unlike a {@code style}
     * attribute in markup. The {@code data:} images are the icons Swagger UI draws.
     */
    static final String CONTENT_SECURITY_POLICY = "default-src 'self'; img-src 'self' data:; style-src 'self'; "
            + "frame-ancestors 'none'; object-src 'none'; base-uri 'self'";

    /**
     * The policy of Swagger UI's pages only: its bundle injects {@code <style>} elements at run time,
     * which Chrome blocks under {@link #CONTENT_SECURITY_POLICY}. Scripts stay same-origin. The prod
     * profile turns Swagger UI off.
     */
    static final String SWAGGER_UI_POLICY = "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; "
            + "frame-ancestors 'none'; object-src 'none'; base-uri 'self'";

    private static final RequestMatcher SWAGGER_UI = PathPatternRequestMatcher.withDefaults().matcher("/api/docs/swagger-ui/**");

    /** No page of OpenBench uses the camera, the microphone, or the location. */
    static final String PERMISSIONS_POLICY = "camera=(), microphone=(), geolocation=()";

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, LoginHandler login, SecurityProblems problems,
            SessionRegistry sessions, SignInThrottle throttle, Environment environment) throws Exception {
        // The quick sign-in's list of demo Members is open under the profile demo alone; elsewhere
        // the path is an unknown /api path like any other.
        boolean demo = environment.matchesProfiles("demo");
        return http
                // Repeated failed sign-ins wait before the next attempt (429 SIGN_IN_THROTTLED).
                .addFilterBefore(new SignInThrottleFilter(throttle, problems), UsernamePasswordAuthenticationFilter.class)
                .authorizeHttpRequests(requests -> {
                    if (demo) {
                        requests.requestMatchers(HttpMethod.GET, "/api/demo/accounts").permitAll();
                    }
                    requests.requestMatchers("/api/**").authenticated()
                            .anyRequest().permitAll();
                })
                .formLogin(form -> form
                        // The client's sign-in route; naming it also turns off Spring's generated page.
                        .loginPage("/login")
                        .loginProcessingUrl("/api/login")
                        .successHandler(login)
                        .failureHandler(login))
                .logout(logout -> logout
                        .logoutUrl("/api/logout")
                        .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)))
                .csrf(csrf -> csrf
                        .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                        .csrfTokenRequestHandler(new SinglePageAppCsrfTokenRequestHandler()))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(problems)
                        .accessDeniedHandler(problems))
                // Every session is registered, so SessionExpiry can end a Member's sessions when an
                // Administrator changes them; the next call of an ended session answers 401.
                .sessionManagement(session -> session
                        .maximumSessions(-1)
                        .sessionRegistry(sessions)
                        .expiredSessionStrategy(event -> problems.write(event.getRequest(), event.getResponse(),
                                Problems.of(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                                        "Your session has ended. Sign in to continue."))))
                // A 401 answers the call; there is no page to return to after signing in.
                .requestCache(cache -> cache.requestCache(new NullRequestCache()))
                .headers(headers -> headers
                        .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(new NegatedRequestMatcher(SWAGGER_UI),
                                new ContentSecurityPolicyHeaderWriter(CONTENT_SECURITY_POLICY)))
                        .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(SWAGGER_UI,
                                new ContentSecurityPolicyHeaderWriter(SWAGGER_UI_POLICY)))
                        .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.SAME_ORIGIN))
                        .permissionsPolicyHeader(permissions -> permissions.policy(PERMISSIONS_POLICY)))
                .build();
    }

    /** The open sessions by Member, kept in the memory of the one process like the sessions themselves. */
    @Bean
    SessionRegistry sessionRegistry() {
        return new SessionRegistryImpl();
    }

    /** Tells the session registry when the servlet container ends a session (sign-out, 12 hours idle). */
    @Bean
    HttpSessionEventPublisher httpSessionEventPublisher() {
        return new HttpSessionEventPublisher();
    }

    /** bcrypt, stored with its algorithm id ({@code {bcrypt}...}) so it can be upgraded later. */
    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    /** Lets a controller method declare an {@code Actor} parameter to receive the caller. */
    @Bean
    WebMvcConfigurer actorArgument() {
        return new WebMvcConfigurer() {
            @Override
            public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
                resolvers.add(new ActorArgumentResolver());
            }
        };
    }
}
