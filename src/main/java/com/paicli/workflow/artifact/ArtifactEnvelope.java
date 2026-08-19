package com.paicli.workflow.artifact;

import java.time.Instant;

public record ArtifactEnvelope<T>(
        String artifactId,
        int schemaVersion,
        ArtifactKind kind,
        String runId,
        String stepId,
        int attempt,
        String producer,
        Instant createdAt,
        String payloadSha256,
        T payload
) {
    public ArtifactEnvelope {
        if (artifactId == null || artifactId.isBlank()) {
            throw new IllegalArgumentException("artifactId cannot be blank");
        }
        if (kind == null || runId == null || runId.isBlank() || stepId == null || stepId.isBlank()) {
            throw new IllegalArgumentException("artifact association cannot be blank");
        }
        if (attempt < 1) {
            throw new IllegalArgumentException("artifact attempt must be at least 1");
        }
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }
}
