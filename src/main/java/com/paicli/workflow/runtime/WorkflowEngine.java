package com.paicli.workflow.runtime;

import com.paicli.snapshot.SideGitManager;
import com.paicli.snapshot.TurnSnapshot;
import com.paicli.workflow.artifact.ArtifactContracts;
import com.paicli.workflow.artifact.ArtifactEnvelope;
import com.paicli.workflow.artifact.SideGitDiffArtifact;
import com.paicli.workflow.artifact.StepArtifactCollector;
import com.paicli.workflow.gate.DeterministicGate;
import com.paicli.workflow.gate.GateDecision;
import com.paicli.workflow.gate.GateDecisionType;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.StepStatus;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.observability.WorkflowMetrics;
import com.paicli.workflow.store.TransitionCommand;
import com.paicli.workflow.store.WorkflowRows.StepRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowRunRow;
import com.paicli.workflow.store.WorkflowStore;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class WorkflowEngine {
    private static final Duration STEP_LEASE = Duration.ofSeconds(30);

    private final WorkflowStore store;
    private final SideGitManager sideGit;
    private final StepExecutor executor;
    private final StepArtifactCollector collector;
    private final DeterministicGate gate;
    private final WorkspaceLeaseService workspaceLeases;
    private final WorkflowRecovery recovery;
    private final String ownerId;

    public WorkflowEngine(WorkflowStore store, SideGitManager sideGit, StepExecutor executor) {
        this(store, sideGit, executor, new StepArtifactCollector(sideGit), new DeterministicGate(),
                "engine_" + UUID.randomUUID().toString().replace("-", ""));
    }

    public WorkflowEngine(WorkflowStore store, SideGitManager sideGit, StepExecutor executor,
                          StepArtifactCollector collector, DeterministicGate gate, String ownerId) {
        this.store = store;
        this.sideGit = sideGit;
        this.executor = executor;
        this.collector = collector;
        this.gate = gate;
        this.ownerId = ownerId;
        this.workspaceLeases = new WorkspaceLeaseService(store);
        this.recovery = new WorkflowRecovery(store, sideGit, collector, gate);
    }

    public WorkflowRunRow recoverAndResume(String runId) {
        recovery.recoverAll();
        return resume(runId);
    }

    public void recoverAll() {
        recovery.recoverAll();
    }

    public WorkflowRunRow resume(String runId) {
        WorkflowRunRow run = store.findRun(runId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown workflow: " + runId));
        if (run.status() == com.paicli.workflow.model.WorkflowStatus.SUCCEEDED
                || run.status() == com.paicli.workflow.model.WorkflowStatus.FAILED
                || run.status() == com.paicli.workflow.model.WorkflowStatus.CANCELED) {
            return run;
        }
        promoteDueRetries(runId);
        while (true) {
            store.promoteReadySteps(runId);
            Optional<StepRow> claimed = store.claimReadyStep(runId, ownerId, STEP_LEASE);
            if (claimed.isEmpty()) {
                store.refreshWorkflowStatus(runId);
                return store.findRun(runId).orElseThrow();
            }
            if (!runStep(run.definition(), claimed.get())) {
                store.refreshWorkflowStatus(runId);
                return store.findRun(runId).orElseThrow();
            }
            WorkflowRunRow current = store.findRun(runId).orElseThrow();
            if (current.status() == com.paicli.workflow.model.WorkflowStatus.WAITING_APPROVAL
                    || current.status() == com.paicli.workflow.model.WorkflowStatus.FAILED
                    || current.status() == com.paicli.workflow.model.WorkflowStatus.CANCELED) {
                return current;
            }
            promoteDueRetries(runId);
        }
    }

    private boolean runStep(WorkflowDefinition workflow, StepRow preparing) {
        Path projectRoot = Path.of(workflow.projectRoot()).toAbsolutePath().normalize();
        if (!sideGit.projectRoot().equals(projectRoot)) {
            throw new IllegalArgumentException("Workflow project root does not match Side-Git manager root");
        }
        Optional<WorkspaceLeaseService.Lease> lease = workspaceLeases.acquire(preparing, projectRoot, ownerId);
        if (lease.isEmpty()) {
            store.transition(TransitionCommand.of(preparing.runId(), preparing.stepId(), StepStatus.READY,
                    "WORKSPACE_LEASE_BUSY"));
            store.releaseStepLease(preparing.runId(), preparing.stepId(), ownerId);
            return false;
        }
        try (WorkspaceLeaseService.Lease ignored = lease.get()) {
            StepDefinition definition = store.stepDefinition(preparing.runId(), preparing.stepId());
            int attempt = preparing.attempt() + 1;
            TurnSnapshot before = sideGit.config().enabled()
                    ? sideGit.snapshotStepBefore(preparing.runId(), preparing.stepId(), attempt) : null;
            StepRow running = store.startAttempt(preparing.runId(), preparing.stepId(),
                    before == null ? null : before.commitId(), ownerId);
            StepExecutionOutcome outcome = executor.execute(new StepExecutionContext(workflow, definition,
                    running.attempt(), projectRoot));
            TurnSnapshot after = sideGit.config().enabled()
                    ? sideGit.snapshotStepAfter(running.runId(), running.stepId(), running.attempt()) : null;
            ArtifactEnvelope<SideGitDiffArtifact> diff = before == null || after == null ? null
                    : collector.collectDiff(running.runId(), running.stepId(), running.attempt(), before, after);
            ArtifactEnvelope<?> executionResult = ArtifactContracts.executionResultEnvelope(
                    running.runId(), running.stepId(), running.attempt(), outcome);
            StepRow verifying = store.finishExecution(running.runId(), running.stepId(), running.attempt(),
                    ArtifactContracts.canonicalJson(outcome), after == null ? null : after.commitId(), diff,
                    executionResult);
            verify(definition, verifying, projectRoot);
            return true;
        } catch (Exception error) {
            handleFailure(preparing.runId(), preparing.stepId(), error);
            return false;
        }
    }

    private void verify(StepDefinition definition, StepRow step, Path projectRoot) throws Exception {
        List<ArtifactEnvelope<?>> verification = collector.runVerification(step.runId(), step.stepId(),
                step.attempt(), definition, projectRoot);
        store.appendArtifacts(verification);
        List<ArtifactEnvelope<?>> artifacts = store.listArtifacts(step.runId(), step.stepId(), step.attempt());
        GateDecision decision = gate.evaluate(definition.gate(), artifacts,
                step.runId(), step.stepId(), step.attempt());
        Instant retryAt = decision.type() == GateDecisionType.RETRY
                ? Instant.now().plus(definition.retry().backoffAfterAttempt(step.attempt())) : null;
        store.applyGateDecision(step.runId(), step.stepId(), decision, retryAt);
        try {
            WorkflowMetrics.global().recordGateDecision(decision);
        } catch (RuntimeException ignored) {
            // Gate persistence is authoritative; metrics are best effort.
        }
    }

    private void promoteDueRetries(String runId) {
        Instant now = Instant.now();
        for (StepRow step : store.listSteps(runId)) {
            if (step.status() == StepStatus.RETRY_WAIT
                    && (step.nextRetryAt() == null || !step.nextRetryAt().isAfter(now))) {
                try {
                    store.transition(TransitionCommand.of(runId, step.stepId(), StepStatus.READY,
                            "RETRY_BACKOFF_ELAPSED"));
                } catch (com.paicli.workflow.store.OptimisticLockException
                         | com.paicli.workflow.model.IllegalStepTransitionException ignored) {
                    // Another worker advanced it.
                }
            }
        }
    }

    private void handleFailure(String runId, String stepId, Exception error) {
        StepRow current = store.findStep(runId, stepId).orElse(null);
        if (current == null || current.status().isTerminal() || current.status() == StepStatus.WAITING_APPROVAL) {
            return;
        }
        String message = error.getClass().getSimpleName() + ": " + String.valueOf(error.getMessage());
        if (current.status() == StepStatus.PREPARING) {
            store.transition(new TransitionCommand(runId, stepId, StepStatus.FAILED,
                    "PREPARATION_FAILED", "ENGINE", ownerId, "{}", null,
                    null, null, null, message));
        } else if (current.status() == StepStatus.RUNNING) {
            store.transition(new TransitionCommand(runId, stepId, StepStatus.RECOVERING,
                    "EXECUTION_INTERRUPTED_OR_PARTIAL", "ENGINE", ownerId, "{}", null,
                    null, null, null, message));
        } else if (current.status() == StepStatus.VERIFYING) {
            if (current.attempt() >= current.maxAttempts()) {
                store.transition(new TransitionCommand(runId, stepId, StepStatus.FAILED,
                        "RETRY_EXHAUSTED", "ENGINE", ownerId, "{}", null,
                        null, null, null, message));
            } else {
                StepDefinition definition = store.stepDefinition(runId, stepId);
                store.transition(new TransitionCommand(runId, stepId, StepStatus.RETRY_WAIT,
                        "VERIFICATION_ERROR", "ENGINE", ownerId, "{}", null,
                        Instant.now().plus(definition.retry().backoffAfterAttempt(current.attempt())),
                        null, null, message));
            }
        }
    }
}
