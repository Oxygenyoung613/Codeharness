package com.paicli.workflow.model;

import java.util.List;

public record StepAction(ActionType type, String prompt, List<String> argv) {
    public StepAction {
        type = type == null ? ActionType.PAICLI_TASK : type;
        prompt = prompt == null ? "" : prompt;
        argv = argv == null ? List.of() : List.copyOf(argv);
    }

    public static StepAction paicliTask(String prompt) {
        return new StepAction(ActionType.PAICLI_TASK, prompt, List.of());
    }

    public static StepAction command(List<String> argv) {
        return new StepAction(ActionType.COMMAND, "", argv);
    }

    public enum ActionType {
        PAICLI_TASK,
        COMMAND,
        NOOP
    }
}
