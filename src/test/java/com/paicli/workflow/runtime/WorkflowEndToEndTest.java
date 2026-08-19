package com.paicli.workflow.runtime;

import com.paicli.snapshot.SideGitManager;
import com.paicli.snapshot.SnapshotConfig;
import com.paicli.workflow.gate.CommandSpec;
import com.paicli.workflow.gate.ExecutionResultAssertion;
import com.paicli.workflow.gate.GatePolicy;
import com.paicli.workflow.gate.OutOfScopeDiffDecision;
import com.paicli.workflow.model.RetryPolicy;
import com.paicli.workflow.model.StepAction;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.StepStatus;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.model.WorkflowStatus;
import com.paicli.workflow.store.SqliteWorkflowStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowEndToEndTest {
    @TempDir
    Path tempDir;

    @Test
    void retriesMissingDiffThenPassesVerifiedSecondAttempt() throws Exception {
        Path project = tempDir.resolve("project");
        Files.createDirectories(project);
        Path java = Path.of(System.getProperty("java.home"), "bin", executable("java"));
        GatePolicy policy = new GatePolicy(true, List.of("**"),
                List.of(new CommandSpec("verify-java", List.of(java.toString(), "-version"), 10)),
                List.of(), false, OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of());
        WorkflowDefinition definition = new WorkflowDefinition("e2e", "retry and pass", project.toString(), List.of(
                new StepDefinition("edit", "edit", List.of(), StepKind.WORKSPACE_MUTATION,
                        StepAction.paicliTask("edit"), new RetryPolicy(2, List.of(0L, 0L)), policy)));
        SideGitManager sideGit = new SideGitManager(project,
                new SnapshotConfig(true, tempDir.resolve("snapshots"), 20, List.of(".git", "target")));
        AtomicInteger executions = new AtomicInteger();
        StepExecutor executor = context -> {
            if (executions.incrementAndGet() == 2) {
                Files.writeString(project.resolve("result.txt"), "verified");
            }
            return StepExecutionOutcome.completed("attempt " + context.attempt());
        };

        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("workflow.db"))) {
            store.createRun(definition);
            WorkflowStatus status = new WorkflowEngine(store, sideGit, executor).resume("e2e").status();

            assertEquals(WorkflowStatus.SUCCEEDED, status);
            assertEquals(2, executions.get());
            assertEquals(StepStatus.SUCCEEDED, store.findStep("e2e", "edit").orElseThrow().status());
            assertTrue(store.listEvents("e2e", "edit").stream()
                    .anyMatch(event -> event.toStatus() == StepStatus.RETRY_WAIT));
            assertEquals(3, store.listArtifacts("e2e", "edit", 2).stream()
                    .map(artifact -> artifact.kind()).distinct().count());
        }
    }

    @Test
    void semanticResultMismatchCannotCompleteStep() throws Exception {
        Path project = tempDir.resolve("semantic-project");
        Files.createDirectories(project);
        GatePolicy policy = new GatePolicy(false, List.of("**"), List.of(), List.of(), false,
                OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of(), false,
                List.of(ExecutionResultAssertion.stringContains(
                        "verification-token", "/summary", "TOKEN_EXPECTED")));
        WorkflowDefinition definition = new WorkflowDefinition("semantic-gate", "verify executor result",
                project.toString(), List.of(new StepDefinition("inspect", "inspect", List.of(),
                StepKind.READ_ONLY, StepAction.paicliTask("inspect"), RetryPolicy.none(), policy)));
        SideGitManager sideGit = new SideGitManager(project,
                new SnapshotConfig(true, tempDir.resolve("semantic-snapshots"), 20, List.of(".git", "target")));

        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("semantic-workflow.db"))) {
            store.createRun(definition);
            WorkflowStatus status = new WorkflowEngine(store, sideGit,
                    context -> StepExecutionOutcome.completed("CHAIN_OK TOKEN_WRONG")).resume("semantic-gate").status();

            assertEquals(WorkflowStatus.FAILED, status);
            assertEquals(StepStatus.FAILED,
                    store.findStep("semantic-gate", "inspect").orElseThrow().status());
            assertEquals("RETRY", store.findStep("semantic-gate", "inspect").orElseThrow().lastGateDecision());
            assertTrue(store.listArtifacts("semantic-gate", "inspect", 1).stream()
                    .anyMatch(artifact -> artifact.kind().name().equals("EXECUTION_RESULT")));
        }
    }

    private static String executable(String name) {
        return System.getProperty("os.name", "").toLowerCase().contains("win") ? name + ".exe" : name;
    }
}
