package com.paicli.workflow.model;

import java.time.Duration;
import java.util.List;

public record RetryPolicy(int maxAttempts, List<Long> backoffMillis) {
    public RetryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        backoffMillis = backoffMillis == null ? List.of() : List.copyOf(backoffMillis);
        if (backoffMillis.stream().anyMatch(value -> value == null || value < 0)) {
            throw new IllegalArgumentException("backoffMillis cannot contain negative values");
        }
    }

    public static RetryPolicy none() {
        return new RetryPolicy(1, List.of(0L));
    }

    public Duration backoffAfterAttempt(int attempt) {
        if (backoffMillis.isEmpty()) {
            return Duration.ZERO;
        }
        int index = Math.max(0, Math.min(attempt, backoffMillis.size() - 1));
        return Duration.ofMillis(backoffMillis.get(index));
    }
}
