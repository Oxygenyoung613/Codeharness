package com.paicli.runtime.api.workflow;

import com.paicli.workflow.gate.GatePolicy;
import com.paicli.workflow.gate.CommandSpec;
import com.paicli.workflow.gate.OutOfScopeDiffDecision;
import com.paicli.workflow.model.RetryPolicy;
import com.paicli.workflow.model.StepAction;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.WorkflowDefinition;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Server-owned workflow definitions exposed by the Runtime API.
 *
 * <p>The API deliberately does not deserialize {@link WorkflowDefinition} from
 * a client request. A definition carries gate commands and a workspace root;
 * accepting either from a remote caller would turn the workflow endpoint into a
 * remote command execution interface. New templates must be registered here
 * (or supplied by a future reviewed-plan registry) and have focused tests.</p>
 */
public final class WorkflowTemplateRegistry {
    public static final String NOOP_TEMPLATE_ID = "noop";
    public static final String MAVEN_VERIFY_TEMPLATE_ID = "maven_verify";
    private static final int MAX_GOAL_LENGTH = 500;

    private final Path projectRoot;

    public WorkflowTemplateRegistry(Path projectRoot) {
        if (projectRoot == null) {
            throw new IllegalArgumentException("projectRoot is required");
        }
        Path normalized = projectRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized)) {
            throw new IllegalArgumentException("Workflow template project root must be an existing directory");
        }
        this.projectRoot = normalized;
    }

    public WorkflowDefinition create(String templateId, String requestedGoal) {
        String normalizedTemplate = normalizeTemplateId(templateId);
        String goal = normalizeGoal(requestedGoal);
        String runId = "wf_" + UUID.randomUUID().toString().replace("-", "");
        StepDefinition step = switch (normalizedTemplate) {
            case NOOP_TEMPLATE_ID -> new StepDefinition(
                    "verify_runtime", "Verify Runtime workflow dispatch", List.of(), StepKind.READ_ONLY,
                    new StepAction(StepAction.ActionType.NOOP, "Server-owned no-op verification template", List.of()),
                    RetryPolicy.none(), GatePolicy.passWithoutEvidence());
            case MAVEN_VERIFY_TEMPLATE_ID -> mavenVerifyStep();
            default -> throw new IllegalArgumentException("Unknown workflow template: " + normalizedTemplate);
        };
        return new WorkflowDefinition(runId, goal, projectRoot.toString(), List.of(step));
    }

    public List<String> templateIds() {
        return Files.isRegularFile(projectRoot.resolve("pom.xml"))
                ? List.of(NOOP_TEMPLATE_ID, MAVEN_VERIFY_TEMPLATE_ID) : List.of(NOOP_TEMPLATE_ID);
    }

    public Path projectRoot() {
        return projectRoot;
    }

    private static String normalizeTemplateId(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("template_id is required");
        }
        String id = value.trim().toLowerCase(Locale.ROOT);
        if (!id.matches("[a-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("template_id must contain only lowercase letters, digits, _ or -");
        }
        return id;
    }

    private static String normalizeGoal(String value) {
        String goal = value == null || value.isBlank() ? "Runtime API no-op verification" : value.trim();
        if (goal.length() > MAX_GOAL_LENGTH) {
            throw new IllegalArgumentException("goal must not exceed " + MAX_GOAL_LENGTH + " characters");
        }
        return goal;
    }

    private StepDefinition mavenVerifyStep() {
        if (!Files.isRegularFile(projectRoot.resolve("pom.xml"))) {
            throw new IllegalArgumentException("maven_verify requires pom.xml in the server-owned project root");
        }
        String executable = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? "mvn.cmd" : "mvn";
        CommandSpec command = new CommandSpec("maven-tests",
                List.of(executable, "-q", "-DskipTests=false", "test"), 900);
        GatePolicy gate = new GatePolicy(false, List.of("**"), List.of(command),
                List.of("target/surefire-reports/TEST-*.xml", "target/failsafe-reports/TEST-*.xml"),
                true, OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of(), false);
        return new StepDefinition("maven_verify", "Run Maven tests and verify structured JUnit evidence",
                List.of(), StepKind.READ_ONLY,
                new StepAction(StepAction.ActionType.NOOP, "Server-owned Maven verification", List.of()),
                new RetryPolicy(2, List.of(0L, 1_000L)), gate);
    }
}
