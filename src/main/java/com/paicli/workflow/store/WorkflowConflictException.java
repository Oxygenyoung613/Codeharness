package com.paicli.workflow.store;

/**
 * A durable workflow state conflict that is safe to expose as an HTTP 409.
 *
 * <p>This deliberately does not cover infrastructure failures such as an
 * unavailable SQLite database. API adapters can therefore distinguish a
 * client-retryable state race from a server-side failure.</p>
 */
public final class WorkflowConflictException extends IllegalStateException {
    public WorkflowConflictException(String message) {
        super(message);
    }
}
