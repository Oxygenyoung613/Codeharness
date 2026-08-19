package com.paicli.workflow.store;

import com.paicli.workflow.artifact.ArtifactContracts;
import com.paicli.workflow.artifact.ArtifactEnvelope;
import com.paicli.workflow.artifact.ArtifactKind;
import com.paicli.workflow.artifact.SideGitDiffArtifact;
import com.paicli.workflow.approval.WorkflowApprovalService;
import com.paicli.workflow.gate.DeterministicGate;
import com.paicli.workflow.gate.GateDecision;
import com.paicli.workflow.gate.GatePolicy;
import com.paicli.workflow.gate.OutOfScopeDiffDecision;
import com.paicli.workflow.model.RetryPolicy;
import com.paicli.workflow.model.StepAction;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.StepStatus;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.model.WorkflowStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqliteWorkflowStoreTest {
    @TempDir
    Path tempDir;

    @Test
    void persistsCurrentStateAndAtomicTransitionEventsAcrossReopen() {
        Path db = tempDir.resolve("workflow.db");
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(db)) {
            store.createRun(definition("run-pass", GatePolicy.passWithoutEvidence()));
            store.promoteReadySteps("run-pass");
            StepStatus claimed = store.claimReadyStep("run-pass", "worker", Duration.ofSeconds(30))
                    .orElseThrow().status();
            assertEquals(StepStatus.PREPARING, claimed);
            store.startAttempt("run-pass", "step", "pre", "worker");
            store.finishExecution("run-pass", "step", 1, "{}", "post", null);
            GateDecision decision = new DeterministicGate().evaluate(GatePolicy.passWithoutEvidence(), List.of(),
                    "run-pass", "step", 1);
            store.applyGateDecision("run-pass", "step", decision, null);
            assertEquals(StepStatus.SUCCEEDED, store.findStep("run-pass", "step").orElseThrow().status());
            assertEquals(6, store.listEvents("run-pass", "step").size());
        }

        try (SqliteWorkflowStore reopened = new SqliteWorkflowStore(db)) {
            assertEquals(WorkflowStatus.SUCCEEDED, reopened.findRun("run-pass").orElseThrow().status());
            assertEquals(StepStatus.SUCCEEDED, reopened.findStep("run-pass", "step").orElseThrow().status());
            assertEquals(6, reopened.listEvents("run-pass", "step").size());
        }
    }

    @Test
    void storageLayerRejectsUnverifiedSuccess() {
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("guard.db"))) {
            store.createRun(definition("guard", GatePolicy.passWithoutEvidence()));
            store.promoteReadySteps("guard");
            store.claimReadyStep("guard", "worker", Duration.ofSeconds(30));
            store.startAttempt("guard", "step", "pre", "worker");
            store.finishExecution("guard", "step", 1, "{}", "post", null);

            assertThrows(IllegalStateException.class, () -> store.transition(
                    TransitionCommand.of("guard", "step", StepStatus.SUCCEEDED, "AGENT_SAID_DONE")));
            assertEquals(StepStatus.VERIFYING, store.findStep("guard", "step").orElseThrow().status());
        }
    }

    @Test
    void matchingPersistentApprovalCanCompleteCurrentGateOnlyOnce() {
        GatePolicy policy = new GatePolicy(true, List.of("src/**"), List.of(), List.of(), false,
                OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of());
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("approval.db"))) {
            store.createRun(definition("approval-run", policy));
            store.promoteReadySteps("approval-run");
            store.claimReadyStep("approval-run", "worker", Duration.ofSeconds(30));
            store.startAttempt("approval-run", "step", "pre", "worker");
            ArtifactEnvelope<SideGitDiffArtifact> diff = ArtifactContracts.envelope(ArtifactKind.SIDE_GIT_DIFF,
                    "approval-run", "step", 1, ArtifactContracts.SIDE_GIT_PRODUCER,
                    new SideGitDiffArtifact("pre", "post", List.of(new SideGitDiffArtifact.FileChange(
                            "README.md", SideGitDiffArtifact.ChangeType.MODIFY, "a", "b", 1, 1, false))));
            store.finishExecution("approval-run", "step", 1, "{}", "post", diff);
            GateDecision gate = new DeterministicGate().evaluate(policy, List.of(diff),
                    "approval-run", "step", 1);
            store.applyGateDecision("approval-run", "step", gate, null);
            String approvalId = store.listPendingApprovals("approval-run").get(0).approvalId();

            new WorkflowApprovalService(store).approve(approvalId, "reviewer", "diff accepted");
            assertEquals(StepStatus.SUCCEEDED,
                    store.findStep("approval-run", "step").orElseThrow().status());
            assertThrows(IllegalStateException.class,
                    () -> new WorkflowApprovalService(store).approve(approvalId, "reviewer", "again"));
        }
    }

    @Test
    void listsAndCancelsNonTerminalRunsDurably() {
        Path db = tempDir.resolve("cancel.db");
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(db)) {
            store.createRun(definition("cancel-run", GatePolicy.manualReview()));

            assertEquals("cancel-run", store.listRuns(10).get(0).id());
            assertEquals(WorkflowStatus.CANCELED,
                    store.cancelRun("cancel-run", "tester", "stop").status());
            assertEquals(StepStatus.CANCELED, store.findStep("cancel-run", "step").orElseThrow().status());
        }
        try (SqliteWorkflowStore reopened = new SqliteWorkflowStore(db)) {
            assertEquals(WorkflowStatus.CANCELED, reopened.findRun("cancel-run").orElseThrow().status());
        }
    }

    @Test
    void concurrentStoreInstancesRetryBusyTransactionsWithoutLosingRuns() throws Exception {
        Path db = tempDir.resolve("concurrent.db");
        try (SqliteWorkflowStore first = new SqliteWorkflowStore(db);
             SqliteWorkflowStore second = new SqliteWorkflowStore(db)) {
            int runs = 40;
            ExecutorService pool = Executors.newFixedThreadPool(8);
            CountDownLatch start = new CountDownLatch(1);
            try {
                List<Future<?>> futures = new java.util.ArrayList<>();
                for (int i = 0; i < runs; i++) {
                    int index = i;
                    futures.add(pool.submit(() -> {
                        start.await();
                        SqliteWorkflowStore store = index % 2 == 0 ? first : second;
                        String runId = "concurrent-" + index;
                        store.createRun(definition(runId, GatePolicy.passWithoutEvidence()));
                        store.promoteReadySteps(runId);
                        store.claimReadyStep(runId, "worker-" + index, Duration.ofSeconds(30)).orElseThrow();
                        store.startAttempt(runId, "step", null, "worker-" + index);
                        store.finishExecution(runId, "step", 1, "{}", null, null);
                        GateDecision decision = new DeterministicGate().evaluate(
                                GatePolicy.passWithoutEvidence(), List.of(), runId, "step", 1);
                        store.applyGateDecision(runId, "step", decision, null);
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> future : futures) {
                    future.get();
                }
            } finally {
                pool.shutdownNow();
            }
            assertEquals(runs, first.listRuns(runs).stream()
                    .filter(run -> run.status() == WorkflowStatus.SUCCEEDED).count());
        }
    }

    @Test
    void concurrentIdempotentSubmissionsAcrossStoreInstancesCreateExactlyOneRun() throws Exception {
        Path db = tempDir.resolve("idempotency-race.db");
        try (SqliteWorkflowStore first = new SqliteWorkflowStore(db);
             SqliteWorkflowStore second = new SqliteWorkflowStore(db)) {
            int callers = 16;
            ExecutorService pool = Executors.newFixedThreadPool(callers);
            CountDownLatch start = new CountDownLatch(1);
            try {
                List<Future<WorkflowStore.WorkflowSubmission>> futures = new java.util.ArrayList<>();
                for (int index = 0; index < callers; index++) {
                    int caller = index;
                    futures.add(pool.submit(() -> {
                        start.await();
                        SqliteWorkflowStore store = caller % 2 == 0 ? first : second;
                        return store.createRunIdempotently(definition("race-" + caller,
                                GatePolicy.passWithoutEvidence()), "same-http-key", "c".repeat(64));
                    }));
                }
                start.countDown();
                List<WorkflowStore.WorkflowSubmission> submissions = new java.util.ArrayList<>();
                for (Future<WorkflowStore.WorkflowSubmission> future : futures) {
                    submissions.add(future.get());
                }
                String acceptedRun = submissions.get(0).run().id();
                String acceptedOperation = submissions.get(0).operation().operationId();
                assertTrue(submissions.stream().allMatch(result -> acceptedRun.equals(result.run().id())));
                assertTrue(submissions.stream().allMatch(result -> acceptedOperation.equals(result.operation().operationId())));
                assertEquals(1, submissions.stream().filter(result -> !result.replayed()).count());
                assertEquals(1, first.listRuns(20).size());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void concurrentPlanCreationAcrossStoreInstancesCreatesExactlyOneFrozenPlan() throws Exception {
        Path db = tempDir.resolve("plan-idempotency-race.db");
        try (SqliteWorkflowStore first = new SqliteWorkflowStore(db);
             SqliteWorkflowStore second = new SqliteWorkflowStore(db)) {
            int callers = 12;
            ExecutorService pool = Executors.newFixedThreadPool(callers);
            CountDownLatch start = new CountDownLatch(1);
            try {
                List<Future<WorkflowStore.WorkflowPlanSubmission>> futures = new java.util.ArrayList<>();
                WorkflowDefinition frozen = definition("planned-run", GatePolicy.passWithoutEvidence());
                for (int index = 0; index < callers; index++) {
                    int caller = index;
                    futures.add(pool.submit(() -> {
                        start.await();
                        SqliteWorkflowStore selected = caller % 2 == 0 ? first : second;
                        return selected.createPlanIdempotently("noop", frozen.goal(), frozen,
                                "same-plan-key", "d".repeat(64));
                    }));
                }
                start.countDown();
                List<WorkflowStore.WorkflowPlanSubmission> results = new java.util.ArrayList<>();
                for (Future<WorkflowStore.WorkflowPlanSubmission> future : futures) {
                    results.add(future.get());
                }
                String planId = results.get(0).plan().planId();
                assertTrue(results.stream().allMatch(result -> planId.equals(result.plan().planId())));
                assertEquals(1, results.stream().filter(result -> !result.replayed()).count());
                assertEquals(frozen, first.findPlan(planId).orElseThrow().definition());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private WorkflowDefinition definition(String runId, GatePolicy policy) {
        return new WorkflowDefinition(runId, "test workflow", tempDir.toString(), List.of(
                new StepDefinition("step", "step", List.of(), StepKind.WORKSPACE_MUTATION,
                        StepAction.paicliTask("do work"), new RetryPolicy(2, List.of(0L)), policy)));
    }
}
