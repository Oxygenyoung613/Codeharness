package com.paicli.workflow.gate;

import com.fasterxml.jackson.core.JsonPointer;

/** A deterministic assertion over a value in an ExecutionResultArtifact. */
public record ExecutionResultAssertion(
        String id,
        String jsonPointer,
        Operator operator,
        String expectedValue
) {
    public ExecutionResultAssertion {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("execution result assertion id cannot be blank");
        }
        if (jsonPointer == null || (!jsonPointer.isEmpty() && !jsonPointer.startsWith("/"))) {
            throw new IllegalArgumentException("jsonPointer must be empty or start with '/'");
        }
        try {
            JsonPointer.compile(jsonPointer);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("invalid RFC 6901 jsonPointer: " + jsonPointer, error);
        }
        if (operator == null) {
            throw new IllegalArgumentException("execution result assertion operator cannot be null");
        }
        if (operator != Operator.EXISTS && expectedValue == null) {
            throw new IllegalArgumentException("expectedValue is required for " + operator);
        }
        if (operator == Operator.STRING_CONTAINS && expectedValue.isBlank()) {
            throw new IllegalArgumentException("STRING_CONTAINS expectedValue cannot be blank");
        }
    }

    public static ExecutionResultAssertion exists(String id, String jsonPointer) {
        return new ExecutionResultAssertion(id, jsonPointer, Operator.EXISTS, null);
    }

    public static ExecutionResultAssertion valueEquals(String id, String jsonPointer, String expectedValue) {
        return new ExecutionResultAssertion(id, jsonPointer, Operator.VALUE_EQUALS, expectedValue);
    }

    public static ExecutionResultAssertion stringContains(String id, String jsonPointer, String expectedValue) {
        return new ExecutionResultAssertion(id, jsonPointer, Operator.STRING_CONTAINS, expectedValue);
    }

    public enum Operator {
        EXISTS,
        VALUE_EQUALS,
        STRING_CONTAINS
    }
}
