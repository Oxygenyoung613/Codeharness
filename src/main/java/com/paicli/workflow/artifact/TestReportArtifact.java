package com.paicli.workflow.artifact;

import java.util.List;

public record TestReportArtifact(
        String commandArtifactId,
        List<String> sourceFiles,
        int tests,
        int failures,
        int errors,
        int skipped,
        long durationMillis,
        List<FailedCase> failedCases
) {
    public TestReportArtifact {
        sourceFiles = sourceFiles == null ? List.of() : List.copyOf(sourceFiles);
        failedCases = failedCases == null ? List.of() : List.copyOf(failedCases);
    }

    public record FailedCase(String className, String name, String type, String message) {
    }
}
