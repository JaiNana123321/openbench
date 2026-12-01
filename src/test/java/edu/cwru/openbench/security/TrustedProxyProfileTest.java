package edu.cwru.openbench.security;

import static org.assertj.core.api.Assertions.assertThat;

import edu.cwru.openbench.TestData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "OPENBENCH_TRUSTED_PROXIES=127\\.0\\.0\\.1")
@ExtendWith(OutputCaptureExtension.class)
class TrustedProxyProfileTest extends ProxyProfileTest {

    @Test
    void trustsTheProxyForHstsCookiesSignInLimitsAndLogs(CapturedOutput output) throws Exception {
        var response = signedOut("203.0.113.7");
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Strict-Transport-Security"))
                .hasValueSatisfying(hsts -> assertThat(hsts).contains("max-age="));
        assertThat(cookie(response, "XSRF-TOKEN")).contains("; Secure");

        // nginx appends the real client address: a client-supplied prefix cannot evade its limit.
        failsSignIn("198.51.100.1, 203.0.113.7");
        failsSignIn("203.0.113.7");
        isThrottled("198.51.100.2, 203.0.113.7");
        failsSignIn("203.0.113.8");

        String username = createAMember();
        var signedIn = signIn("203.0.113.8", username, TestData.PASSWORD);
        assertThat(signedIn.statusCode()).isEqualTo(200);
        assertThat(signedIn.headers().firstValue("Strict-Transport-Security")).isPresent();
        assertThat(cookie(signedIn, "JSESSIONID"))
                .contains("; Secure").contains("; HttpOnly").contains("SameSite=Lax");
        assertThat(output).contains("remoteAddress=203.0.113.7 outcome=BAD_CREDENTIALS")
                .contains("remoteAddress=203.0.113.7 outcome=THROTTLED")
                .contains("username=" + username + " remoteAddress=203.0.113.8 outcome=SUCCESS");
    }
}
