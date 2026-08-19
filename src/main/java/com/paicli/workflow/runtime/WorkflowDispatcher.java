package com.paicli.workflow.runtime;

import com.paicli.workflow.model.WorkflowStatus;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationStatus;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationRow;
import com.paicli.workflow.store.WorkflowStore.WorkflowSubmission;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded asynchronous delivery for persisted workflow runs.
 *
 * <p>Queue admission is intentionally separated from run persistence. If the
 * process dies or the queue is full after a successful HTTP 202, the run is
 * still durable in SQLite and {@link #recoverPending()} can enqueue it after a
 * restart. The workflow store's step lease remains the final cross-process
 * concurrency guard.</p>
 */
public final class WorkflowDispatcher implements AutoCloseable {
    public enum DispatchResult {
        QUEUED,
        ALREADY_QUEUED,
        QUEUE_FULL,
        TERMINAL
    }

    private static final int DEFAULT_WORKERS = 2;
    private static final int DEFAULT_QUEUE_CAPACITY = 64;
    private static final int RECOVERY_PAGE_SIZE = 200;
    private static final long DEFAULT_SCAN_INTERVAL_MILLIS = 1_000L;

    private final WorkflowRuntimeService runtime;
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService recoveryScanner;
    private final Set<String> scheduledRuns = ConcurrentHashMap.newKeySet();

    public WorkflowDispatcher(WorkflowRuntimeService runtime) {
        this(runtime, DEFAULT_WORKERS, DEFAULT_QUEUE_CAPACITY);
    }

    public WorkflowDispatcher(WorkflowRuntimeService runtime, int workers, int queueCapacity) {
        this(runtime, workers, queueCapacity, DEFAULT_SCAN_INTERVAL_MILLIS);
    }

    /**
     * Starts the bounded dispatcher without a periodic scan. Intended only for
     * deterministic unit tests; Runtime construction uses the scanning
     * constructors so persisted retries and queue-full work are not stranded.
     */
    public static WorkflowDispatcher forTestsWithoutScanner(WorkflowRuntimeService runtime, int workers,
                                                             int queueCapacity) {
        return new WorkflowDispatcher(runtime, workers, queueCapacity, 0L);
    }

    public WorkflowDispatcher(WorkflowRuntimeService runtime, int workers, int queueCapacity, long scanIntervalMillis) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        if (workers < 1 || workers > 32) {
            throw new IllegalArgumentException("workers must be between 1 and 32");
        }
        if (queueCapacity < 1 || queueCapacity > 10_000) {
            throw new IllegalArgumentException("queueCapacity must be between 1 and 10000");
        }
        if (scanIntervalMillis < 0 || scanIntervalMillis > 60_000
                || (scanIntervalMillis > 0 && scanIntervalMillis < 10)) {
            throw new IllegalArgumentException("scanIntervalMillis must be 0 or between 10 and 60000");
        }
        this.executor = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity), new DispatcherThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
        this.recoveryScanner = scanIntervalMillis == 0 ? null
                : java.util.concurrent.Executors.newSingleThreadScheduledExecutor(new RecoveryThreadFactory());
        if (recoveryScanner != null) {
            recoveryScanner.scheduleWithFixedDelay(this::scanSafely, scanIntervalMillis, scanIntervalMillis,
                    TimeUnit.MILLISECONDS);
        }
    }

    public DispatchResult enqueueSubmission(WorkflowSubmission submission) {
        Objects.requireNonNull(submission, "submission");
        return enqueue(submission.run().id(), submission.operation().operationId());
    }

    public DispatchResult enqueueResume(String runId) {
        return enqueue(runId, null);
    }

    /** Schedules nonterminal persisted work after the Runtime API starts. */
    public int recoverPending() {
        return scanPendingRuns();
    }

    private int scanPendingRuns() {
        int accepted = 0;
        String cursor = null;
        while (true) {
            var page = runtime.activeRuns(cursor, RECOVERY_PAGE_SIZE);
            for (var run : page) {
                // A persisted submission may have been returned with 503 after
                // queue admission failed. Carry its still-pending operation
                // into the later scanner delivery so its durable status does
                // not remain PENDING forever.
                WorkflowOperationRow operation = runtime.operation(run.id());
                String operationId = operation != null && (operation.status() == WorkflowOperationStatus.PENDING
                        || operation.status() == WorkflowOperationStatus.RUNNING)
                        ? operation.operationId() : null;
                DispatchResult result = enqueue(run.id(), operationId);
                if (result == DispatchResult.QUEUED || result == DispatchResult.ALREADY_QUEUED) {
                    accepted++;
                }
            }
            if (page.size() < RECOVERY_PAGE_SIZE) {
                return accepted;
            }
            cursor = page.get(page.size() - 1).id();
        }
    }

    private void scanSafely() {
        try {
            scanPendingRuns();
        } catch (RuntimeException ignored) {
            // A later scan retries durable work; the scanner must never kill its
            // only scheduling thread because one SQLite read temporarily fails.
        }
    }

    public int queuedTasks() {
        return executor.getQueue().size();
    }

    public int queueCapacity() {
        return executor.getQueue().size() + executor.getQueue().remainingCapacity();
    }

    /** True while a run is queued or executing in this process. */
    public boolean isScheduled(String runId) {
        return runId != null && scheduledRuns.contains(runId);
    }

    private DispatchResult enqueue(String runId, String operationId) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId is required");
        }
        var run = runtime.get(runId);
        if (isTerminal(run.status())) {
            return DispatchResult.TERMINAL;
        }
        if (!scheduledRuns.add(runId)) {
            return DispatchResult.ALREADY_QUEUED;
        }
        try {
            executor.execute(() -> execute(runId, operationId));
            return DispatchResult.QUEUED;
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            scheduledRuns.remove(runId);
            return DispatchResult.QUEUE_FULL;
        }
    }

    private void execute(String runId, String operationId) {
        try {
            if (operationId != null) {
                runtime.updateOperation(operationId, WorkflowOperationStatus.RUNNING, null, null);
            }
            var completed = runtime.resume(runId);
            if (operationId != null) {
                if (completed.status() == WorkflowStatus.FAILED) {
                    runtime.updateOperation(operationId, WorkflowOperationStatus.FAILED,
                            "WORKFLOW_FAILED", "Workflow reached FAILED state");
                } else if (completed.status() == WorkflowStatus.CANCELED) {
                    runtime.updateOperation(operationId, WorkflowOperationStatus.FAILED,
                            "WORKFLOW_CANCELED", "Workflow was canceled");
                } else if (completed.status() == WorkflowStatus.SUCCEEDED) {
                    runtime.updateOperation(operationId, WorkflowOperationStatus.COMPLETED, null, null);
                } else if (completed.status() == WorkflowStatus.WAITING_APPROVAL) {
                    // Submission delivery has completed; the run itself remains
                    // paused until an explicit human decision.
                    runtime.updateOperation(operationId, WorkflowOperationStatus.COMPLETED, null, null);
                }
            }
        } catch (Exception error) {
            if (operationId != null) {
                try {
                    runtime.updateOperation(operationId, WorkflowOperationStatus.FAILED,
                            "DISPATCH_EXECUTION_FAILED", safeMessage(error));
                } catch (Exception ignored) {
                    // The durable run remains recoverable even if status reporting fails.
                }
            }
        } finally {
            scheduledRuns.remove(runId);
        }
    }

    private static boolean isTerminal(WorkflowStatus status) {
        return status == WorkflowStatus.SUCCEEDED || status == WorkflowStatus.FAILED
                || status == WorkflowStatus.CANCELED;
    }

    private static String safeMessage(Exception error) {
        // This value is persisted and returned from the control-plane API.
        // Do not copy provider exceptions, local paths, command output or
        // SQLite diagnostics into it.
        return "Workflow execution failed; inspect server logs";
    }

    @Override
    public void close() {
        if (recoveryScanner != null) {
            recoveryScanner.shutdownNow();
        }
        executor.shutdownNow();
        try {
            if (recoveryScanner != null) {
                recoveryScanner.awaitTermination(5, TimeUnit.SECONDS);
            }
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class DispatcherThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "paicli-workflow-dispatch-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    private static final class RecoveryThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "paicli-workflow-recovery-scan");
            thread.setDaemon(true);
            return thread;
        }
    }
}
