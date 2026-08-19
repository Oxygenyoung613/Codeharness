package com.paicli.workflow.model;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;

public enum StepStatus {
    PENDING,
    READY,
    PREPARING,
    RUNNING,
    VERIFYING,
    RETRY_WAIT,
    WAITING_APPROVAL,
    RECOVERING,
    SUCCEEDED,
    FAILED,
    CANCELED;

    private static final Map<StepStatus, Set<StepStatus>> ALLOWED = allowedTransitions();

    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELED;
    }

    public boolean canTransitionTo(StepStatus target) {
        return target != null && ALLOWED.get(this).contains(target);
    }

    public void requireTransitionTo(StepStatus target) {
        if (!canTransitionTo(target)) {
            throw new IllegalStepTransitionException(this, target);
        }
    }

    private static Map<StepStatus, Set<StepStatus>> allowedTransitions() {
        Map<StepStatus, Set<StepStatus>> result = new EnumMap<>(StepStatus.class);
        result.put(PENDING, Set.of(READY, CANCELED));
        result.put(READY, Set.of(PREPARING, CANCELED));
        result.put(PREPARING, Set.of(RUNNING, READY, FAILED, CANCELED));
        result.put(RUNNING, Set.of(VERIFYING, RETRY_WAIT, RECOVERING, FAILED, CANCELED));
        result.put(VERIFYING, Set.of(SUCCEEDED, RETRY_WAIT, WAITING_APPROVAL, RECOVERING, FAILED, CANCELED));
        result.put(RETRY_WAIT, Set.of(READY, FAILED, CANCELED));
        result.put(WAITING_APPROVAL, Set.of(SUCCEEDED, RETRY_WAIT, FAILED, CANCELED));
        result.put(RECOVERING, Set.of(VERIFYING, RETRY_WAIT, WAITING_APPROVAL, FAILED, CANCELED));
        result.put(SUCCEEDED, Set.of());
        result.put(FAILED, Set.of());
        result.put(CANCELED, Set.of());
        return Map.copyOf(result);
    }
}
