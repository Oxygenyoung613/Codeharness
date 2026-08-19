package com.paicli.workflow.runtime;

import com.paicli.snapshot.SideGitManager;
import com.paicli.snapshot.SnapshotConfig;
import com.paicli.snapshot.TurnSnapshot;
import com.paicli.workflow.artifact.StepArtifactCollector;
import com.paicli.workflow.gate.DeterministicGate;
import com.paicli.workflow.gate.GatePolicy;
import com.paicli.workflow.gate.OutOfScopeDiffDecision;
import com.paicli.workflow.model.RetryPolicy;
import com.paicli.workflow.model.StepAction;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.StepStatus;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.store.SqliteWorkflowStore;
import com.paicli.workflow.store.TransitionCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WorkflowRecoveryTest {
    @TempDir
    Path tempDir;

    @Test
    void reconstructsWorkspaceEvidenceInsteadOfRerunningInterruptedStep() throws Exception {
        Path project = tempDir.resolve("project");
        Files.createDirectories(project);
        Files.writeString(project.resolve("a.txt"), "before");
        SideGitManager sideGit = new SideGitManager(project,
                new SnapshotConfig(true, tempDir.resolve("snapshots"), 20, List.of(".git", "target")));
        GatePolicy policy = new GatePolicy(true, List.of("**"), List.of(), List.of(), false,
                OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of());
        WorkflowDefinition definition = new WorkflowDefinition("recover", "recover", project.toString(), List.of(
                new StepDefinition("edit", "edit", List.of(), StepKind.WORKSPACE_MUTATION,
                        StepAction.paicliTask("edit"), new RetryPolicy(2, List.of(0L)), policy)));
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("workflow.db"))) {
            store.createRun(definition);
            store.promoteReadySteps("recover");
            store.claimReadyStep("recover", "dead-worker", Duration.ofSeconds(30));
            TurnSnapshot before = sideGit.snapshotStepBefore("recover", "edit", 1);
            store.startAttempt("recover", "edit", before.commitId(), "dead-worker");
            Files.writeString(project.resolve("a.txt"), "after");
            store.transition(TransitionCommand.of("recover", "edit", StepStatus.RECOVERING,
                    "INJECTED_CRASH_AFTER_WRITE"));

            WorkflowRecovery recovery = new WorkflowRecovery(store, sideGit, new StepArtifactCollector(sideGit),
                    new DeterministicGate());
            recovery.recoverAll();

            assertEquals(StepStatus.SUCCEEDED, store.findStep("recover", "edit").orElseThrow().status());
            assertEquals(1, store.findStep("recover", "edit").orElseThrow().attempt());
        }
    }
}
