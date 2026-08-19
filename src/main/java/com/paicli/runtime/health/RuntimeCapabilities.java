package com.paicli.runtime.health;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * An immutable point-in-time view of all runtime capabilities.
 */
public final class RuntimeCapabilities {
    private final String observedAt;
    private final Map<String, RuntimeCapability> capabilities;
    private final RuntimeCapabilityStatus status;

    public RuntimeCapabilities(Instant observedAt, Map<String, RuntimeCapability> capabilities) {
        this(observedAt == null ? Instant.now().toString() : observedAt.toString(), capabilities);
    }

    public RuntimeCapabilities(String observedAt, Map<String, RuntimeCapability> capabilities) {
        this.observedAt = observedAt == null || observedAt.isBlank() ? Instant.now().toString() : observedAt;
        this.capabilities = immutableCapabilities(capabilities);
        this.status = aggregateStatus(this.capabilities);
    }

    @JsonProperty("observed_at")
    public String observedAt() {
        return observedAt;
    }

    @JsonProperty("capabilities")
    public Map<String, RuntimeCapability> capabilities() {
        return capabilities;
    }

    @JsonProperty("status")
    public RuntimeCapabilityStatus status() {
        return status;
    }

    public RuntimeCapability capability(String name) {
        if (name == null) {
            return null;
        }
        return capabilities.get(name.trim().toLowerCase(java.util.Locale.ROOT));
    }

    private static Map<String, RuntimeCapability> immutableCapabilities(Map<String, RuntimeCapability> source) {
        Map<String, RuntimeCapability> copied = new LinkedHashMap<>();
        if (source != null) {
            source.forEach((name, capability) -> {
                if (capability != null) {
                    String key = name == null || name.isBlank() ? capability.name() : name;
                    copied.put(key.trim().toLowerCase(java.util.Locale.ROOT), capability);
                }
            });
        }
        return Collections.unmodifiableMap(copied);
    }

    private static RuntimeCapabilityStatus aggregateStatus(Map<String, RuntimeCapability> components) {
        Objects.requireNonNull(components, "components");
        RuntimeCapability core = components.get("core");
        if (core != null && core.status() == RuntimeCapabilityStatus.DOWN) {
            return RuntimeCapabilityStatus.DOWN;
        }
        boolean degraded = false;
        for (RuntimeCapability component : components.values()) {
            if (component.status() == RuntimeCapabilityStatus.DOWN
                    || component.status() == RuntimeCapabilityStatus.DEGRADED) {
                degraded = true;
            }
        }
        return degraded ? RuntimeCapabilityStatus.DEGRADED : RuntimeCapabilityStatus.READY;
    }
}
