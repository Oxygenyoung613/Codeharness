package com.paicli.workflow.artifact;

import com.paicli.snapshot.SideGitManager;
import com.paicli.snapshot.TurnSnapshot;
import com.paicli.workflow.gate.CommandSpec;
import com.paicli.workflow.model.StepDefinition;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class StepArtifactCollector {
    private final SideGitManager sideGit;
    private final StructuredCommandRunner commandRunner;
    private final JunitXmlReportParser reportParser;

    public StepArtifactCollector(SideGitManager sideGit) {
        this(sideGit, new StructuredCommandRunner(), new JunitXmlReportParser());
    }

    public StepArtifactCollector(SideGitManager sideGit, StructuredCommandRunner commandRunner,
                                 JunitXmlReportParser reportParser) {
        this.sideGit = sideGit;
        this.commandRunner = commandRunner;
        this.reportParser = reportParser;
    }

    public ArtifactEnvelope<SideGitDiffArtifact> collectDiff(String runId, String stepId, int attempt,
                                                              TurnSnapshot before, TurnSnapshot after)
            throws Exception {
        if (before == null || after == null) {
            throw new IllegalStateException("Step diff requires enabled pre/post Side-Git snapshots");
        }
        SideGitDiffArtifact payload = sideGit.diff(before.commitId(), after.commitId());
        return ArtifactContracts.envelope(ArtifactKind.SIDE_GIT_DIFF, runId, stepId, attempt,
                ArtifactContracts.SIDE_GIT_PRODUCER, payload);
    }

    public List<ArtifactEnvelope<?>> runVerification(String runId, String stepId, int attempt,
                                                     StepDefinition step, Path projectRoot) throws IOException {
        List<ArtifactEnvelope<?>> artifacts = new ArrayList<>();
        for (CommandSpec command : step.gate().commands()) {
            Map<String, JunitXmlReportParser.ReportFingerprint> before =
                    reportParser.capture(projectRoot, step.gate().testReportGlobs());
            ArtifactEnvelope<CommandReceiptArtifact> receipt =
                    commandRunner.runArtifact(runId, stepId, attempt, command, projectRoot);
            artifacts.add(receipt);
            TestReportArtifact report = reportParser.parseFresh(projectRoot, step.gate().testReportGlobs(),
                    before, receipt.artifactId());
            if (!report.sourceFiles().isEmpty()) {
                artifacts.add(ArtifactContracts.envelope(ArtifactKind.TEST_REPORT, runId, stepId, attempt,
                        ArtifactContracts.JUNIT_PRODUCER, report));
            }
        }
        return List.copyOf(artifacts);
    }
}
