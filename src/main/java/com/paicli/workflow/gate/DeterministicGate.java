package com.paicli.workflow.gate;

import com.paicli.workflow.artifact.ArtifactContracts;
import com.paicli.workflow.artifact.ArtifactEnvelope;
import com.paicli.workflow.artifact.ArtifactKind;
import com.paicli.workflow.artifact.CommandReceiptArtifact;
import com.paicli.workflow.artifact.ExecutionResultArtifact;
import com.paicli.workflow.artifact.SideGitDiffArtifact;
import com.paicli.workflow.artifact.TestReportArtifact;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public final class DeterministicGate implements Gate {
    @Override
    public GateDecision evaluate(GatePolicy policy, List<ArtifactEnvelope<?>> artifacts) {
        if (artifacts == null || artifacts.isEmpty()) {
            return decide(policy, List.of(), "", "", 1);
        }
        ArtifactEnvelope<?> first = artifacts.get(0);
        return decide(policy, artifacts, first.runId(), first.stepId(), first.attempt());
    }

    public GateDecision evaluate(GatePolicy policy, List<ArtifactEnvelope<?>> artifacts,
                                 String runId, String stepId, int attempt) {
        return decide(policy, artifacts == null ? List.of() : artifacts, runId, stepId, attempt);
    }

    private GateDecision decide(GatePolicy policy, List<ArtifactEnvelope<?>> input,
                                String runId, String stepId, int attempt) {
        List<ArtifactEnvelope<?>> artifacts = input.stream()
                .sorted(Comparator.<ArtifactEnvelope<?>, ArtifactKind>comparing(artifact -> artifact.kind())
                        .thenComparing(artifact -> artifact.artifactId()))
                .toList();
        boolean invalid = artifacts.stream().anyMatch(a -> !ArtifactContracts.isValid(a, runId, stepId, attempt));
        Map<ArtifactKind, List<ArtifactEnvelope<?>>> byKind = new LinkedHashMap<>();
        for (ArtifactEnvelope<?> artifact : artifacts) {
            byKind.computeIfAbsent(artifact.kind(), ignored -> new ArrayList<>()).add(artifact);
        }
        Set<String> commandIds = policy.commands().stream().map(CommandSpec::id).collect(java.util.stream.Collectors.toSet());
        Set<String> receiptIds = commandPayloads(byKind).stream().map(CommandReceiptArtifact::commandId)
                .collect(java.util.stream.Collectors.toSet());
        boolean missing = (policy.requireDiff() && byKind.getOrDefault(ArtifactKind.SIDE_GIT_DIFF, List.of()).isEmpty())
                || (!commandIds.isEmpty() && !receiptIds.containsAll(commandIds));
        if (invalid || missing) {
            return decision(policy, artifacts, GateDecisionType.RETRY,
                    List.of(GateReasonCode.ARTIFACT_INVALID_OR_MISSING), "Artifact contract invalid or required evidence missing");
        }

        List<SideGitDiffArtifact> diffs = diffPayloads(byKind);
        List<String> outside = diffs.stream().flatMap(diff -> diff.files().stream())
                .map(SideGitDiffArtifact.FileChange::path)
                .filter(path -> !PathGlob.matchesAny(path, policy.allowedPathGlobs()))
                .distinct().sorted().toList();
        if (!outside.isEmpty()) {
            GateDecisionType type = policy.outOfScopeDiffDecision() == OutOfScopeDiffDecision.RETRY
                    ? GateDecisionType.RETRY : GateDecisionType.MANUAL_APPROVAL;
            return decision(policy, artifacts, type, List.of(GateReasonCode.DIFF_OUT_OF_SCOPE),
                    "Out-of-scope files: " + String.join(", ", outside));
        }
        if (policy.requireDiff() && diffs.stream().allMatch(diff -> diff.files().isEmpty())) {
            return decision(policy, artifacts, GateDecisionType.RETRY,
                    List.of(GateReasonCode.EXPECTED_DIFF_MISSING), "Expected workspace diff is empty");
        }

        List<CommandReceiptArtifact> commands = commandPayloads(byKind);
        List<String> failedCommands = commands.stream().filter(command -> !command.succeeded())
                .map(CommandReceiptArtifact::commandId).sorted().toList();
        if (!failedCommands.isEmpty()) {
            return decision(policy, artifacts, GateDecisionType.RETRY,
                    List.of(GateReasonCode.COMMAND_FAILED), "Failed commands: " + String.join(", ", failedCommands));
        }

        List<TestReportArtifact> reports = testPayloads(byKind);
        Set<String> commandArtifactIds = byKind.getOrDefault(ArtifactKind.COMMAND_RECEIPT, List.of()).stream()
                .map(ArtifactEnvelope::artifactId).collect(java.util.stream.Collectors.toSet());
        boolean reportAssociationInvalid = reports.stream()
                .anyMatch(report -> !commandArtifactIds.contains(report.commandArtifactId()));
        if (reportAssociationInvalid) {
            return decision(policy, artifacts, GateDecisionType.RETRY,
                    List.of(GateReasonCode.ARTIFACT_INVALID_OR_MISSING), "Test report is not bound to this attempt command");
        }
        if (policy.requireTestReport() && reports.isEmpty()) {
            return decision(policy, artifacts, GateDecisionType.RETRY,
                    List.of(GateReasonCode.TEST_REPORT_MISSING), "Fresh test report missing");
        }
        List<String> failedTests = reports.stream().filter(report -> report.failures() + report.errors() > 0)
                .flatMap(report -> report.failedCases().stream())
                .map(test -> test.className() + "#" + test.name()).distinct().sorted().toList();
        if (!failedTests.isEmpty() || reports.stream().anyMatch(report -> report.failures() + report.errors() > 0)) {
            return decision(policy, artifacts, GateDecisionType.RETRY,
                    List.of(GateReasonCode.TEST_FAILED), "Failed tests: " + String.join(", ", failedTests));
        }

        if (!policy.executionResultAssertions().isEmpty()) {
            List<ExecutionResultArtifact> results = executionResultPayloads(byKind);
            if (results.size() != 1) {
                return decision(policy, artifacts, GateDecisionType.RETRY,
                        List.of(GateReasonCode.EXECUTION_RESULT_MISSING),
                        "Exactly one execution result is required for semantic assertions");
            }
            List<String> failedAssertions = policy.executionResultAssertions().stream()
                    .filter(assertion -> !matches(results.get(0), assertion))
                    .map(assertion -> assertion.id() + "@" + assertion.jsonPointer())
                    .sorted().toList();
            if (!failedAssertions.isEmpty()) {
                return decision(policy, artifacts, GateDecisionType.RETRY,
                        List.of(GateReasonCode.EXECUTION_RESULT_ASSERTION_FAILED),
                        "Failed execution-result assertions: " + String.join(", ", failedAssertions));
            }
        }

        List<String> manual = diffs.stream().flatMap(diff -> diff.files().stream())
                .map(SideGitDiffArtifact.FileChange::path)
                .filter(path -> PathGlob.matchesAny(path, policy.manualReviewGlobs()))
                .distinct().sorted().toList();
        if (!manual.isEmpty()) {
            return decision(policy, artifacts, GateDecisionType.MANUAL_APPROVAL,
                    List.of(GateReasonCode.POLICY_REQUIRES_REVIEW), "Policy review files: " + String.join(", ", manual));
        }
        if (policy.alwaysRequireApproval()) {
            return decision(policy, artifacts, GateDecisionType.MANUAL_APPROVAL,
                    List.of(GateReasonCode.POLICY_REQUIRES_REVIEW), "Policy requires manual approval");
        }
        return decision(policy, artifacts, GateDecisionType.PASS, List.of(GateReasonCode.PASS), "Gate passed");
    }

    private static List<SideGitDiffArtifact> diffPayloads(Map<ArtifactKind, List<ArtifactEnvelope<?>>> byKind) {
        return byKind.getOrDefault(ArtifactKind.SIDE_GIT_DIFF, List.of()).stream()
                .map(ArtifactEnvelope::payload).filter(SideGitDiffArtifact.class::isInstance)
                .map(SideGitDiffArtifact.class::cast).toList();
    }

    private static List<CommandReceiptArtifact> commandPayloads(Map<ArtifactKind, List<ArtifactEnvelope<?>>> byKind) {
        return byKind.getOrDefault(ArtifactKind.COMMAND_RECEIPT, List.of()).stream()
                .map(ArtifactEnvelope::payload).filter(CommandReceiptArtifact.class::isInstance)
                .map(CommandReceiptArtifact.class::cast).toList();
    }

    private static List<TestReportArtifact> testPayloads(Map<ArtifactKind, List<ArtifactEnvelope<?>>> byKind) {
        return byKind.getOrDefault(ArtifactKind.TEST_REPORT, List.of()).stream()
                .map(ArtifactEnvelope::payload).filter(TestReportArtifact.class::isInstance)
                .map(TestReportArtifact.class::cast).toList();
    }

    private static List<ExecutionResultArtifact> executionResultPayloads(
            Map<ArtifactKind, List<ArtifactEnvelope<?>>> byKind) {
        return byKind.getOrDefault(ArtifactKind.EXECUTION_RESULT, List.of()).stream()
                .map(ArtifactEnvelope::payload).filter(ExecutionResultArtifact.class::isInstance)
                .map(ExecutionResultArtifact.class::cast).toList();
    }

    private static boolean matches(ExecutionResultArtifact result, ExecutionResultAssertion assertion) {
        com.fasterxml.jackson.databind.JsonNode actual = result.at(assertion.jsonPointer());
        return switch (assertion.operator()) {
            case EXISTS -> !actual.isMissingNode();
            case VALUE_EQUALS -> !actual.isMissingNode() && actual.isValueNode()
                    && assertion.expectedValue().equals(actual.asText());
            case STRING_CONTAINS -> actual.isTextual()
                    && actual.textValue().contains(assertion.expectedValue());
        };
    }

    private static GateDecision decision(GatePolicy policy, List<ArtifactEnvelope<?>> artifacts,
                                         GateDecisionType type, List<GateReasonCode> reasons, String summary) {
        List<String> hashes = artifacts.stream().map(ArtifactEnvelope::payloadSha256).sorted().toList();
        Map<String, Object> fingerprintInput = new java.util.TreeMap<>();
        fingerprintInput.put("policy", policy);
        fingerprintInput.put("artifactHashes", hashes);
        fingerprintInput.put("decision", type);
        fingerprintInput.put("reasonCodes", new TreeSet<>(reasons.stream().map(Enum::name).toList()));
        String fingerprint = ArtifactContracts.sha256(ArtifactContracts.canonicalJson(fingerprintInput));
        return new GateDecision(type, reasons, summary, fingerprint);
    }
}
