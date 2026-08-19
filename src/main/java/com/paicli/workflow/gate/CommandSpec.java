package com.paicli.workflow.gate;

import java.util.List;

public record CommandSpec(String id, List<String> argv, long timeoutSeconds) {
    public CommandSpec {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("command id cannot be blank");
        }
        argv = argv == null ? List.of() : List.copyOf(argv);
        if (argv.isEmpty()) {
            throw new IllegalArgumentException("command argv cannot be empty");
        }
        timeoutSeconds = timeoutSeconds <= 0 ? 300 : timeoutSeconds;
    }
}
