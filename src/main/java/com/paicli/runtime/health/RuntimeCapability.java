package com.paicli.runtime.health;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One no-secret capability entry returned from the runtime health model.
 */
public record RuntimeCapability(
        String name,
        RuntimeCapabilityStatus status,
        String summary,
        Map<String, Object> details
) {
    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i).*(api[_-]?key|token|secret|password|passwd|authorization|credential).*"
    );
    private static final Pattern BEARER_VALUE = Pattern.compile("(?i)(bearer\\s+)[^\\s,;]+" );
    private static final Pattern NAMED_SECRET_VALUE = Pattern.compile(
            "(?i)((?:[a-z0-9_.-]*?(?:api[_-]?key|token|secret|password|passwd|authorization|credential))\\s*[=:]\\s*)(?!bearer\\b)[^\\s,;]+"
    );
    private static final Pattern OPENAI_STYLE_KEY = Pattern.compile("(?i)\\bsk-[a-z0-9_-]{8,}\\b");
    private static final int MAX_TEXT_LENGTH = 256;

    public RuntimeCapability {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Capability name must not be blank");
        }
        name = name.trim().toLowerCase(Locale.ROOT);
        status = Objects.requireNonNull(status, "status");
        summary = sanitizeText(summary == null || summary.isBlank() ? status.name() : summary);
        details = Collections.unmodifiableMap(sanitizeDetails(details));
    }

    public static RuntimeCapability ready(String name, String summary) {
        return new RuntimeCapability(name, RuntimeCapabilityStatus.READY, summary, Map.of());
    }

    public static RuntimeCapability degraded(String name, String summary) {
        return new RuntimeCapability(name, RuntimeCapabilityStatus.DEGRADED, summary, Map.of());
    }

    public static RuntimeCapability down(String name, String summary) {
        return new RuntimeCapability(name, RuntimeCapabilityStatus.DOWN, summary, Map.of());
    }

    public static RuntimeCapability disabled(String name, String summary) {
        return new RuntimeCapability(name, RuntimeCapabilityStatus.DISABLED, summary, Map.of());
    }

    private static Map<String, Object> sanitizeDetails(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            if (key == null || SENSITIVE_KEY.matcher(key).matches()) {
                return;
            }
            Object sanitized = sanitizeValue(value);
            if (sanitized != null) {
                safe.put(key, sanitized);
            }
        });
        return safe;
    }

    private static Object sanitizeValue(Object value) {
        if (value == null || value instanceof Boolean || value instanceof Number) {
            return value;
        }
        if (value instanceof CharSequence sequence) {
            return sanitizeText(sequence.toString());
        }
        if (value instanceof Map<?, ?> nested) {
            Map<String, Object> values = new LinkedHashMap<>();
            nested.forEach((key, nestedValue) -> {
                if (key == null || SENSITIVE_KEY.matcher(String.valueOf(key)).matches()) {
                    return;
                }
                Object sanitized = sanitizeValue(nestedValue);
                if (sanitized != null) {
                    values.put(String.valueOf(key), sanitized);
                }
            });
            return Collections.unmodifiableMap(values);
        }
        if (value instanceof Iterable<?> values) {
            List<Object> safe = new ArrayList<>();
            for (Object item : values) {
                Object sanitized = sanitizeValue(item);
                if (sanitized != null) {
                    safe.add(sanitized);
                }
            }
            return Collections.unmodifiableList(safe);
        }
        return sanitizeText(String.valueOf(value));
    }

    private static String sanitizeText(String value) {
        if (value == null) {
            return "";
        }
        String sanitized = BEARER_VALUE.matcher(value).replaceAll("$1[redacted]");
        sanitized = NAMED_SECRET_VALUE.matcher(sanitized).replaceAll("$1[redacted]");
        sanitized = OPENAI_STYLE_KEY.matcher(sanitized).replaceAll("[redacted]");
        if (sanitized.length() > MAX_TEXT_LENGTH) {
            return sanitized.substring(0, MAX_TEXT_LENGTH - 3) + "...";
        }
        return sanitized;
    }
}
