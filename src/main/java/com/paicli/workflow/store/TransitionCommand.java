package com.paicli.workflow.store;

import com.paicli.workflow.model.StepStatus;

import java.time.Instant;

public record TransitionCommand(
        String runId,
        String stepId,
        StepStatus toStatus,
        String reasonCode,
        String actorKind,
        String actorId,
        String payloadJson,
        String idempotencyKey,
        Instant nextRetryAt,
        String leaseOwner,
        Instant leaseUntil,
        String lastError
) {
    public TransitionCommand {
        if (runId == null || stepId == null || toStatus == null || reasonCode == null || reasonCode.isBlank()) {
            throw new IllegalArgumentException("transition requires run, step, target and reason");
        }
        actorKind = actorKind == null || actorKind.isBlank() ? "ENGINE" : actorKind;
        payloadJson = payloadJson == null || payloadJson.isBlank() ? "{}" : payloadJson;
    }

    public static TransitionCommand of(String runId, String stepId, StepStatus target, String reasonCode) {
        return new TransitionCommand(runId, stepId, target, reasonCode, "ENGINE", null,
                "{}", null, null, null, null, null);
    }

    public TransitionCommand withActor(String kind, String id) {
        return new TransitionCommand(runId, stepId, toStatus, reasonCode, kind, id, payloadJson,
                idempotencyKey, nextRetryAt, leaseOwner, leaseUntil, lastError);
    }

    public TransitionCommand withLease(String owner, Instant until) {
        return new TransitionCommand(runId, stepId, toStatus, reasonCode, actorKind, actorId, payloadJson,
                idempotencyKey, nextRetryAt, owner, until, lastError);
    }

    public TransitionCommand withRetryAt(Instant retryAt, String error) {
        return new TransitionCommand(runId, stepId, toStatus, reasonCode, actorKind, actorId, payloadJson,
                idempotencyKey, retryAt, null, null, error);
    }
}
