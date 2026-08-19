package com.paicli.workflow.artifact;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArtifactContractTest {
    @Test
    void validatesTrustedProducerAssociationAndCanonicalHash() {
        SideGitDiffArtifact payload = new SideGitDiffArtifact("a", "b", List.of(
                new SideGitDiffArtifact.FileChange("src/A.java", SideGitDiffArtifact.ChangeType.MODIFY,
                        "old", "new", 1, 1, false)));
        ArtifactEnvelope<SideGitDiffArtifact> artifact = ArtifactContracts.envelope(
                ArtifactKind.SIDE_GIT_DIFF, "run", "step", 1, ArtifactContracts.SIDE_GIT_PRODUCER, payload);

        assertTrue(ArtifactContracts.isValid(artifact, "run", "step", 1));
        assertEquals(artifact.payloadSha256(), ArtifactContracts.payloadSha256(payload));
        assertFalse(ArtifactContracts.isValid(artifact, "run", "step", 2));

        ArtifactEnvelope<SideGitDiffArtifact> tampered = new ArtifactEnvelope<>(artifact.artifactId(),
                artifact.schemaVersion(), artifact.kind(), artifact.runId(), artifact.stepId(), artifact.attempt(),
                artifact.producer(), artifact.createdAt(), artifact.payloadSha256(),
                new SideGitDiffArtifact("a", "c", List.of()));
        assertFalse(ArtifactContracts.isValid(tampered, "run", "step", 1));
    }

    @Test
    void freezesExecutorResultAsTrustedJsonEvidence() {
        Map<String, Object> outcome = new java.util.LinkedHashMap<>();
        outcome.put("summary", "TOKEN-42");
        outcome.put("metadata", Map.of("executor", "paicli-agent"));

        ArtifactEnvelope<ExecutionResultArtifact> artifact = ArtifactContracts.executionResultEnvelope(
                "run", "step", 1, outcome);
        outcome.put("summary", "tampered-after-collection");

        assertEquals(ArtifactKind.EXECUTION_RESULT, artifact.kind());
        assertEquals("TOKEN-42", artifact.payload().at("/summary").asText());
        assertTrue(ArtifactContracts.isValid(artifact, "run", "step", 1));
    }

    @Test
    void rejectsPayloadWhoseRuntimeTypeDoesNotMatchArtifactKind() {
        ArtifactEnvelope<String> wrongType = ArtifactContracts.envelope(ArtifactKind.EXECUTION_RESULT,
                "run", "step", 1, ArtifactContracts.EXECUTION_RESULT_PRODUCER, "not structured evidence");

        assertFalse(ArtifactContracts.isValid(wrongType, "run", "step", 1));
    }
}
