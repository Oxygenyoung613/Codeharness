package com.paicli.workflow.runtime;

import java.util.Map;

public record StepExecutionOutcome(String summary, Map<String, Object> metadata) {
    public StepExecutionOutcome {
        summary = summary == null ? "" : summary;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public static StepExecutionOutcome completed(String summary) {
        return new StepExecutionOutcome(summary, Map.of());
    }
}
