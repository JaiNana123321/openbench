package edu.cwru.openbench.members;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** First-start credentials only; deliberately excludes the password from its printed form. */
@ConfigurationProperties("openbench.initial-admin")
record InitialAdminProperties(String username, String password,
        @DefaultValue("Administration") String team,
        @DefaultValue("Administrator") String name, String email) {

    String memberEmail() {
        return email == null ? username.trim() + "@localhost" : email;
    }

    @Override
    public String toString() {
        return "InitialAdminProperties[username=" + username + "]";
    }
}
