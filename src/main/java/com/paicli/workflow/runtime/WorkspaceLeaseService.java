package com.paicli.workflow.runtime;

import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.store.WorkflowRows.StepRow;
import com.paicli.workflow.store.WorkflowStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class WorkspaceLeaseService {
    private final WorkflowStore store;
    private final Duration leaseDuration;
    private final Duration heartbeatInterval;

    public WorkspaceLeaseService(WorkflowStore store) {
        this(store, Duration.ofSeconds(30), Duration.ofSeconds(10));
    }

    public WorkspaceLeaseService(WorkflowStore store, Duration leaseDuration, Duration heartbeatInterval) {
        this.store = store;
        this.leaseDuration = leaseDuration;
        this.heartbeatInterval = heartbeatInterval;
    }

    public Optional<Lease> acquire(StepRow step, Path projectRoot, String ownerId) {
        String projectKey = step.kind() == StepKind.READ_ONLY ? null : projectKey(projectRoot);
        Instant until = Instant.now().plus(leaseDuration);
        if (projectKey != null && !store.acquireWorkspaceLease(projectKey, step.runId(), step.stepId(), ownerId, until)) {
            return Optional.empty();
        }
        Lease lease = new Lease(store, projectKey, step.runId(), step.stepId(), ownerId,
                leaseDuration, heartbeatInterval);
        lease.start();
        return Optional.of(lease);
    }

    public static String projectKey(Path root) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    root.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static final class Lease implements AutoCloseable {
        private final WorkflowStore store;
        private final String projectKey;
        private final String runId;
        private final String stepId;
        private final String ownerId;
        private final Duration leaseDuration;
        private final Duration heartbeatInterval;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "paicli-workflow-lease-heartbeat");
            thread.setDaemon(true);
            return thread;
        });

        private Lease(WorkflowStore store, String projectKey, String runId, String stepId, String ownerId,
                      Duration leaseDuration, Duration heartbeatInterval) {
            this.store = store;
            this.projectKey = projectKey;
            this.runId = runId;
            this.stepId = stepId;
            this.ownerId = ownerId;
            this.leaseDuration = leaseDuration;
            this.heartbeatInterval = heartbeatInterval;
        }

        private void start() {
            heartbeat.scheduleAtFixedRate(this::renew, heartbeatInterval.toMillis(), heartbeatInterval.toMillis(),
                    TimeUnit.MILLISECONDS);
        }

        private void renew() {
            if (closed.get()) {
                return;
            }
            Instant until = Instant.now().plus(leaseDuration);
            store.renewStepLease(runId, stepId, ownerId, until);
            if (projectKey != null) {
                store.renewWorkspaceLease(projectKey, ownerId, until);
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            heartbeat.shutdownNow();
            if (projectKey != null) {
                store.releaseWorkspaceLease(projectKey, ownerId);
            }
            store.releaseStepLease(runId, stepId, ownerId);
        }
    }
}
