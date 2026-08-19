package com.paicli.workflow.model;

public class IllegalStepTransitionException extends IllegalStateException {
    public IllegalStepTransitionException(StepStatus from, StepStatus to) {
        super("Illegal workflow step transition: " + from + " -> " + to);
    }
}
