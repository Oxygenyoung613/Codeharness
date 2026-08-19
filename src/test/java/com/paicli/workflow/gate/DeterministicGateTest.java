package com.paicli.workflow.gate;

import com.paicli.workflow.artifact.ArtifactContracts;
import com.paicli.workflow.artifact.ArtifactEnvelope;
import com.paicli.workflow.artifact.ArtifactKind;
import com.paicli.workflow.artifact.CommandReceiptArtifact;
import com.paicli.workflow.artifact.ExecutionResultArtifact;
import com.paicli.workflow.artifact.SideGitDiffArtifact;
import com.paicli.workflow.artifact.TestReportArtifact;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DeterministicGateTest {
    private final DeterministicGate gate = new DeterministicGate();
    private final CommandSpec tests = new CommandSpec("tests", List.of("mvn", "test"), 30);
    private final GatePolicy policy = new GatePolicy(true, List.of("src/**"), List.of(tests),
            List.of("target/surefire-reports/TEST-*.xml"), true,
            OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of());

    @Test
    void passesOnlyWithValidDiffCommandAndFreshPassingReport() {
        ArtifactEnvelope<SideGitDiffArtifact> diff = diff("src/A.java");
        ArtifactEnvelope<CommandReceiptArtifact> command = command(0);
        ArtifactEnvelope<TestReportArtifact> report = report(command.artifactId(), 0, 0);

        GateDecision first = gate.evaluate(policy, List.of(report, command, diff), "run", "step", 1);
        GateDecision second = gate.evaluate(policy, List.of(diff, report, command), "run", "step", 1);

        assertEquals(GateDecisionType.PASS, first.type());
        assertEquals(first, second);
    }

    @Test
    void missingReceiptFailedTestAndOutOfScopeDiffNeverPass() {
        ArtifactEnvelope<SideGitDiffArtifact> validDiff = diff("src/A.java");
        assertEquals(GateReasonCode.ARTIFACT_INVALID_OR_MISSING,
                gate.evaluate(policy, List.of(validDiff), "run", "step", 1).reasonCodes().get(0));

        ArtifactEnvelope<CommandReceiptArtifact> command = command(0);
        assertEquals(GateReasonCode.TEST_FAILED,
                gate.evaluate(policy, List.of(validDiff, command, report(command.artifactId(), 1, 0)),
                        "run", "step", 1).reasonCodes().get(0));

        assertEquals(GateDecisionType.MANUAL_APPROVAL,
                gate.evaluate(policy, List.of(diff("README.md"), command, report(command.artifactId(), 0, 0)),
                        "run", "step", 1).type());
    }

    @Test
    void exitZeroWithoutRequiredReportRetries() {
        GateDecision decision = gate.evaluate(policy, List.of(diff("src/A.java"), command(0)),
                "run", "step", 1);
        assertEquals(GateReasonCode.TEST_REPORT_MISSING, decision.reasonCodes().get(0));
    }

    @Test
    void explicitManualPolicyNeverPassesWithoutDiff() {
        GateDecision decision = gate.evaluate(GatePolicy.manualReview(), List.of(), "run", "step", 1);

        assertEquals(GateDecisionType.MANUAL_APPROVAL, decision.type());
        assertEquals(GateReasonCode.POLICY_REQUIRES_REVIEW, decision.reasonCodes().get(0));
    }

    @Test
    void oldFrozenManualPolicyKeepsApprovalSemantics() throws Exception {
        GatePolicy oldPolicy = new ObjectMapper().readValue("""
                {"requireDiff":false,"allowedPathGlobs":[],"commands":[],"testReportGlobs":[],
                 "requireTestReport":false,"outOfScopeDiffDecision":"MANUAL_APPROVAL",
                 "manualReviewGlobs":["**"]}
                """, GatePolicy.class);

        assertEquals(GateDecisionType.MANUAL_APPROVAL,
                gate.evaluate(oldPolicy, List.of(), "run", "step", 1).type());
        assertEquals(List.of(), oldPolicy.executionResultAssertions());
    }

    @Test
    void semanticAssertionsRequireExactlyOneExecutionResult() {
        GatePolicy semantic = semanticPolicy(ExecutionResultAssertion.stringContains(
                "verification-token", "/summary", "TOKEN-42"));

        GateDecision decision = gate.evaluate(semantic, List.of(), "run", "step", 1);

        assertEquals(GateDecisionType.RETRY, decision.type());
        assertEquals(GateReasonCode.EXECUTION_RESULT_MISSING, decision.reasonCodes().get(0));
    }

    @Test
    void mismatchedAgentResultCannotPassSemanticGate() {
        GatePolicy semantic = semanticPolicy(ExecutionResultAssertion.stringContains(
                "verification-token", "/summary", "TOKEN-42"));

        GateDecision decision = gate.evaluate(semantic, List.of(result("TOKEN-4Z")), "run", "step", 1);

        assertEquals(GateDecisionType.RETRY, decision.type());
        assertEquals(GateReasonCode.EXECUTION_RESULT_ASSERTION_FAILED, decision.reasonCodes().get(0));
        assertEquals("Failed execution-result assertions: verification-token@/summary", decision.summary());
    }

    @Test
    void matchingStructuredAgentResultPassesAndIsDeterministic() {
        GatePolicy semantic = semanticPolicy(
                ExecutionResultAssertion.exists("executor-present", "/metadata/executor"),
                ExecutionResultAssertion.valueEquals("executor-match", "/metadata/executor", "paicli-agent"),
                ExecutionResultAssertion.stringContains("verification-token", "/summary", "TOKEN-42"));
        ArtifactEnvelope<ExecutionResultArtifact> result = result("read result: TOKEN-42");

        GateDecision first = gate.evaluate(semantic, List.of(result), "run", "step", 1);
        GateDecision second = gate.evaluate(semantic, List.of(result), "run", "step", 1);

        assertEquals(GateDecisionType.PASS, first.type());
        assertEquals(first, second);
    }

    @Test
    void rejectsVacuousContainsAssertion() {
        assertThrows(IllegalArgumentException.class,
                () -> ExecutionResultAssertion.stringContains("token", "/summary", "  "));
    }

    private ArtifactEnvelope<SideGitDiffArtifact> diff(String path) {
        return ArtifactContracts.envelope(ArtifactKind.SIDE_GIT_DIFF, "run", "step", 1,
                ArtifactContracts.SIDE_GIT_PRODUCER,
                new SideGitDiffArtifact("a", "b", List.of(new SideGitDiffArtifact.FileChange(path,
                        SideGitDiffArtifact.ChangeType.MODIFY, "old", "new", 1, 1, false))));
    }

    private ArtifactEnvelope<CommandReceiptArtifact> command(int exitCode) {
        Instant now = Instant.now();
        return ArtifactContracts.envelope(ArtifactKind.COMMAND_RECEIPT, "run", "step", 1,
                ArtifactContracts.COMMAND_PRODUCER, new CommandReceiptArtifact("tests", tests.argv(), ".",
                        now, now, 1, exitCode, false, false, "", "", false, false,
                        ArtifactContracts.sha256(""), ArtifactContracts.sha256("")));
    }

    private ArtifactEnvelope<TestReportArtifact> report(String commandArtifactId, int failures, int errors) {
        return ArtifactContracts.envelope(ArtifactKind.TEST_REPORT, "run", "step", 1,
                ArtifactContracts.JUNIT_PRODUCER, new TestReportArtifact(commandArtifactId,
                        List.of("target/surefire-reports/TEST-A.xml"), 1, failures, errors, 0, 1,
                        failures + errors == 0 ? List.of() : List.of(new TestReportArtifact.FailedCase(
                                "A", "fails", "failure", "boom"))));
    }

    private GatePolicy semanticPolicy(ExecutionResultAssertion... assertions) {
        return new GatePolicy(false, List.of("**"), List.of(), List.of(), false,
                OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of(), false, List.of(assertions));
    }

    private ArtifactEnvelope<ExecutionResultArtifact> result(String summary) {
        return ArtifactContracts.executionResultEnvelope("run", "step", 1,
                Map.of("summary", summary, "metadata", Map.of("executor", "paicli-agent")));
    }
}
