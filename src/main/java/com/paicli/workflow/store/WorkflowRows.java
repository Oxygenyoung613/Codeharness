package com.paicli.workflow.store;

import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.StepStatus;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.model.WorkflowStatus;

import java.time.Instant;

public final class WorkflowRows {
    private WorkflowRows() {
    }

    public record WorkflowRunRow(
            String id,
            String goal,
            String projectRoot,
            WorkflowDefinition definition,
            WorkflowStatus status,
            long version,
            String failureReason,
            Instant createdAt,
            Instant updatedAt,
            Instant finishedAt
    ) {
    }

    public record StepRow(
            String runId,
            String stepId,
            int ordinal,
            String name,
            StepKind kind,
            String specJson,
            StepStatus status,
            int attempt,
            int maxAttempts,
            long version,
            Instant nextRetryAt,
            String leaseOwner,
            Instant leaseUntil,
            String lastGateDecision,
            String lastGateFingerprint,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant finishedAt
    ) {
        public boolean leaseExpired(Instant now) {
            return leaseUntil == null || !leaseUntil.isAfter(now);
        }
    }

    public record StepAttemptRow(
            String runId,
            String stepId,
            int attempt,
            String preSnapshotCommit,
            String postSnapshotCommit,
            String executorResultJson,
            String error,
            Instant startedAt,
            Instant executionFinishedAt,
            Instant verificationFinishedAt
    ) {
    }

    public record TransitionEvent(
            long eventId,
            String idempotencyKey,
            String runId,
            String stepId,
            int attempt,
            StepStatus fromStatus,
            StepStatus toStatus,
            String reasonCode,
            String actorKind,
            String actorId,
            String payloadJson,
            Instant createdAt
    ) {
    }

    public record ApprovalRequestRow(
            String approvalId,
            String runId,
            String stepId,
            int attempt,
            String gateFingerprint,
            ApprovalStatus status,
            String summaryJson,
            String decidedBy,
            String decisionReason,
            Instant createdAt,
            Instant decidedAt
    ) {
    }

    /** Durable delivery state for an idempotent Runtime API workflow submission. */
    public record WorkflowOperationRow(
            String operationId,
            WorkflowOperationType operationType,
            String runId,
            String idempotencyKey,
            String requestSha256,
            WorkflowOperationStatus status,
            String errorCode,
            String errorMessage,
            Instant createdAt,
            Instant updatedAt,
            Instant startedAt,
            Instant finishedAt
    ) {
    }

    /** Persisted, reviewed server-owned plan. The frozen definition is immutable. */
    public record WorkflowPlanRow(
            String planId,
            String templateId,
            String goal,
            WorkflowDefinition definition,
            String definitionSha256,
            WorkflowPlanStatus status,
            String idempotencyKey,
            String requestSha256,
            String decidedBy,
            String decisionReason,
            String submittedRunId,
            Instant createdAt,
            Instant updatedAt,
            Instant decidedAt,
            Instant submittedAt
    ) {
    }

    public enum WorkflowOperationType {
        SUBMIT
    }

    public enum WorkflowOperationStatus {
        PENDING,
        RUNNING,
        COMPLETED,
        FAILED
    }

    public enum WorkflowPlanStatus {
        PENDING_REVIEW,
        APPROVED,
        REVISION_REQUESTED,
        REJECTED,
        SUBMITTED
    }

    public enum ApprovalStatus {
        PENDING,
        APPROVED,
        REJECTED,
        REVISION_REQUESTED,
        CANCELED
    }
}
