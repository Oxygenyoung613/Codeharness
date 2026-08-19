package com.paicli.workflow.model;

import com.paicli.workflow.gate.GatePolicy;

import java.util.List;

public record StepDefinition(
        String id,
        String name,
        List<String> dependsOn,
        StepKind kind,
        StepAction action,
        RetryPolicy retry,
        GatePolicy gate
) {
    public StepDefinition {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("step id cannot be blank");
        }
        name = name == null || name.isBlank() ? id : name;
        dependsOn = dependsOn == null ? List.of() : List.copyOf(dependsOn);
        kind = kind == null ? StepKind.WORKSPACE_MUTATION : kind;
        action = action == null ? new StepAction(StepAction.ActionType.NOOP, "", List.of()) : action;
        retry = retry == null ? RetryPolicy.none() : retry;
        gate = gate == null ? GatePolicy.manualReview() : gate;
    }
}
