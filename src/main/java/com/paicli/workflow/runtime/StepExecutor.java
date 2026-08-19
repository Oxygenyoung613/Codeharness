package com.paicli.workflow.runtime;

@FunctionalInterface
public interface StepExecutor {
    StepExecutionOutcome execute(StepExecutionContext context) throws Exception;
}
