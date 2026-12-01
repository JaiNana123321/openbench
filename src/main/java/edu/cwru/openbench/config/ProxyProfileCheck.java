package edu.cwru.openbench.config;

import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Requires an explicit trust boundary before the proxy profile can serve requests. */
@Component
@Profile("proxy")
class ProxyProfileCheck {

    static final String MESSAGE = "The profile 'proxy' requires OPENBENCH_TRUSTED_PROXIES: "
            + "a non-blank Java regular expression matching only the reverse proxy IP addresses.";

    ProxyProfileCheck(Environment environment) {
        String proxies = environment.getProperty("OPENBENCH_TRUSTED_PROXIES");
        if (proxies == null || proxies.isBlank()) {
            throw new IllegalStateException(MESSAGE);
        }
        // Tomcat also compiles this expression; reject malformed input with the variable's name.
        try {
            Pattern.compile(proxies);
        } catch (java.util.regex.PatternSyntaxException e) {
            throw new IllegalStateException(MESSAGE, e);
        }
    }
}
