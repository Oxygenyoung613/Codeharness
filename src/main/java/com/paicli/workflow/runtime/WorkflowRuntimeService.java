package com.paicli.workflow.runtime;

import com.paicli.workflow.approval.WorkflowApprovalService;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.store.WorkflowRows.ApprovalRequestRow;
import com.paicli.workflow.store.WorkflowRows.StepRow;
import com.paicli.workflow.store.WorkflowRows.TransitionEvent;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationStatus;
import com.paicli.workflow.store.WorkflowRows.WorkflowRunRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowPlanRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowPlanStatus;
import com.paicli.workflow.store.WorkflowStore;
import com.paicli.workflow.model.WorkflowStatus;

import java.util.List;

/** Application facade used by CLI commands and future API adapters. */
public final class WorkflowRuntimeService implements AutoCloseable {
    private final WorkflowStore store;
    private final WorkflowEngine engine;
    private final WorkflowApprovalService approvals;

    public WorkflowRuntimeService(WorkflowStore store, WorkflowEngine engine) {
        this.store = store;
        this.engine = engine;
        this.approvals = new WorkflowApprovalService(store);
    }

    public WorkflowRunRow submitAndRun(WorkflowDefinition definition) {
        store.createRun(definition);
        return engine.resume(definition.id());
    }

    /** Persists a run but intentionally does not execute it on the caller's HTTP thread. */
    public WorkflowStore.WorkflowSubmission submit(WorkflowDefinition definition, String idempotencyKey,
                                                    String requestSha256) {
        return store.createRunIdempotently(definition, idempotencyKey, requestSha256);
    }

    public WorkflowRunRow resume(String runId) {
        return engine.recoverAndResume(runId);
    }

    public void recoverAll() {
        engine.recoverAll();
    }

    public List<WorkflowRunRow> list(int limit) {
        return store.listRuns(limit);
    }

    public List<WorkflowRunRow> list(WorkflowStatus status, String cursor, int limit) {
        return store.listRuns(status, cursor, limit);
    }

    public List<WorkflowRunRow> activeRuns(int limit) {
        return store.listActiveRuns(limit);
    }

    public List<WorkflowRunRow> activeRuns(String cursor, int limit) {
        return store.listActiveRuns(cursor, limit);
    }

    public WorkflowRunRow get(String runId) {
        return store.findRun(runId).orElseThrow(() -> new IllegalArgumentException("Unknown workflow: " + runId));
    }

    public List<StepRow> steps(String runId) {
        get(runId);
        return store.listSteps(runId);
    }

    public List<TransitionEvent> events(String runId, long afterEventId, int limit) {
        get(runId);
        return store.listEvents(runId, afterEventId, limit);
    }

    public List<com.paicli.workflow.artifact.ArtifactEnvelope<?>> artifacts(String runId, String stepId, int attempt) {
        return artifacts(runId, stepId, attempt, 200);
    }

    public List<com.paicli.workflow.artifact.ArtifactEnvelope<?>> artifacts(String runId, String stepId, int attempt,
                                                                              int limit) {
        StepRow step = store.findStep(runId, stepId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown workflow step: " + runId + "/" + stepId));
        if (attempt < 1 || attempt > step.attempt()) {
            throw new IllegalArgumentException("Unknown workflow step attempt: " + runId + "/" + stepId + "/" + attempt);
        }
        return store.listArtifacts(runId, stepId, attempt, limit);
    }

    public List<ApprovalRequestRow> pendingApprovals(String runId) {
        return store.listPendingApprovals(runId);
    }

    public List<ApprovalRequestRow> approvals(String runId, int limit) {
        get(runId);
        return store.listApprovals(runId, limit);
    }

    public ApprovalRequestRow approval(String approvalId) {
        return store.findApproval(approvalId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown approval: " + approvalId));
    }

    public WorkflowOperationRow operation(String runId) {
        get(runId);
        return store.findLatestOperation(runId).orElse(null);
    }

    public void updateOperation(String operationId, WorkflowOperationStatus status, String errorCode,
                                String errorMessage) {
        store.updateOperation(operationId, status, errorCode, errorMessage);
    }

    public WorkflowStore.WorkflowPlanSubmission createPlan(String templateId, String goal,
                                                            WorkflowDefinition definition,
                                                            String idempotencyKey, String requestSha256) {
        return store.createPlanIdempotently(templateId, goal, definition, idempotencyKey, requestSha256);
    }

    public WorkflowPlanRow plan(String planId) {
        return store.findPlan(planId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown workflow plan: " + planId));
    }

    public WorkflowPlanRow decidePlan(String planId, String expectedDefinitionSha256,
                                      WorkflowPlanStatus decision, String actor, String reason) {
        return store.decidePlan(planId, expectedDefinitionSha256, decision, actor, reason);
    }

    public WorkflowPlanRow markPlanSubmitted(String planId, String runId) {
        return store.markPlanSubmitted(planId, runId);
    }

    public WorkflowRunRow approve(String approvalId, String actor, String reason) {
        ApprovalRequestRow approval = requireApproval(approvalId);
        approvals.approve(approvalId, actor, reason);
        return engine.resume(approval.runId());
    }

    /** Persists an approval only; HTTP callers should dispatch the returned run asynchronously. */
    public WorkflowRunRow approveWithoutResume(String approvalId, String actor, String reason) {
        ApprovalRequestRow approval = requireApproval(approvalId);
        approvals.approve(approvalId, actor, reason);
        return get(approval.runId());
    }

    public WorkflowRunRow retry(String approvalId, String actor, String reason) {
        ApprovalRequestRow approval = requireApproval(approvalId);
        approvals.requestRevision(approvalId, actor, reason);
        return engine.resume(approval.runId());
    }

    /** Persists a requested revision only; HTTP callers should dispatch the returned run asynchronously. */
    public WorkflowRunRow retryWithoutResume(String approvalId, String actor, String reason) {
        ApprovalRequestRow approval = requireApproval(approvalId);
        approvals.requestRevision(approvalId, actor, reason);
        return get(approval.runId());
    }

    public WorkflowRunRow reject(String approvalId, String actor, String reason) {
        ApprovalRequestRow approval = requireApproval(approvalId);
        approvals.reject(approvalId, actor, reason);
        return get(approval.runId());
    }

    /** Persists a rejection without synchronously invoking the workflow engine. */
    public WorkflowRunRow rejectWithoutResume(String approvalId, String actor, String reason) {
        ApprovalRequestRow approval = requireApproval(approvalId);
        approvals.reject(approvalId, actor, reason);
        return get(approval.runId());
    }

    public WorkflowRunRow cancel(String runId, String actor, String reason) {
        return store.cancelRun(runId, actor, reason);
    }

    public boolean exists(String runId) {
        return store.findRun(runId).isPresent();
    }

    private ApprovalRequestRow requireApproval(String approvalId) {
        return store.findApproval(approvalId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown approval: " + approvalId));
    }

    @Override
    public void close() {
        try {
            store.close();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to close workflow store", e);
        }
    }
}
