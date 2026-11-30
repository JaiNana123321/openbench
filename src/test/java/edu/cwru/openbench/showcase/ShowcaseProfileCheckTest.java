package edu.cwru.openbench.showcase;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** The profile {@code showcase} only together with {@code demo} (issue #39). */
@DisplayName("The showcase profile needs the demo profile")
class ShowcaseProfileCheckTest {

    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(ShowcaseProfileCheck.class);

    @Test
    void failsTheStartUpWithoutDemo() {
        context.withPropertyValues("spring.profiles.active=showcase").run(started -> {
            assertThat(started).hasFailed();
            assertThat(started.getStartupFailure()).rootCause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage(ShowcaseProfileCheck.MESSAGE);
        });
    }

    @Test
    void startsWithDemo() {
        context.withPropertyValues("spring.profiles.active=demo,showcase")
                .run(started -> assertThat(started).hasNotFailed().hasSingleBean(ShowcaseProfileCheck.class));
    }

    @Test
    void isAbsentWithoutShowcase() {
        context.withPropertyValues("spring.profiles.active=demo")
                .run(started -> assertThat(started).hasNotFailed().doesNotHaveBean(ShowcaseProfileCheck.class));
    }
}
