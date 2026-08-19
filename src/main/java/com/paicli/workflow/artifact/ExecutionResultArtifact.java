package com.paicli.workflow.artifact;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Immutable, hash-bound representation of the value returned by a step executor.
 * Assertions address values in {@code result} with RFC 6901 JSON Pointers.
 */
public record ExecutionResultArtifact(JsonNode result) {
    public ExecutionResultArtifact {
        if (result == null || result.isNull() || result.isMissingNode()) {
            throw new IllegalArgumentException("execution result cannot be null or missing");
        }
        result = result.deepCopy();
    }

    @Override
    public JsonNode result() {
        return result.deepCopy();
    }

    public JsonNode at(String jsonPointer) {
        return result.at(jsonPointer).deepCopy();
    }
}
