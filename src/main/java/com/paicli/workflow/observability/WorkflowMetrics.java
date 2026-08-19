package com.paicli.workflow.observability;

import com.paicli.workflow.artifact.ArtifactKind;
import com.paicli.workflow.gate.GateDecision;
import com.paicli.workflow.gate.GateReasonCode;
import com.paicli.workflow.model.WorkflowStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

/**
 * Low-cardinality metrics recorder for the durable workflow runtime.
 *
 * <p>The global instance is convenient for production wiring. Tests can use
 * {@link #prometheus()} to get an isolated registry. Run IDs, step IDs, error
 * messages and artifact IDs are deliberately excluded from labels.</p>
 */
public final class WorkflowMetrics {
    public static final String PROMETHEUS_CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    public enum RecoveryOutcome {
        RECOVERED,
        SKIPPED,
        FAILED
    }

    public enum LlmOutcome {
        SUCCESS,
        ERROR,
        TIMEOUT,
        CANCELED
    }

    private static final Duration[] WORKFLOW_SLOS = {
            Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(5),
            Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(1),
            Duration.ofMinutes(5)
    };
    private static final Duration[] LLM_SLOS = {
            Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
            Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(30), Duration.ofMinutes(1)
    };

    private final MeterRegistry registry;
    private final PrometheusMeterRegistry prometheusRegistry;

    public WorkflowMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.prometheusRegistry = registry instanceof PrometheusMeterRegistry prometheus ? prometheus : null;
    }

    /** Returns the process-wide Prometheus recorder used by runtime adapters. */
    public static WorkflowMetrics global() {
        return GlobalHolder.INSTANCE;
    }

    /** Creates a recorder with its own registry, primarily for tests and embedded runtimes. */
    public static WorkflowMetrics prometheus() {
        return new WorkflowMetrics(new PrometheusMeterRegistry(PrometheusConfig.DEFAULT));
    }

    /** Counts a newly submitted workflow. Call once after durable creation succeeds. */
    public void recordWorkflowStarted() {
        counter("paicli.workflow", "Durably created workflows").increment();
    }

    /** Records a terminal workflow and its full end-to-end duration. */
    public void recordWorkflowCompleted(WorkflowStatus status, Duration duration) {
        Objects.requireNonNull(status, "status");
        requireTerminal(status);
        requireDuration(duration);
        if (status == WorkflowStatus.SUCCEEDED) {
            counter("paicli.workflow.success", "Successfully completed workflows").increment();
        }
        Timer.builder("paicli.workflow.duration")
                .description("End-to-end workflow duration")
                .tag("outcome", tag(status))
                .publishPercentileHistogram()
                .serviceLevelObjectives(WORKFLOW_SLOS)
                .register(registry)
                .record(duration);
    }

    /** Counts one deterministic Gate decision. The first reason is a bounded diagnostic label. */
    public void recordGateDecision(GateDecision decision) {
        Objects.requireNonNull(decision, "decision");
        GateReasonCode primary = decision.reasonCodes().isEmpty() ? null : decision.reasonCodes().get(0);
        String reason = primary == null ? "none" : tag(primary);
        counter("paicli.gate.decisions", "Artifact Gate decisions",
                "decision", tag(decision.type()), "reason", reason).increment();
        ArtifactKind failedKind = primary == null ? null : switch (primary) {
            case ARTIFACT_INVALID_OR_MISSING -> null;
            case DIFF_OUT_OF_SCOPE, EXPECTED_DIFF_MISSING -> ArtifactKind.SIDE_GIT_DIFF;
            case COMMAND_FAILED -> ArtifactKind.COMMAND_RECEIPT;
            case TEST_REPORT_MISSING, TEST_FAILED -> ArtifactKind.TEST_REPORT;
            case EXECUTION_RESULT_MISSING, EXECUTION_RESULT_ASSERTION_FAILED -> ArtifactKind.EXECUTION_RESULT;
            case PASS, POLICY_REQUIRES_REVIEW, SIDE_EFFECT_UNCERTAIN -> null;
        };
        if (primary != null && failedKind != null) {
            recordArtifactValidationFailure(failedKind, primary);
        } else if (primary == GateReasonCode.ARTIFACT_INVALID_OR_MISSING) {
            recordArtifactValidationFailure(null, primary);
        }
    }

    /** Counts an artifact validation failure without attaching per-run identifiers. */
    public void recordArtifactValidationFailure(ArtifactKind kind, GateReasonCode reason) {
        counter("paicli.artifact.validation.failures", "Artifact validation failures",
                "artifact_kind", tag(kind), "reason", tag(reason)).increment();
    }

    /** Counts one attempted recovery outcome. */
    public void recordRecovery(RecoveryOutcome outcome) {
        counter("paicli.workflow.recovery", "Workflow step recovery outcomes",
                "outcome", tag(Objects.requireNonNull(outcome, "outcome"))).increment();
    }

    /** Records one LLM request duration. Provider and model must be stable configuration values. */
    public void recordLlmRequest(String provider, String model, LlmOutcome outcome, Duration duration) {
        requireDuration(duration);
        Timer.builder("paicli.llm.duration")
                .description("LLM request duration")
                .tags("provider", stableTag(provider), "model", stableTag(model),
                        "outcome", tag(Objects.requireNonNull(outcome, "outcome")))
                .publishPercentileHistogram()
                .serviceLevelObjectives(LLM_SLOS)
                .register(registry)
                .record(duration);
    }

    /** Counts an actual SQLITE_BUSY retry, not the initial transaction attempt. */
    public void recordSqliteBusyRetry(String operation) {
        counter("paicli.sqlite.busy.retries", "SQLite busy retries",
                "operation", stableTag(operation)).increment();
    }

    /** Returns Prometheus 0.0.4 text suitable for an HTTP {@code /metrics} response. */
    public String scrape() {
        if (prometheusRegistry == null) {
            throw new IllegalStateException("This recorder is not backed by a Prometheus registry");
        }
        return prometheusRegistry.scrape();
    }

    MeterRegistry meterRegistry() {
        return registry;
    }

    private Counter counter(String name, String description, String... tags) {
        return Counter.builder(name).description(description).tags(tags).register(registry);
    }

    private static void requireTerminal(WorkflowStatus status) {
        if (status != WorkflowStatus.SUCCEEDED
                && status != WorkflowStatus.FAILED
                && status != WorkflowStatus.CANCELED) {
            throw new IllegalArgumentException("Workflow metrics require a terminal status: " + status);
        }
    }

    private static void requireDuration(Duration duration) {
        Objects.requireNonNull(duration, "duration");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("Duration must not be negative");
        }
    }

    private static String tag(Enum<?> value) {
        return value == null ? "unknown" : value.name().toLowerCase(Locale.ROOT);
    }

    private static String stableTag(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        return trimmed.length() <= 80 ? trimmed : trimmed.substring(0, 80);
    }

    private static final class GlobalHolder {
        private static final WorkflowMetrics INSTANCE = WorkflowMetrics.prometheus();
    }
}
