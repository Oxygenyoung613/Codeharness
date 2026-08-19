package com.paicli.workflow.approval;

import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.store.WorkflowRows.ApprovalRequestRow;
import com.paicli.workflow.store.WorkflowRows.ApprovalStatus;
import com.paicli.workflow.store.WorkflowRows.StepRow;
import com.paicli.workflow.store.WorkflowStore;

import java.time.Instant;
import java.util.List;

public final class WorkflowApprovalService {
    private final WorkflowStore store;

    public WorkflowApprovalService(WorkflowStore store) {
        this.store = store;
    }

    public List<ApprovalRequestView> pending(String runId) {
        return store.listPendingApprovals(runId).stream().map(ApprovalRequestView::from).toList();
    }

    public StepRow approve(String approvalId, String decidedBy, String reason) {
        return store.decideApproval(approvalId, ApprovalStatus.APPROVED, decidedBy, reason, null);
    }

    public StepRow requestRevision(String approvalId, String decidedBy, String reason) {
        ApprovalRequestRow approval = store.findApproval(approvalId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown approval: " + approvalId));
        StepDefinition step = store.stepDefinition(approval.runId(), approval.stepId());
        StepRow row = store.findStep(approval.runId(), approval.stepId()).orElseThrow();
        Instant retryAt = Instant.now().plus(step.retry().backoffAfterAttempt(row.attempt()));
        return store.decideApproval(approvalId, ApprovalStatus.REVISION_REQUESTED, decidedBy, reason, retryAt);
    }

    public StepRow reject(String approvalId, String decidedBy, String reason) {
        return store.decideApproval(approvalId, ApprovalStatus.REJECTED, decidedBy, reason, null);
    }
}
