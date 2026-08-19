package com.paicli.workflow.adapter;

import com.paicli.plan.ExecutionPlan;
import com.paicli.plan.Task;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowDefinitionFactoryTest {
    @TempDir
    Path tempDir;

    @Test
    void freezesPlanAndAppendsDeterministicMavenVerification() throws Exception {
        Files.writeString(tempDir.resolve("pom.xml"), "<project/>");
        ExecutionPlan plan = new ExecutionPlan("plan-1", "implement feature");
        plan.addTask(new Task("read", "inspect code", Task.TaskType.FILE_READ));
        plan.addTask(new Task("write", "edit code", Task.TaskType.FILE_WRITE, List.of("read")));
        plan.computeExecutionOrder();

        var workflow = new WorkflowDefinitionFactory(tempDir, true).fromPlan(plan);

        assertEquals(3, workflow.steps().size());
        assertTrue(workflow.steps().get(0).gate().alwaysRequireApproval());
        assertTrue(workflow.steps().get(1).gate().requireDiff());
        var verify = workflow.steps().get(2);
        assertEquals(List.of("write"), verify.dependsOn());
        assertTrue(verify.gate().requireTestReport());
        assertFalse(verify.gate().commands().isEmpty());
    }
}
