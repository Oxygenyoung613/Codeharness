package com.paicli.workflow.gate;

import java.util.List;

public record GatePolicy(
        boolean requireDiff,
        List<String> allowedPathGlobs,
        List<CommandSpec> commands,
        List<String> testReportGlobs,
        boolean requireTestReport,
        OutOfScopeDiffDecision outOfScopeDiffDecision,
        List<String> manualReviewGlobs,
        boolean alwaysRequireApproval,
        List<ExecutionResultAssertion> executionResultAssertions
) {
    public GatePolicy(boolean requireDiff, List<String> allowedPathGlobs, List<CommandSpec> commands,
                      List<String> testReportGlobs, boolean requireTestReport,
                      OutOfScopeDiffDecision outOfScopeDiffDecision, List<String> manualReviewGlobs) {
        this(requireDiff, allowedPathGlobs, commands, testReportGlobs, requireTestReport,
                outOfScopeDiffDecision, manualReviewGlobs, false, List.of());
    }

    public GatePolicy(boolean requireDiff, List<String> allowedPathGlobs, List<CommandSpec> commands,
                      List<String> testReportGlobs, boolean requireTestReport,
                      OutOfScopeDiffDecision outOfScopeDiffDecision, List<String> manualReviewGlobs,
                      boolean alwaysRequireApproval) {
        this(requireDiff, allowedPathGlobs, commands, testReportGlobs, requireTestReport,
                outOfScopeDiffDecision, manualReviewGlobs, alwaysRequireApproval, List.of());
    }

    public GatePolicy {
        allowedPathGlobs = allowedPathGlobs == null ? List.of() : List.copyOf(allowedPathGlobs);
        commands = commands == null ? List.of() : List.copyOf(commands);
        testReportGlobs = testReportGlobs == null ? List.of() : List.copyOf(testReportGlobs);
        outOfScopeDiffDecision = outOfScopeDiffDecision == null
                ? OutOfScopeDiffDecision.MANUAL_APPROVAL : outOfScopeDiffDecision;
        manualReviewGlobs = manualReviewGlobs == null ? List.of() : List.copyOf(manualReviewGlobs);
        executionResultAssertions = executionResultAssertions == null
                ? List.of() : List.copyOf(executionResultAssertions);
        if (executionResultAssertions.stream().map(ExecutionResultAssertion::id).distinct().count()
                != executionResultAssertions.size()) {
            throw new IllegalArgumentException("execution result assertion ids must be unique");
        }
        // Older frozen definitions represented manual review only with the ** sentinel.
        alwaysRequireApproval = alwaysRequireApproval || (!requireDiff && commands.isEmpty()
                && !requireTestReport && allowedPathGlobs.isEmpty() && manualReviewGlobs.equals(List.of("**")));
        if (requireTestReport && commands.isEmpty()) {
            throw new IllegalArgumentException("requireTestReport needs at least one verification command");
        }
    }

    public static GatePolicy manualReview() {
        return new GatePolicy(false, List.of(), List.of(), List.of(), false,
                OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of("**"), true, List.of());
    }

    public static GatePolicy passWithoutEvidence() {
        return new GatePolicy(false, List.of("**"), List.of(), List.of(), false,
                OutOfScopeDiffDecision.MANUAL_APPROVAL, List.of(), false, List.of());
    }
}
