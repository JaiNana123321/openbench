package edu.cwru.openbench.security;

import static edu.cwru.openbench.TestData.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import edu.cwru.openbench.PostgresTest;
import edu.cwru.openbench.TestData;
import edu.cwru.openbench.Verifies;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Repeated failed sign-ins through POST /api/login (issue #36). Each test signs in from a remote address
 * of its own, and the Clock stands still, so the waits are exact.
 */
@DisplayName("Sign-in throttling: 429 SIGN_IN_THROTTLED after five failures")
@Verifies("adm-signin-limit")
@ExtendWith(OutputCaptureExtension.class)
class SignInThrottleTest extends PostgresTest {

    private static final AtomicInteger ADDRESSES = new AtomicInteger();

    private String address;
    private String username;
    private Instant now;

    @BeforeEach
    void createAMemberAndStopTheClock() {
        address = "198.51.100." + ADDRESSES.incrementAndGet();
        username = unique("alice");
        testData().member(testData().team(unique("Platform")), username);
        now = movableClock.instant();
        movableClock.set(now);
    }

    @Test
    void refusesTheSixthAttemptAfterFiveFailures() throws Exception {
        failFiveTimes(username);

        signIn(username, "wrong")
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "30"))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("SIGN_IN_THROTTLED"))
                .andExpect(jsonPath("$.detail").value("Too many failed sign-ins. Try again in 30 seconds."))
                .andExpect(jsonPath("$.instance").value("/api/login"));
    }

    @Test
    void refusesACorrectPasswordDuringTheBackoffAndLogsIt(CapturedOutput output) throws Exception {
        failFiveTimes(username);

        signIn(username, TestData.PASSWORD).andExpect(status().isTooManyRequests());
        assertThat(output.getOut()).contains(
                "Sign-in attempt: username=" + username + " remoteAddress=" + address + " outcome=THROTTLED");

        movableClock.set(now.plusSeconds(29));
        signIn(username, TestData.PASSWORD)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.detail").value("Too many failed sign-ins. Try again in 1 second."));
        movableClock.set(now.plusSeconds(30));
        signIn(username, TestData.PASSWORD).andExpect(status().isOk());
    }

    @Test
    void doublesTheBackoffForEachFurtherFailure() throws Exception {
        failFiveTimes(username);
        movableClock.set(now.plusSeconds(30));

        signIn(username, "wrong").andExpect(status().isUnauthorized());
        signIn(username, "wrong")
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "60"));
    }

    @Test
    void clearsTheCountAfterASuccess() throws Exception {
        for (int i = 0; i < 4; i++) {
            signIn(username, "wrong").andExpect(status().isUnauthorized());
        }
        signIn(username, TestData.PASSWORD).andExpect(status().isOk());

        for (int i = 0; i < 4; i++) {
            signIn(username, "wrong").andExpect(status().isUnauthorized());
        }
        signIn(username, TestData.PASSWORD).andExpect(status().isOk());
    }

    @Test
    void leavesOtherUsernamesAlone() throws Exception {
        String other = unique("ben");
        testData().member(testData().team(unique("Research")), other);
        failFiveTimes(username);

        signIn(other, TestData.PASSWORD).andExpect(status().isOk());
        signIn(username, TestData.PASSWORD).andExpect(status().isTooManyRequests());
    }

    private void failFiveTimes(String username) throws Exception {
        for (int i = 0; i < 5; i++) {
            signIn(username, "wrong")
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("BAD_CREDENTIALS"));
        }
    }

    private ResultActions signIn(String username, String password) throws Exception {
        return mvc.perform(post("/api/login")
                .with(request -> {
                    request.setRemoteAddr(address);
                    return request;
                })
                .with(xsrf())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", username)
                .param("password", password));
    }
}
