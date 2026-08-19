package com.paicli.runtime.health;

/**
 * A capability state exposed by the runtime health endpoints.
 *
 * <p>{@link #DISABLED} means that the capability has not been configured.
 * {@link #DEGRADED} means that the runtime remains usable, but a requested
 * capability is not fully available. {@link #DOWN} is reserved for a
 * configured local or remote dependency that is known to be unavailable.</p>
 */
public enum RuntimeCapabilityStatus {
    READY,
    DEGRADED,
    DOWN,
    DISABLED;

    public boolean isAvailable() {
        return this == READY;
    }

    public boolean isEnabled() {
        return this != DISABLED;
    }
}
