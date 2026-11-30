package edu.cwru.openbench.security;

import static org.assertj.core.api.Assertions.assertThat;

import edu.cwru.openbench.MovableClock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The counting rules of {@link SignInThrottle} with the default settings, without HTTP. */
class SignInThrottleRulesTest {

    private static final Instant START = Instant.parse("2026-12-02T15:00:00Z");

    private final MovableClock clock = new MovableClock(ZoneId.of("America/New_York"));
    private SignInThrottle throttle;

    @BeforeEach
    void defaults() {
        clock.set(START);
        throttle = new SignInThrottle(clock, 5, 5, Duration.ofMinutes(15), Duration.ofSeconds(30), Duration.ofMinutes(15));
    }

    @Test
    void throttlesAnAddressThatFailsForManyUsernames() {
        for (int i = 0; i < 5; i++) {
            throttle.failed("user-" + i, "203.0.113.9");
        }

        assertThat(throttle.waitBeforeAttempt("someone-else", "203.0.113.9")).contains(Duration.ofSeconds(30));
        assertThat(throttle.waitBeforeAttempt("someone-else", "203.0.113.10")).isEmpty();
    }

    @Test
    void keepsTheAddressCountAfterTheUsernameSucceeds() {
        for (int i = 0; i < 5; i++) {
            throttle.failed("alice", "203.0.113.9");
        }
        throttle.succeeded("alice");

        assertThat(throttle.waitBeforeAttempt("alice", "203.0.113.10")).isEmpty();
        assertThat(throttle.waitBeforeAttempt("alice", "203.0.113.9")).contains(Duration.ofSeconds(30));
    }

    @Test
    void doublesTheBackoffUpToFifteenMinutes() {
        for (int i = 0; i < 5; i++) {
            throttle.failed("alice", "a" + i);
        }
        Duration[] expected = {Duration.ofSeconds(30), Duration.ofSeconds(60), Duration.ofSeconds(120),
                Duration.ofSeconds(240), Duration.ofSeconds(480), Duration.ofMinutes(15), Duration.ofMinutes(15)};
        for (Duration backoff : expected) {
            assertThat(throttle.waitBeforeAttempt("alice", "b")).contains(backoff);
            clock.set(clock.instant().plus(Duration.ofSeconds(1)));
            throttle.failed("alice", "b" + backoff);
        }
    }

    @Test
    void forgetsFailuresOlderThanTheWindow() {
        for (int i = 0; i < 4; i++) {
            throttle.failed("alice", "a" + i);
        }
        clock.set(START.plus(Duration.ofMinutes(15)));
        throttle.failed("alice", "a");

        assertThat(throttle.waitBeforeAttempt("alice", "b")).isEmpty();
    }

    @Test
    void countsAMissingUsernameAsTheEmptyOne() {
        for (int i = 0; i < 5; i++) {
            throttle.failed(null, "a" + i);
        }

        assertThat(throttle.waitBeforeAttempt(null, "b")).isPresent();
        assertThat(throttle.waitBeforeAttempt("", "b")).isPresent();
    }

    @Test
    void sweepsOutKeysWhoseFailuresHaveLeftTheWindow() {
        throttle.failed("alice", "203.0.113.9");
        assertThat(throttle.size()).isEqualTo(2);

        clock.set(START.plus(Duration.ofMinutes(20)));
        throttle.failed("bob", "203.0.113.10");

        assertThat(throttle.size()).isEqualTo(2);
        assertThat(throttle.waitBeforeAttempt("alice", "203.0.113.9")).isEmpty();
    }

    @Test
    void keepsOnlyTheNewestFailuresOfAKey() {
        for (int i = 0; i < 100; i++) {
            throttle.failed("alice", "a" + i);
        }

        assertThat(throttle.waitBeforeAttempt("alice", "b")).contains(Duration.ofMinutes(15));
    }
}
