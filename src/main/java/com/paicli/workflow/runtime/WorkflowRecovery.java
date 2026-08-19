package com.paicli.workflow.runtime;

import com.paicli.snapshot.SnapshotPhase;
import com.paicli.snapshot.SideGitManager;
import com.paicli.snapshot.TurnSnapshot;
import com.paicli.workflow.artifact.ArtifactContracts;
import com.paicli.workflow.artifact.ArtifactEnvelope;
import com.paicli.workflow.artifact.ArtifactKind;
import com.paicli.workflow.artifact.CommandReceiptArtifact;
import com.paicli.workflow.artifact.SideGitDiffArtifact;
import com.paicli.workflow.artifact.StepArtifactCollector;
import com.paicli.workflow.gate.DeterministicGate;
import com.paicli.workflow.gate.GateDecision;
import com.paicli.workflow.gate.GateDecisionType;
import com.paicli.workflow.gate.GateReasonCode;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.StepStatus;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.observability.WorkflowMetrics;
import com.paicli.workflow.store.OptimisticLockException;
import com.paicli.workflow.store.TransitionCommand;
import com.paicli.workflow.store.WorkflowRows.StepAttemptRow;
import com.paicli.workflow.store.WorkflowRows.StepRow;
import com.paicli.workflow.store.WorkflowStore;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class WorkflowRecovery {
    private final WorkflowStore store;
    private final SideGitManager sideGit;
    private final StepArtifactCollector collector;
    private final DeterministicGate gate;

    public WorkflowRecovery(WorkflowStore store, SideGitManager sideGit,
                            StepArtifactCollector collector, DeterministicGate gate) {
        this.store = store;
        this.sideGit = sideGit;
        this.collector = collector;
        this.gate = gate;
    }

    public void recoverAll() {
        Instant now = Instant.now();
        Set<String> runs = new HashSet<>();
        for (StepRow row : store.listRecoverableSteps(now)) {
            runs.add(row.runId());
            try {
                recover(row, now);
                StepRow current = store.findStep(row.runId(), row.stepId()).orElse(row);
                recordRecoveryMetric(current.status() == row.status()
                        ? WorkflowMetrics.RecoveryOutcome.SKIPPED
                        : WorkflowMetrics.RecoveryOutcome.RECOVERED);
            } catch (OptimisticLockException | com.paicli.workflow.model.IllegalStepTransitionException ignored) {
                // A concurrent recovery worker already advanced the step.
                recordRecoveryMetric(WorkflowMetrics.RecoveryOutcome.SKIPPED);
            } catch (Exception error) {
                recordRecoveryMetric(WorkflowMetrics.RecoveryOutcome.FAILED);
                handleRecoveryFailure(row, error);
            }
        }
        for (String runId : runs) {
            store.promoteReadySteps(runId);
            store.refreshWorkflowStatus(runId);
        }
    }

    private void recover(StepRow row, Instant now) throws Exception {
        switch (row.status()) {
            case PENDING, READY, WAITING_APPROVAL -> {
                // PENDING is promoted after the scan; READY and approvals remain durable as-is.
            }
            case PREPARING -> store.transition(TransitionCommand.of(row.runId(), row.stepId(), StepStatus.READY,
                    "RECOVER_PREPARING_SAFE_TO_RETRY"));
            case RUNNING -> {
                StepRow recovering = store.transition(TransitionCommand.of(row.runId(), row.stepId(),
                        StepStatus.RECOVERING, "STALE_RUNNING_LEASE"));
                recoverRunning(recovering);
            }
            case RECOVERING -> recoverRunning(row);
            case VERIFYING -> verify(row);
            case RETRY_WAIT -> {
                if (row.nextRetryAt() == null || !row.nextRetryAt().isAfter(now)) {
                    store.transition(TransitionCommand.of(row.runId(), row.stepId(), StepStatus.READY,
                            "RETRY_BACKOFF_ELAPSED"));
                }
            }
            default -> {
                // Terminal rows are not returned by listRecoverableSteps.
            }
        }
    }

    private void recoverRunning(StepRow row) throws Exception {
        StepDefinition definition = store.stepDefinition(row.runId(), row.stepId());
        if (definition.kind() == StepKind.READ_ONLY) {
            retryOrFail(row, "RECOVER_READ_ONLY_SAFE_TO_RETRY");
            return;
        }
        if (definition.kind() == StepKind.EXTERNAL_SIDE_EFFECT) {
            applyGateDecision(row, uncertainDecision(row), null);
            return;
        }
        StepAttemptRow attempt = store.findAttempt(row.runId(), row.stepId(), row.attempt())
                .orElseThrow(() -> new IllegalStateException("Missing step attempt during recovery"));
        if (attempt.preSnapshotCommit() == null || !sideGit.config().enabled()) {
            applyGateDecision(row, uncertainDecision(row), null);
            return;
        }
        TurnSnapshot after = sideGit.snapshotStepRecovery(row.runId(), row.stepId(), row.attempt());
        TurnSnapshot before = new TurnSnapshot(attempt.preSnapshotCommit(), SnapshotPhase.PRE_STEP,
                row.runId() + "/" + row.stepId(), attempt.startedAt(), "persisted pre-step snapshot");
        ArtifactEnvelope<SideGitDiffArtifact> diff = collector.collectDiff(row.runId(), row.stepId(),
                row.attempt(), before, after);
        store.finishRecovery(row.runId(), row.stepId(), row.attempt(), after.commitId(), diff);
        verify(store.findStep(row.runId(), row.stepId()).orElseThrow());
    }

    private void verify(StepRow row) throws Exception {
        StepDefinition definition = store.stepDefinition(row.runId(), row.stepId());
        WorkflowDefinition workflow = store.findRun(row.runId()).orElseThrow().definition();
        List<ArtifactEnvelope<?>> existing = store.listArtifacts(row.runId(), row.stepId(), row.attempt());
        Set<String> receiptIds = existing.stream()
                .filter(artifact -> artifact.kind() == ArtifactKind.COMMAND_RECEIPT)
                .map(ArtifactEnvelope::payload)
                .filter(CommandReceiptArtifact.class::isInstance)
                .map(CommandReceiptArtifact.class::cast)
                .map(CommandReceiptArtifact::commandId)
                .collect(java.util.stream.Collectors.toSet());
        boolean commandsMissing = definition.gate().commands().stream()
                .anyMatch(command -> !receiptIds.contains(command.id()));
        if (commandsMissing) {
            List<ArtifactEnvelope<?>> collected = collector.runVerification(row.runId(), row.stepId(), row.attempt(),
                    definition, Path.of(workflow.projectRoot()));
            store.appendArtifacts(collected);
            existing = store.listArtifacts(row.runId(), row.stepId(), row.attempt());
        }
        GateDecision decision = gate.evaluate(definition.gate(), existing,
                row.runId(), row.stepId(), row.attempt());
        Instant retryAt = decision.type() == GateDecisionType.RETRY
                ? Instant.now().plus(definition.retry().backoffAfterAttempt(row.attempt())) : null;
        applyGateDecision(row, decision, retryAt);
    }

    private void retryOrFail(StepRow row, String reason) {
        if (row.attempt() >= row.maxAttempts()) {
            store.transition(new TransitionCommand(row.runId(), row.stepId(), StepStatus.FAILED,
                    "RETRY_EXHAUSTED", "RECOVERY", null, "{}", null,
                    null, null, null, reason));
        } else {
            StepDefinition definition = store.stepDefinition(row.runId(), row.stepId());
            store.transition(new TransitionCommand(row.runId(), row.stepId(), StepStatus.RETRY_WAIT,
                    reason, "RECOVERY", null, "{}", null,
                    Instant.now().plus(definition.retry().backoffAfterAttempt(row.attempt())),
                    null, null, null));
        }
    }

    private GateDecision uncertainDecision(StepRow row) {
        Map<String, Object> input = new java.util.TreeMap<>();
        input.put("runId", row.runId());
        input.put("stepId", row.stepId());
        input.put("attempt", row.attempt());
        input.put("reason", GateReasonCode.SIDE_EFFECT_UNCERTAIN.name());
        String fingerprint = ArtifactContracts.sha256(ArtifactContracts.canonicalJson(input));
        return new GateDecision(GateDecisionType.MANUAL_APPROVAL,
                List.of(GateReasonCode.SIDE_EFFECT_UNCERTAIN),
                "The interrupted step may have produced an external or unverifiable side effect", fingerprint);
    }

    private void handleRecoveryFailure(StepRow original, Exception error) {
        StepRow current = store.findStep(original.runId(), original.stepId()).orElse(null);
        if (current == null || current.status().isTerminal() || current.status() == StepStatus.WAITING_APPROVAL) {
            return;
        }
        if (current.status() == StepStatus.RECOVERING) {
            applyGateDecision(current, uncertainDecision(current), null);
        } else if (current.status() == StepStatus.VERIFYING) {
            retryOrFail(current, "RECOVERY_VERIFICATION_ERROR:" + error.getClass().getSimpleName());
        }
    }

    private void applyGateDecision(StepRow row, GateDecision decision, Instant retryAt) {
        store.applyGateDecision(row.runId(), row.stepId(), decision, retryAt);
        try {
            WorkflowMetrics.global().recordGateDecision(decision);
        } catch (RuntimeException ignored) {
            // Persisted Gate state is authoritative; metrics are best effort.
        }
    }

    private static void recordRecoveryMetric(WorkflowMetrics.RecoveryOutcome outcome) {
        try {
            WorkflowMetrics.global().recordRecovery(outcome);
        } catch (RuntimeException ignored) {
            // Recovery must continue even if the metrics registry is unavailable.
        }
    }
}
