package edu.cwru.openbench.security;

import static edu.cwru.openbench.TestData.unique;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.cwru.openbench.PostgresTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

/** The browser security headers on the client's pages and on the API. */
@DisplayName("Security headers: Content-Security-Policy, Referrer-Policy, Permissions-Policy")
class SecurityHeadersTest extends PostgresTest {

    @Test
    void sendsThemOnAClientPage() throws Exception {
        // The client's routes serve index.html; the headers come from the security filters either way.
        expectTheHeaders(mvc.perform(get("/login")));
    }

    @Test
    void sendsThemOnAnApiResponse() throws Exception {
        String username = unique("alice");
        testData().member(testData().team(unique("Platform")), username);

        expectTheHeaders(mvc.perform(get("/api/me").with(signedInAs(username))).andExpect(status().isOk()));
        expectTheHeaders(mvc.perform(get("/api/me")).andExpect(status().isUnauthorized()));
    }

    @Test
    void relaxesOnlyTheStylesOfSwaggerUi() throws Exception {
        String username = unique("alice");
        testData().member(testData().team(unique("Platform")), username);

        mvc.perform(get("/api/docs/swagger-ui/index.html").with(signedInAs(username)))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy",
                        "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; "
                                + "frame-ancestors 'none'; object-src 'none'; base-uri 'self'"))
                .andExpect(header().string("Referrer-Policy", "same-origin"));
    }

    private static void expectTheHeaders(ResultActions response) throws Exception {
        response
                .andExpect(header().string("Content-Security-Policy",
                        "default-src 'self'; img-src 'self' data:; style-src 'self'; frame-ancestors 'none'; "
                                + "object-src 'none'; base-uri 'self'"))
                .andExpect(header().string("Referrer-Policy", "same-origin"))
                .andExpect(header().string("Permissions-Policy", "camera=(), microphone=(), geolocation=()"))
                // Spring Security's defaults stay.
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"));
    }
}
