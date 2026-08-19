package com.paicli.runtime.health;

/**
 * A local capability check. Callers opt into probes explicitly; the default
 * health snapshot only reads in-process configuration and component state.
 */
@FunctionalInterface
public interface RuntimeCapabilityCheck {
    RuntimeCapability check();
}
