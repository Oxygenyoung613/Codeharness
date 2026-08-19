package com.paicli.workflow.runtime;

import com.paicli.snapshot.SideGitManager;
import com.paicli.snapshot.SnapshotConfig;
import com.paicli.workflow.gate.GatePolicy;
import com.paicli.workflow.gate.ExecutionResultAssertion;
import com.paicli.workflow.gate.OutOfScopeDiffDecision;
import com.paicli.workflow.model.RetryPolicy;
import com.paicli.workflow.model.StepAction;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.model.WorkflowStatus;
import com.paicli.workflow.store.SqliteWorkflowStore;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowDispatcherTest {
    @Test
    void persistsThenDispatchesNoopWorkflowWithoutBlockingSubmitter(@TempDir Path tempDir) throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("workflow.db"))) {
            WorkflowRuntimeService runtime = runtime(store, project);
            try (WorkflowDispatcher dispatcher = new WorkflowDispatcher(runtime, 1, 2)) {
                WorkflowDefinition definition = definition("queued", project);
                var submission = runtime.submit(definition, "submit-1", "a".repeat(64));

                assertTrue(dispatcher.enqueueSubmission(submission) == WorkflowDispatcher.DispatchResult.QUEUED);
                waitFor(() -> runtime.get("queued").status() == WorkflowStatus.SUCCEEDED);
                waitFor(() -> !dispatcher.isScheduled("queued"));

                assertEquals(WorkflowOperationStatus.COMPLETED, runtime.operation("queued").status());
            }
        }
    }

    @Test
    void matchingIdempotencyKeyDoesNotCreateSecondRun(@TempDir Path tempDir) throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("workflow.db"))) {
            WorkflowRuntimeService runtime = runtime(store, project);
            var first = runtime.submit(definition("first", project), "same-key", "b".repeat(64));
            var replay = runtime.submit(definition("different-id", project), "same-key", "b".repeat(64));

            assertEquals("first", replay.run().id());
            assertTrue(replay.replayed());
            assertEquals(1, runtime.list(20).size());
            assertEquals(first.operation().operationId(), replay.operation().operationId());
        }
    }

    @Test
    void periodicDurableScanPromotesDueGateRetryWithoutManualResume(@TempDir Path tempDir) throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        AtomicInteger executions = new AtomicInteger();
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("retry.db"))) {
            SideGitManager snapshots = new SideGitManager(project,
                    new SnapshotConfig(false, project.resolve("snapshots"), 2, List.of("target")));
            WorkflowEngine engine = new WorkflowEngine(store, snapshots, context ->
                    StepExecutionOutcome.completed(executions.incrementAndGet() == 1 ? "not-yet" : "verified"));
            WorkflowRuntimeService runtime = new WorkflowRuntimeService(store, engine);
            try (WorkflowDispatcher dispatcher = new WorkflowDispatcher(runtime, 1, 4, 10)) {
                WorkflowDefinition definition = retryingDefinition("due-retry", project);
                var submission = runtime.submit(definition, "retry-key", "d".repeat(64));

                assertTrue(dispatcher.enqueueSubmission(submission) == WorkflowDispatcher.DispatchResult.QUEUED
                        || dispatcher.isScheduled("due-retry"));
                waitFor(() -> runtime.get("due-retry").status() == WorkflowStatus.SUCCEEDED);
                waitFor(() -> runtime.operation("due-retry").status() == WorkflowOperationStatus.COMPLETED);

                assertEquals(2, executions.get());
                assertEquals(2, store.findStep("due-retry", "step").orElseThrow().attempt());
                assertEquals(WorkflowOperationStatus.COMPLETED, runtime.operation("due-retry").status());
            }
        }
    }

    private static WorkflowRuntimeService runtime(SqliteWorkflowStore store, Path project) {
        SideGitManager snapshots = new SideGitManager(project,
                new SnapshotConfig(false, project.resolve("snapshots"), 2, List.of("target")));
        WorkflowEngine engine = new WorkflowEngine(store, snapshots, context -> StepExecutionOutcome.completed("ok"));
        return new WorkflowRuntimeService(store, engine);
    }

    private static WorkflowDefinition definition(String id, Path project) {
        return new WorkflowDefinition(id, "no-op", project.toString(), List.of(
                new StepDefinition("step", "step", List.of(), StepKind.READ_ONLY,
                        new StepAction(StepAction.ActionType.NOOP, "", List.of()), RetryPolicy.none(),
                        GatePolicy.passWithoutEvidence())));
    }

    private static WorkflowDefinition retryingDefinition(String id, Path project) {
        GatePolicy gate = new GatePolicy(false, List.of("**"), List.of(), List.of(), false,
                OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of(), false,
                List.of(ExecutionResultAssertion.valueEquals("summary", "/summary", "verified")));
        return new WorkflowDefinition(id, "retry", project.toString(), List.of(
                new StepDefinition("step", "step", List.of(), StepKind.READ_ONLY,
                        new StepAction(StepAction.ActionType.NOOP, "", List.of()),
                        new RetryPolicy(2, List.of(0L, 50L)), gate)));
    }

    private static void waitFor(java.util.function.BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (done.getAsBoolean()) {
                return;
            }
            Thread.sleep(15);
        }
        assertTrue(done.getAsBoolean(), "workflow did not finish in time");
    }
}
