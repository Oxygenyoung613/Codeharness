package com.paicli.workflow.artifact;

import com.paicli.snapshot.SideGitManager;
import com.paicli.snapshot.SnapshotConfig;
import com.paicli.snapshot.TurnSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SideGitDiffArtifactCollectorTest {
    @TempDir
    Path tempDir;

    @Test
    void producesStableStepDiffWithoutTouchingUserGit() throws Exception {
        Path project = tempDir.resolve("project");
        Files.createDirectories(project.resolve(".git"));
        Files.writeString(project.resolve("a.txt"), "before\n");
        Path userHead = project.resolve(".git/HEAD");
        Files.writeString(userHead, "ref: refs/heads/main\n");
        SideGitManager sideGit = new SideGitManager(project,
                new SnapshotConfig(true, tempDir.resolve("snapshots"), 20, List.of(".git", "target")));
        TurnSnapshot before = sideGit.snapshotStepBefore("run", "step", 1);
        Files.writeString(project.resolve("a.txt"), "after\n");
        Files.writeString(project.resolve("b.txt"), "new\n");
        TurnSnapshot after = sideGit.snapshotStepAfter("run", "step", 1);

        ArtifactEnvelope<SideGitDiffArtifact> artifact = new StepArtifactCollector(sideGit)
                .collectDiff("run", "step", 1, before, after);

        assertTrue(ArtifactContracts.isValid(artifact, "run", "step", 1));
        assertEquals(List.of("a.txt", "b.txt"), artifact.payload().files().stream()
                .map(SideGitDiffArtifact.FileChange::path).toList());
        assertEquals("ref: refs/heads/main\n", Files.readString(userHead));
    }
}
