package com.paicli.workflow.observability;

import com.paicli.workflow.artifact.ArtifactKind;
import com.paicli.workflow.gate.GateDecision;
import com.paicli.workflow.gate.GateDecisionType;
import com.paicli.workflow.gate.GateReasonCode;
import com.paicli.workflow.model.WorkflowStatus;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowMetricsTest {

    @Test
    void recordsAllWorkflowMetricFamiliesAndScrapesPrometheusText() {
        WorkflowMetrics metrics = WorkflowMetrics.prometheus();

        metrics.recordWorkflowStarted();
        metrics.recordWorkflowStarted();
        metrics.recordWorkflowCompleted(WorkflowStatus.SUCCEEDED, Duration.ofMillis(750));
        metrics.recordWorkflowCompleted(WorkflowStatus.FAILED, Duration.ofSeconds(3));
        metrics.recordGateDecision(new GateDecision(GateDecisionType.RETRY,
                List.of(GateReasonCode.TEST_FAILED), "tests failed", "fingerprint"));
        metrics.recordRecovery(WorkflowMetrics.RecoveryOutcome.RECOVERED);
        metrics.recordLlmRequest("DeepSeek", "deepseek-v4-flash", WorkflowMetrics.LlmOutcome.SUCCESS,
                Duration.ofMillis(420));
        metrics.recordSqliteBusyRetry("transaction");

        assertEquals(2.0, metrics.meterRegistry().get("paicli.workflow").counter().count());
        assertEquals(1.0, metrics.meterRegistry().get("paicli.workflow.success").counter().count());
        assertEquals(1.0, metrics.meterRegistry().get("paicli.gate.decisions")
                .tag("decision", "retry").counter().count());
        assertEquals(1.0, metrics.meterRegistry().get("paicli.artifact.validation.failures")
                .tag("artifact_kind", "test_report").counter().count());
        assertEquals(1.0, metrics.meterRegistry().get("paicli.workflow.recovery")
                .tag("outcome", "recovered").counter().count());
        Timer llm = metrics.meterRegistry().get("paicli.llm.duration")
                .tags("provider", "deepseek", "model", "deepseek-v4-flash", "outcome", "success")
                .timer();
        assertEquals(1L, llm.count());
        assertEquals(420.0, llm.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS), 0.001);

        String scrape = metrics.scrape();
        assertTrue(scrape.contains("paicli_workflow_total 2.0"));
        assertTrue(scrape.contains("paicli_workflow_success_total 1.0"));
        assertTrue(scrape.contains("paicli_workflow_duration_seconds_bucket"));
        assertTrue(scrape.contains("paicli_gate_decisions_total"));
        assertTrue(scrape.contains("paicli_artifact_validation_failures_total"));
        assertTrue(scrape.contains("paicli_workflow_recovery_total"));
        assertTrue(scrape.contains("paicli_llm_duration_seconds_bucket"));
        assertTrue(scrape.contains("paicli_sqlite_busy_retries_total"));
    }

    @Test
    void registryIsSafeForConcurrentRecorders() throws Exception {
        WorkflowMetrics metrics = WorkflowMetrics.prometheus();
        int workers = 8;
        int iterations = 100;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        try {
            for (int worker = 0; worker < workers; worker++) {
                executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        metrics.recordWorkflowStarted();
                        metrics.recordSqliteBusyRetry("transaction");
                    }
                    return null;
                });
            }
            start.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }

        assertEquals(800.0, metrics.meterRegistry().get("paicli.workflow").counter().count());
        assertEquals(800.0, metrics.meterRegistry().get("paicli.sqlite.busy.retries")
                .tag("operation", "transaction").counter().count());
    }

    @Test
    void rejectsNonTerminalCompletionAndNegativeDurations() {
        WorkflowMetrics metrics = WorkflowMetrics.prometheus();

        assertThrows(IllegalArgumentException.class,
                () -> metrics.recordWorkflowCompleted(WorkflowStatus.RUNNING, Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> metrics.recordLlmRequest("deepseek", "model", WorkflowMetrics.LlmOutcome.ERROR,
                        Duration.ofMillis(-1)));
    }
}
