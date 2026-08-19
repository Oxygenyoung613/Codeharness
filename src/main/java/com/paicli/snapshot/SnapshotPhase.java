package com.paicli.snapshot;

public enum SnapshotPhase {
    PRE_TURN("pre-turn"),
    POST_TURN("post-turn"),
    PRE_RESTORE("pre-restore"),
    PRE_STEP("pre-step"),
    POST_STEP("post-step"),
    RECOVERY_POST_STEP("recovery-post-step");

    private final String label;

    SnapshotPhase(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
