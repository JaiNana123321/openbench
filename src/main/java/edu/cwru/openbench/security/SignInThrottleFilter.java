package edu.cwru.openbench.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses POST /api/login with 429 {@code SIGN_IN_THROTTLED} while {@link SignInThrottle} makes the
 * username or the remote address wait, before the password is checked, so a correct password is refused
 * too. Runs after the CSRF filter and before the login filter. Not a bean, so the servlet container
 * does not run it a second time outside Spring Security.
 */
final class SignInThrottleFilter extends OncePerRequestFilter {

    private final RequestMatcher login = PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/api/login");
    private final SignInThrottle throttle;
    private final SecurityProblems problems;

    SignInThrottleFilter(SignInThrottle throttle, SecurityProblems problems) {
        this.throttle = throttle;
        this.problems = problems;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !login.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String username = request.getParameter("username");
        Optional<Duration> wait = throttle.waitBeforeAttempt(username, request.getRemoteAddr());
        if (wait.isPresent()) {
            LoginHandler.logAttempt(request, username, "THROTTLED");
            problems.throttled(request, response, wait.get());
            return;
        }
        chain.doFilter(request, response);
    }
}
