package com.paicli.workflow.adapter;

import com.paicli.plan.ExecutionPlan;
import com.paicli.plan.Task;
import com.paicli.workflow.gate.CommandSpec;
import com.paicli.workflow.gate.GatePolicy;
import com.paicli.workflow.gate.OutOfScopeDiffDecision;
import com.paicli.workflow.model.RetryPolicy;
import com.paicli.workflow.model.StepAction;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.WorkflowDefinition;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Freezes a reviewed planner DAG into a durable workflow definition. */
public final class WorkflowDefinitionFactory {
    private static final List<String> SENSITIVE_REVIEW_GLOBS = List.of(
            "pom.xml", ".github/**", "**/*.yml", "**/*.yaml", "**/*.properties", "**/*.xml");
    private static final List<String> JUNIT_REPORT_GLOBS = List.of(
            "target/surefire-reports/*.xml", "target/failsafe-reports/*.xml");

    private final Path projectRoot;
    private final boolean diffAvailable;

    public WorkflowDefinitionFactory(Path projectRoot, boolean diffAvailable) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.diffAvailable = diffAvailable;
    }

    public WorkflowDefinition fromPlan(ExecutionPlan plan) {
        List<StepDefinition> steps = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (String taskId : plan.getExecutionOrder()) {
            Task task = plan.getTask(taskId);
            if (task == null) {
                continue;
            }
            ids.add(task.getId());
            steps.add(new StepDefinition(task.getId(), task.getDescription(), task.getDependencies(),
                    kind(task), StepAction.paicliTask(task.getDescription()),
                    new RetryPolicy(2, List.of(0L, 1_000L)), gate(task)));
        }
        if (Files.isRegularFile(projectRoot.resolve("pom.xml"))) {
            String verifyId = uniqueId("artifact_gate_verify", ids);
            List<String> leaves = leafIds(steps);
            steps.add(new StepDefinition(verifyId, "Artifact Gate：运行 Maven 测试并解析 JUnit 报告", leaves,
                    StepKind.READ_ONLY, new StepAction(StepAction.ActionType.NOOP, "", List.of()),
                    new RetryPolicy(2, List.of(0L, 1_000L)), mavenVerificationGate()));
        }
        return new WorkflowDefinition("wf_" + UUID.randomUUID().toString().replace("-", ""),
                plan.getGoal(), projectRoot.toString(), steps);
    }

    private GatePolicy gate(Task task) {
        if (task.getType() == Task.TaskType.FILE_WRITE && diffAvailable) {
            return new GatePolicy(true, List.of("**"), List.of(), List.of(), false,
                    OutOfScopeDiffDecision.MANUAL_APPROVAL, SENSITIVE_REVIEW_GLOBS, false);
        }
        return GatePolicy.manualReview();
    }

    private GatePolicy mavenVerificationGate() {
        String executable = System.getProperty("os.name", "").toLowerCase().contains("win") ? "mvn.cmd" : "mvn";
        CommandSpec test = new CommandSpec("maven-test", List.of(executable, "-q", "test"), 900);
        return new GatePolicy(false, List.of("**"), List.of(test), JUNIT_REPORT_GLOBS, true,
                OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of(), false);
    }

    private static StepKind kind(Task task) {
        return switch (task.getType()) {
            case FILE_WRITE -> StepKind.WORKSPACE_MUTATION;
            case COMMAND -> StepKind.EXTERNAL_SIDE_EFFECT;
            default -> StepKind.READ_ONLY;
        };
    }

    private static List<String> leafIds(List<StepDefinition> steps) {
        Set<String> dependencies = new HashSet<>();
        steps.forEach(step -> dependencies.addAll(step.dependsOn()));
        List<String> leaves = steps.stream().map(StepDefinition::id)
                .filter(id -> !dependencies.contains(id)).toList();
        return leaves.isEmpty() ? steps.stream().map(StepDefinition::id).toList() : leaves;
    }

    private static String uniqueId(String preferred, Set<String> ids) {
        String candidate = preferred;
        int suffix = 2;
        while (ids.contains(candidate)) {
            candidate = preferred + "_" + suffix++;
        }
        return candidate;
    }
}
