package com.paicli.workflow.artifact;

import java.util.Comparator;
import java.util.List;

public record SideGitDiffArtifact(String baseCommit, String headCommit, List<FileChange> files) {
    public SideGitDiffArtifact {
        files = files == null ? List.of() : files.stream()
                .sorted(Comparator.comparing(FileChange::path))
                .toList();
    }

    public record FileChange(
            String path,
            ChangeType changeType,
            String oldBlobSha,
            String newBlobSha,
            int additions,
            int deletions,
            boolean binary
    ) {
    }

    public enum ChangeType {
        ADD,
        MODIFY,
        DELETE,
        RENAME,
        COPY
    }
}
