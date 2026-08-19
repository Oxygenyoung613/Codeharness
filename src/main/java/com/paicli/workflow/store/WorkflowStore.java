package com.paicli.workflow.store;

import com.paicli.workflow.artifact.ArtifactEnvelope;
import com.paicli.workflow.gate.GateDecision;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.WorkflowStatus;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.store.WorkflowRows.ApprovalRequestRow;
import com.paicli.workflow.store.WorkflowRows.ApprovalStatus;
import com.paicli.workflow.store.WorkflowRows.StepAttemptRow;
import com.paicli.workflow.store.WorkflowRows.StepRow;
import com.paicli.workflow.store.WorkflowRows.TransitionEvent;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationStatus;
import com.paicli.workflow.store.WorkflowRows.WorkflowPlanRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowPlanStatus;
import com.paicli.workflow.store.WorkflowRows.WorkflowRunRow;

import java.io.Closeable;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface WorkflowStore extends Closeable {
    WorkflowRunRow createRun(WorkflowDefinition definition);

    /**
     * Atomically persists a run and the HTTP idempotency record that created it.
     * A matching key/hash returns the original run; a matching key with another
     * hash fails rather than silently executing a different request.
     */
    WorkflowSubmission createRunIdempotently(WorkflowDefinition definition, String idempotencyKey,
                                              String requestSha256);

    Optional<WorkflowRunRow> findRun(String runId);

    List<WorkflowRunRow> listRuns(int limit);

    /**
     * Stable, keyset-paginated workflow listing. The cursor is the last run id
     * returned by the prior page; callers must not treat it as a user supplied
     * workflow definition field.
     */
    default List<WorkflowRunRow> listRuns(WorkflowStatus status, String cursor, int limit) {
        return listRuns(limit);
    }

    List<WorkflowRunRow> listActiveRuns(int limit);

    /** Keyset-paginated non-terminal work used by the durable dispatcher scan. */
    default List<WorkflowRunRow> listActiveRuns(String cursor, int limit) {
        return listActiveRuns(limit);
    }

    Optional<StepRow> findStep(String runId, String stepId);

    Optional<StepAttemptRow> findAttempt(String runId, String stepId, int attempt);

    List<StepRow> listSteps(String runId);

    List<TransitionEvent> listEvents(String runId, String stepId);

    List<TransitionEvent> listEvents(String runId, long afterEventId, int limit);

    StepRow transition(TransitionCommand command);

    List<StepRow> promoteReadySteps(String runId);

    Optional<StepRow> claimReadyStep(String runId, String ownerId, Duration leaseDuration);

    StepRow startAttempt(String runId, String stepId, String preSnapshotCommit, String ownerId);

    StepRow finishExecution(String runId, String stepId, int attempt, String executorResultJson,
                            String postSnapshotCommit, ArtifactEnvelope<?> diffArtifact);

    default StepRow finishExecution(String runId, String stepId, int attempt, String executorResultJson,
                                    String postSnapshotCommit, ArtifactEnvelope<?> diffArtifact,
                                    ArtifactEnvelope<?> executionResultArtifact) {
        StepRow row = finishExecution(runId, stepId, attempt, executorResultJson,
                postSnapshotCommit, diffArtifact);
        if (executionResultArtifact != null) {
            appendArtifacts(List.of(executionResultArtifact));
        }
        return row;
    }

    StepRow finishRecovery(String runId, String stepId, int attempt, String postSnapshotCommit,
                           ArtifactEnvelope<?> diffArtifact);

    void appendArtifacts(List<ArtifactEnvelope<?>> artifacts);

    List<ArtifactEnvelope<?>> listArtifacts(String runId, String stepId, int attempt);

    /** Bounded artifact read for untrusted HTTP response generation. */
    default List<ArtifactEnvelope<?>> listArtifacts(String runId, String stepId, int attempt, int limit) {
        return listArtifacts(runId, stepId, attempt);
    }

    StepRow applyGateDecision(String runId, String stepId, GateDecision decision, Instant retryAt);

    Optional<ApprovalRequestRow> findApproval(String approvalId);

    List<ApprovalRequestRow> listPendingApprovals(String runId);

    List<ApprovalRequestRow> listApprovals(String runId, int limit);

    StepRow decideApproval(String approvalId, ApprovalStatus decision, String decidedBy,
                           String reason, Instant retryAt);

    Optional<WorkflowOperationRow> findOperationByIdempotencyKey(String idempotencyKey);

    Optional<WorkflowOperationRow> findLatestOperation(String runId);

    void updateOperation(String operationId, WorkflowOperationStatus status, String errorCode,
                         String errorMessage);

    WorkflowPlanSubmission createPlanIdempotently(String templateId, String goal,
                                                   WorkflowDefinition definition,
                                                   String idempotencyKey, String requestSha256);

    Optional<WorkflowPlanRow> findPlan(String planId);

    WorkflowPlanRow decidePlan(String planId, String expectedDefinitionSha256,
                               WorkflowPlanStatus decision, String actorId, String reason);

    WorkflowPlanRow markPlanSubmitted(String planId, String runId);

    StepDefinition stepDefinition(String runId, String stepId);

    void refreshWorkflowStatus(String runId);

    WorkflowRunRow cancelRun(String runId, String actorId, String reason);

    List<StepRow> listRecoverableSteps(Instant now);

    boolean acquireWorkspaceLease(String projectKey, String runId, String stepId,
                                  String ownerId, Instant leaseUntil);

    boolean renewWorkspaceLease(String projectKey, String ownerId, Instant leaseUntil);

    void releaseWorkspaceLease(String projectKey, String ownerId);

    void releaseStepLease(String runId, String stepId, String ownerId);

    boolean renewStepLease(String runId, String stepId, String ownerId, Instant leaseUntil);

    record WorkflowSubmission(WorkflowRunRow run, WorkflowOperationRow operation, boolean replayed) {
    }

    record WorkflowPlanSubmission(WorkflowPlanRow plan, boolean replayed) {
    }
}
