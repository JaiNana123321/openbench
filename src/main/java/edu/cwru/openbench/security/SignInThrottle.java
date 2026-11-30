package edu.cwru.openbench.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Slows down password guessing on POST /api/login. Failed sign-ins are counted per username and per
 * remote address over a sliding window. Once a username or an address has {@code failures} of them
 * within the window, it must wait before its next attempt: the first backoff after the last failure,
 * doubled for each further failure, up to the longest backoff. A refused attempt is not checked and
 * does not count; a successful sign-in clears the username's count, not the address's.
 *
 * <p>The counts live in the memory of the one process (ADR-0005), so a restart clears them. Keys whose
 * newest failure has left the window carry no weight and are swept out at most once a minute, so the
 * map holds only the usernames and addresses that failed within the window.
 *
 * <p>Not an SRS requirement: issue #36, with the refusal 429 {@code SIGN_IN_THROTTLED}.
 */
@Component
class SignInThrottle {

    /** Failures kept per key beyond the threshold; the backoff has reached its cap long before. */
    private static final int KEPT_BEYOND_THRESHOLD = 32;

    private static final Duration SWEEP_INTERVAL = Duration.ofMinutes(1);

    private final Clock clock;
    private final int usernameFailures;
    private final int addressFailures;
    private final Duration window;
    private final Duration firstBackoff;
    private final Duration longestBackoff;

    /** The failure times of each key, oldest first, at most the threshold plus KEPT_BEYOND_THRESHOLD. */
    private final ConcurrentMap<String, List<Instant>> failuresByKey = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> lastSweep;

    SignInThrottle(Clock clock,
            @Value("${openbench.sign-in-throttle.username-failures}") int usernameFailures,
            @Value("${openbench.sign-in-throttle.address-failures}") int addressFailures,
            @Value("${openbench.sign-in-throttle.window}") Duration window,
            @Value("${openbench.sign-in-throttle.first-backoff}") Duration firstBackoff,
            @Value("${openbench.sign-in-throttle.longest-backoff}") Duration longestBackoff) {
        this.clock = clock;
        this.usernameFailures = usernameFailures;
        this.addressFailures = addressFailures;
        this.window = window;
        this.firstBackoff = firstBackoff;
        this.longestBackoff = longestBackoff;
        this.lastSweep = new AtomicReference<>(clock.instant());
    }

    /** How long an attempt for this username from this address must still wait; empty if it may go ahead. */
    Optional<Duration> waitBeforeAttempt(String username, String address) {
        Instant now = clock.instant();
        Duration wait = longer(
                waitFor(usernameKey(username), usernameFailures, now),
                waitFor(addressKey(address), addressFailures, now));
        return wait.isPositive() ? Optional.of(wait) : Optional.empty();
    }

    void failed(String username, String address) {
        Instant now = clock.instant();
        record(usernameKey(username), usernameFailures, now);
        record(addressKey(address), addressFailures, now);
        sweepIfDue(now);
    }

    void succeeded(String username) {
        failuresByKey.remove(usernameKey(username));
    }

    /** The number of usernames and addresses with failures held; for tests of the sweep. */
    int size() {
        return failuresByKey.size();
    }

    private Duration waitFor(String key, int threshold, Instant now) {
        List<Instant> failures = recent(failuresByKey.get(key), now);
        if (failures.size() < threshold) {
            return Duration.ZERO;
        }
        int doublings = Math.min(failures.size() - threshold, 30);
        Duration backoff = firstBackoff.multipliedBy(1L << doublings);
        if (backoff.compareTo(longestBackoff) > 0) {
            backoff = longestBackoff;
        }
        Instant until = failures.getLast().plus(backoff);
        return until.isAfter(now) ? Duration.between(now, until) : Duration.ZERO;
    }

    private void record(String key, int threshold, Instant now) {
        failuresByKey.compute(key, (k, held) -> {
            List<Instant> failures = new ArrayList<>(recent(held, now));
            failures.add(now);
            int kept = threshold + KEPT_BEYOND_THRESHOLD;
            return failures.size() > kept ? List.copyOf(failures.subList(failures.size() - kept, failures.size()))
                    : List.copyOf(failures);
        });
    }

    /** The failures still within the window. */
    private List<Instant> recent(List<Instant> failures, Instant now) {
        if (failures == null) {
            return List.of();
        }
        Instant start = now.minus(window);
        return failures.stream().filter(failure -> failure.isAfter(start)).toList();
    }

    private void sweepIfDue(Instant now) {
        Instant last = lastSweep.get();
        if (now.isBefore(last.plus(SWEEP_INTERVAL)) || !lastSweep.compareAndSet(last, now)) {
            return;
        }
        Instant start = now.minus(window);
        failuresByKey.entrySet().removeIf(entry -> !entry.getValue().getLast().isAfter(start));
    }

    private static Duration longer(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    private static String usernameKey(String username) {
        return "username:" + (username == null ? "" : username);
    }

    private static String addressKey(String address) {
        return "address:" + address;
    }
}
