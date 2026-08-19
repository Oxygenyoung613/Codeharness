package com.paicli.workflow.runtime;

import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.WorkflowDefinition;

import java.nio.file.Path;

public record StepExecutionContext(
        WorkflowDefinition workflow,
        StepDefinition step,
        int attempt,
        Path projectRoot
) {
}
