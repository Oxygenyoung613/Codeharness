package com.paicli.workflow.artifact;

import java.time.Instant;
import java.util.List;

public record CommandReceiptArtifact(
        String commandId,
        List<String> argv,
        String cwd,
        Instant startedAt,
        Instant finishedAt,
        long durationMillis,
        Integer exitCode,
        boolean timedOut,
        boolean canceled,
        String stdoutPreview,
        String stderrPreview,
        boolean stdoutTruncated,
        boolean stderrTruncated,
        String stdoutSha256,
        String stderrSha256
) {
    public CommandReceiptArtifact {
        argv = argv == null ? List.of() : List.copyOf(argv);
        stdoutPreview = stdoutPreview == null ? "" : stdoutPreview;
        stderrPreview = stderrPreview == null ? "" : stderrPreview;
    }

    public boolean succeeded() {
        return !timedOut && !canceled && exitCode != null && exitCode == 0;
    }
}
