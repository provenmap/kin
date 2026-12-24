package com.provenmap.durableagents.agent;

import java.time.Duration;

/** Attempts and exponential backoff for model or tool failures that are worth retrying. */
public record RetryPolicy(int maxAttempts, Duration initialBackoff, Duration maxBackoff) {

    public static final RetryPolicy DEFAULT = new RetryPolicy(3, Duration.ofMillis(500), Duration.ofSeconds(10));
    public static final RetryPolicy NONE = new RetryPolicy(1, Duration.ZERO, Duration.ZERO);

    /** The wait before attempt number {@code nextAttempt} (1-based: the second attempt is 1). */
    public Duration backoff(int nextAttempt) {
        long ms = initialBackoff.toMillis() * (1L << Math.min(20, Math.max(0, nextAttempt - 1)));
        return Duration.ofMillis(Math.min(ms, maxBackoff.toMillis()));
    }
}
