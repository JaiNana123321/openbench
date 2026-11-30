package edu.cwru.openbench.showcase;

import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Stops the start-up when {@code showcase} is active without {@code demo}: the showcase world acts
 * as the demo Members and books the demo Resources, which exist only in the demo seeds.
 */
@Component
@Profile("showcase")
class ShowcaseProfileCheck {

    static final String MESSAGE = "The profile 'showcase' needs the profile 'demo': activate both, as in "
            + "--spring.profiles.active=demo,showcase (scripts/demo-reset.sh --showcase).";

    ShowcaseProfileCheck(Environment environment) {
        if (!environment.acceptsProfiles(Profiles.of("demo"))) {
            throw new IllegalStateException(MESSAGE);
        }
    }
}
