package edu.cwru.openbench.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "OPENBENCH_TRUSTED_PROXIES=192[.]0[.]2[.]10")
@ExtendWith(OutputCaptureExtension.class)
class UntrustedProxyProfileTest extends ProxyProfileTest {

    @Test
    void ignoresUntrustedHeadersForHstsSignInLimitsAndLogs(CapturedOutput output) throws Exception {
        var response = signedOut("203.0.113.7");
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("Strict-Transport-Security")).isEmpty();

        failsSignIn("203.0.113.7");
        failsSignIn("203.0.113.8");
        isThrottled("203.0.113.9");
        assertThat(output).contains("remoteAddress=127.0.0.1 outcome=BAD_CREDENTIALS")
                .contains("remoteAddress=127.0.0.1 outcome=THROTTLED")
                .doesNotContain("remoteAddress=203.0.113.");
    }
}
