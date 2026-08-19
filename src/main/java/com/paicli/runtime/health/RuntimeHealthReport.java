package com.paicli.runtime.health;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JSON-friendly response model for a live or readiness health endpoint.
 */
public final class RuntimeHealthReport {
    private final String check;
    private final RuntimeCapabilityStatus status;
    private final String checkedAt;
    private final Map<String, RuntimeCapability> components;

    public RuntimeHealthReport(String check, RuntimeCapabilityStatus status,
                               Instant checkedAt, Map<String, RuntimeCapability> components) {
        this(check, status, checkedAt == null ? Instant.now().toString() : checkedAt.toString(), components);
    }

    public RuntimeHealthReport(String check, RuntimeCapabilityStatus status,
                               String checkedAt, Map<String, RuntimeCapability> components) {
        if (check == null || check.isBlank()) {
            throw new IllegalArgumentException("Health check name must not be blank");
        }
        this.check = check;
        this.status = status == null ? RuntimeCapabilityStatus.DOWN : status;
        this.checkedAt = checkedAt == null || checkedAt.isBlank() ? Instant.now().toString() : checkedAt;
        this.components = Collections.unmodifiableMap(new LinkedHashMap<>(components == null ? Map.of() : components));
    }

    @JsonProperty("check")
    public String check() {
        return check;
    }

    @JsonProperty("status")
    public RuntimeCapabilityStatus status() {
        return status;
    }

    @JsonProperty("checked_at")
    public String checkedAt() {
        return checkedAt;
    }

    @JsonProperty("components")
    public Map<String, RuntimeCapability> components() {
        return components;
    }
}
