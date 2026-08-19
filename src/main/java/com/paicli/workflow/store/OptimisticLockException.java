package com.paicli.workflow.store;

public class OptimisticLockException extends IllegalStateException {
    public OptimisticLockException(String runId, String stepId) {
        super("Concurrent workflow step update: " + runId + "/" + stepId);
    }
}
