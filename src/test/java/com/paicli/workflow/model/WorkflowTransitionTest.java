package com.paicli.workflow.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowTransitionTest {
    @Test
    void coversExecutionVerificationRetryApprovalAndTerminalPaths() {
        assertTrue(StepStatus.PENDING.canTransitionTo(StepStatus.READY));
        assertTrue(StepStatus.READY.canTransitionTo(StepStatus.PREPARING));
        assertTrue(StepStatus.PREPARING.canTransitionTo(StepStatus.RUNNING));
        assertTrue(StepStatus.RUNNING.canTransitionTo(StepStatus.VERIFYING));
        assertTrue(StepStatus.VERIFYING.canTransitionTo(StepStatus.RETRY_WAIT));
        assertTrue(StepStatus.VERIFYING.canTransitionTo(StepStatus.WAITING_APPROVAL));
        assertTrue(StepStatus.WAITING_APPROVAL.canTransitionTo(StepStatus.SUCCEEDED));
        assertTrue(StepStatus.RUNNING.canTransitionTo(StepStatus.RECOVERING));
    }

    @ParameterizedTest
    @EnumSource(value = StepStatus.class, names = {"SUCCEEDED", "FAILED", "CANCELED"})
    void terminalStatesCannotTransition(StepStatus status) {
        assertTrue(status.isTerminal());
        assertFalse(status.canTransitionTo(StepStatus.READY));
        assertThrows(IllegalStepTransitionException.class, () -> status.requireTransitionTo(StepStatus.READY));
    }
}
