package com.paicli.workflow.approval;

import com.paicli.workflow.store.WorkflowRows.ApprovalRequestRow;

public record ApprovalRequestView(
        String approvalId,
        String runId,
        String stepId,
        int attempt,
        String gateFingerprint,
        String summaryJson
) {
    public static ApprovalRequestView from(ApprovalRequestRow row) {
        return new ApprovalRequestView(row.approvalId(), row.runId(), row.stepId(), row.attempt(),
                row.gateFingerprint(), row.summaryJson());
    }
}
