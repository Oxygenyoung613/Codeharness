package com.paicli.workflow.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.workflow.artifact.ArtifactContracts;
import com.paicli.config.RuntimeConfigResolver;
import com.paicli.workflow.artifact.ArtifactEnvelope;
import com.paicli.workflow.artifact.ArtifactKind;
import com.paicli.workflow.artifact.CommandReceiptArtifact;
import com.paicli.workflow.artifact.ExecutionResultArtifact;
import com.paicli.workflow.artifact.SideGitDiffArtifact;
import com.paicli.workflow.artifact.TestReportArtifact;
import com.paicli.workflow.gate.GateDecision;
import com.paicli.workflow.gate.GateDecisionType;
import com.paicli.workflow.gate.GateReasonCode;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepStatus;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.model.WorkflowStatus;
import com.paicli.workflow.observability.WorkflowMetrics;
import com.paicli.workflow.store.WorkflowRows.ApprovalRequestRow;
import com.paicli.workflow.store.WorkflowRows.ApprovalStatus;
import com.paicli.workflow.store.WorkflowRows.StepAttemptRow;
import com.paicli.workflow.store.WorkflowRows.StepRow;
import com.paicli.workflow.store.WorkflowRows.TransitionEvent;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationStatus;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationType;
import com.paicli.workflow.store.WorkflowRows.WorkflowPlanRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowPlanStatus;
import com.paicli.workflow.store.WorkflowRows.WorkflowRunRow;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

public final class SqliteWorkflowStore implements WorkflowStore {
    private static final int MAX_BUSY_RETRIES = 8;
    private final Path dbPath;
    private final ObjectMapper mapper = ArtifactContracts.mapper();
    private final ReentrantLock writeLock = new ReentrantLock(true);
    private volatile boolean closed;

    public SqliteWorkflowStore(Path dbPath) {
        if (dbPath == null) {
            throw new IllegalArgumentException("dbPath cannot be null");
        }
        this.dbPath = dbPath.toAbsolutePath().normalize();
        try {
            Path parent = this.dbPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (Connection connection = openConnection()) {
                new WorkflowSchemaMigrator().migrate(connection);
            }
        } catch (IOException | SQLException e) {
            throw failure("initialize workflow database", e);
        }
    }

    public static SqliteWorkflowStore openDefault(Path projectRoot) {
        Path normalized = projectRoot.toAbsolutePath().normalize();
        String configured = RuntimeConfigResolver.resolve("paicli.workflow.dir", "PAICLI_WORKFLOW_DIR");
        Path root = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".paicli", "workflows")
                : Path.of(configured);
        return new SqliteWorkflowStore(root.resolve(projectKey(normalized)).resolve("workflow.db"));
    }

    public Path dbPath() {
        return dbPath;
    }

    @Override
    public WorkflowRunRow createRun(WorkflowDefinition definition) {
        WorkflowRunRow created = transaction(connection -> insertRun(connection, definition));
        recordWorkflowStartedMetric();
        return created;
    }

    @Override
    public WorkflowSubmission createRunIdempotently(WorkflowDefinition definition, String idempotencyKey,
                                                     String requestSha256) {
        String normalizedKey = requireIdempotencyKey(idempotencyKey);
        if (requestSha256 == null || !requestSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("requestSha256 must be a lowercase SHA-256 hex digest");
        }
        WorkflowSubmission submission = transaction(connection -> {
            Optional<WorkflowOperationRow> existing = loadOperationByIdempotencyKey(connection, normalizedKey);
            if (existing.isPresent()) {
                return replaySubmission(connection, existing.get(), normalizedKey, requestSha256);
            }
            // The run must precede the operation because the latter has an
            // immediate foreign key to workflow_runs. The idempotency insert
            // is nevertheless the authoritative compare-and-set: a second
            // store instance may have committed the same key after our read.
            WorkflowRunRow run = insertRun(connection, definition);
            String now = Instant.now().toString();
            String operationId = "op_" + UUID.randomUUID().toString().replace("-", "");
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO workflow_api_operations
                    (operation_id, operation_type, run_id, idempotency_key, request_sha256, status, created_at, updated_at)
                    VALUES (?, 'SUBMIT', ?, ?, ?, 'PENDING', ?, ?)
                    ON CONFLICT(idempotency_key) DO NOTHING
                    """)) {
                statement.setString(1, operationId);
                statement.setString(2, run.id());
                statement.setString(3, normalizedKey);
                statement.setString(4, requestSha256);
                statement.setString(5, now);
                statement.setString(6, now);
                if (statement.executeUpdate() == 1) {
                    return new WorkflowSubmission(run, loadOperation(connection, operationId).orElseThrow(), false);
                }
            }
            // Roll back the entire fresh-run transaction and retry from a new
            // SQLite snapshot. Retrying is safer than trying to read the
            // winner through a potentially stale read snapshot, and ensures a
            // losing writer cannot leave an executable orphan run behind.
            throw new IdempotencyRaceException();
        });
        if (!submission.replayed()) {
            recordWorkflowStartedMetric();
        }
        return submission;
    }

    private WorkflowSubmission replaySubmission(Connection connection, WorkflowOperationRow operation,
                                                String idempotencyKey, String requestSha256) throws SQLException {
        if (!MessageDigest.isEqual(operation.requestSha256().getBytes(StandardCharsets.US_ASCII),
                requestSha256.getBytes(StandardCharsets.US_ASCII))) {
            throw new IdempotencyConflictException(idempotencyKey);
        }
        WorkflowRunRow run = loadRun(connection, operation.runId())
                .orElseThrow(() -> new IllegalStateException("Idempotency operation references a missing workflow"));
        return new WorkflowSubmission(run, operation, true);
    }

    @Override
    public Optional<WorkflowRunRow> findRun(String runId) {
        return query(connection -> loadRun(connection, runId));
    }

    @Override
    public List<WorkflowRunRow> listRuns(int limit) {
        return listRuns(null, null, limit);
    }

    @Override
    public List<WorkflowRunRow> listRuns(WorkflowStatus status, String cursor, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 201));
        String normalizedCursor = normalizeRunCursor(cursor);
        return query(connection -> {
            List<WorkflowRunRow> rows = new ArrayList<>();
            String sql = status == null
                    ? "SELECT id FROM workflow_runs WHERE (? IS NULL OR id < ?) ORDER BY id DESC LIMIT ?"
                    : "SELECT id FROM workflow_runs WHERE status = ? AND (? IS NULL OR id < ?) ORDER BY id DESC LIMIT ?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                int index = 1;
                if (status != null) {
                    statement.setString(index++, status.name());
                }
                statement.setString(index++, normalizedCursor);
                statement.setString(index++, normalizedCursor);
                statement.setInt(index, boundedLimit);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        rows.add(loadRun(connection, result.getString(1)).orElseThrow());
                    }
                }
            }
            return List.copyOf(rows);
        });
    }

    @Override
    public List<WorkflowRunRow> listActiveRuns(int limit) {
        return listActiveRuns(null, limit);
    }

    @Override
    public List<WorkflowRunRow> listActiveRuns(String cursor, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 201));
        String normalizedCursor = normalizeRunCursor(cursor);
        return query(connection -> {
            List<WorkflowRunRow> rows = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id FROM workflow_runs
                    WHERE status IN ('CREATED', 'RUNNING')
                      AND (? IS NULL OR id > ?)
                    ORDER BY id ASC LIMIT ?
                    """)) {
                statement.setString(1, normalizedCursor);
                statement.setString(2, normalizedCursor);
                statement.setInt(3, boundedLimit);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        rows.add(loadRun(connection, result.getString(1)).orElseThrow());
                    }
                }
            }
            return List.copyOf(rows);
        });
    }

    @Override
    public Optional<StepRow> findStep(String runId, String stepId) {
        return query(connection -> loadStep(connection, runId, stepId));
    }

    @Override
    public Optional<StepAttemptRow> findAttempt(String runId, String stepId, int attempt) {
        return query(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT * FROM step_attempts WHERE run_id = ? AND step_id = ? AND attempt = ?
                    """)) {
                statement.setString(1, runId);
                statement.setString(2, stepId);
                statement.setInt(3, attempt);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? Optional.of(attemptRow(result)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<StepRow> listSteps(String runId) {
        return query(connection -> {
            List<StepRow> rows = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT * FROM workflow_steps WHERE run_id = ? ORDER BY ordinal
                    """)) {
                statement.setString(1, runId);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        rows.add(stepRow(result));
                    }
                }
            }
            return List.copyOf(rows);
        });
    }

    @Override
    public List<TransitionEvent> listEvents(String runId, String stepId) {
        return query(connection -> {
            List<TransitionEvent> events = new ArrayList<>();
            String sql = stepId == null
                    ? "SELECT * FROM step_transition_events WHERE run_id = ? ORDER BY event_id"
                    : "SELECT * FROM step_transition_events WHERE run_id = ? AND step_id = ? ORDER BY event_id";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, runId);
                if (stepId != null) {
                    statement.setString(2, stepId);
                }
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        events.add(eventRow(result));
                    }
                }
            }
            return List.copyOf(events);
        });
    }

    @Override
    public List<TransitionEvent> listEvents(String runId, long afterEventId, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 500));
        long cursor = Math.max(0, afterEventId);
        return query(connection -> {
            List<TransitionEvent> events = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT * FROM step_transition_events
                    WHERE run_id = ? AND event_id > ?
                    ORDER BY event_id ASC LIMIT ?
                    """)) {
                statement.setString(1, runId);
                statement.setLong(2, cursor);
                statement.setInt(3, boundedLimit);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        events.add(eventRow(result));
                    }
                }
            }
            return List.copyOf(events);
        });
    }

    @Override
    public StepRow transition(TransitionCommand command) {
        return transaction(connection -> transition(connection, command));
    }

    @Override
    public List<StepRow> promoteReadySteps(String runId) {
        List<String> candidates = query(connection -> {
            List<String> ids = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT s.step_id FROM workflow_steps s
                    WHERE s.run_id = ? AND s.status = 'PENDING'
                      AND NOT EXISTS (
                        SELECT 1 FROM step_dependencies d
                        JOIN workflow_steps p ON p.run_id = d.run_id AND p.step_id = d.depends_on
                        WHERE d.run_id = s.run_id AND d.step_id = s.step_id AND p.status <> 'SUCCEEDED'
                      )
                    ORDER BY s.ordinal
                    """)) {
                statement.setString(1, runId);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        ids.add(result.getString(1));
                    }
                }
            }
            return ids;
        });
        List<StepRow> promoted = new ArrayList<>();
        for (String stepId : candidates) {
            try {
                promoted.add(transition(TransitionCommand.of(runId, stepId, StepStatus.READY,
                        "DEPENDENCIES_SATISFIED")));
            } catch (OptimisticLockException | com.paicli.workflow.model.IllegalStepTransitionException ignored) {
                // Another worker made the same deterministic promotion.
            }
        }
        return List.copyOf(promoted);
    }

    @Override
    public Optional<StepRow> claimReadyStep(String runId, String ownerId, Duration leaseDuration) {
        return transaction(connection -> {
            StepRow candidate = null;
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT * FROM workflow_steps WHERE run_id = ? AND status = 'READY'
                    ORDER BY ordinal LIMIT 1
                    """)) {
                statement.setString(1, runId);
                try (ResultSet result = statement.executeQuery()) {
                    if (result.next()) {
                        candidate = stepRow(result);
                    }
                }
            }
            if (candidate == null) {
                return Optional.empty();
            }
            Instant until = Instant.now().plus(leaseDuration == null ? Duration.ofSeconds(30) : leaseDuration);
            TransitionCommand command = TransitionCommand.of(runId, candidate.stepId(), StepStatus.PREPARING,
                    "LEASE_ACQUIRED").withActor("ENGINE", ownerId).withLease(ownerId, until);
            return Optional.of(transition(connection, command));
        });
    }

    @Override
    public StepRow startAttempt(String runId, String stepId, String preSnapshotCommit, String ownerId) {
        return transaction(connection -> {
            StepRow current = requireStep(connection, runId, stepId);
            current.status().requireTransitionTo(StepStatus.RUNNING);
            if (current.leaseOwner() != null && ownerId != null && !ownerId.equals(current.leaseOwner())) {
                throw new OptimisticLockException(runId, stepId);
            }
            int attempt = current.attempt() + 1;
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO step_attempts
                    (run_id, step_id, attempt, pre_snapshot_commit, started_at) VALUES (?, ?, ?, ?, ?)
                    """)) {
                statement.setString(1, runId);
                statement.setString(2, stepId);
                statement.setInt(3, attempt);
                statement.setString(4, preSnapshotCommit);
                statement.setString(5, now);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE workflow_steps SET status = 'RUNNING', attempt = ?, version = version + 1,
                    updated_at = ?, next_retry_at = NULL
                    WHERE run_id = ? AND step_id = ? AND status = 'PREPARING' AND version = ?
                    """)) {
                statement.setInt(1, attempt);
                statement.setString(2, now);
                statement.setString(3, runId);
                statement.setString(4, stepId);
                statement.setLong(5, current.version());
                requireOne(statement.executeUpdate(), runId, stepId);
            }
            insertEvent(connection, eventKey(current, attempt, StepStatus.RUNNING, "PRE_SNAPSHOT_PERSISTED"),
                    runId, stepId, attempt, current.status(), StepStatus.RUNNING, "PRE_SNAPSHOT_PERSISTED",
                    "ENGINE", ownerId, "{}", now);
            aggregateRun(connection, runId, now);
            return requireStep(connection, runId, stepId);
        });
    }

    @Override
    public StepRow finishExecution(String runId, String stepId, int attempt, String executorResultJson,
                                   String postSnapshotCommit, ArtifactEnvelope<?> diffArtifact) {
        return finishWithEvidence(runId, stepId, attempt, executorResultJson, postSnapshotCommit,
                diffArtifact, null, StepStatus.RUNNING, "EXECUTION_FINISHED");
    }

    @Override
    public StepRow finishExecution(String runId, String stepId, int attempt, String executorResultJson,
                                   String postSnapshotCommit, ArtifactEnvelope<?> diffArtifact,
                                   ArtifactEnvelope<?> executionResultArtifact) {
        return finishWithEvidence(runId, stepId, attempt, executorResultJson, postSnapshotCommit,
                diffArtifact, executionResultArtifact, StepStatus.RUNNING, "EXECUTION_FINISHED");
    }

    @Override
    public StepRow finishRecovery(String runId, String stepId, int attempt, String postSnapshotCommit,
                                  ArtifactEnvelope<?> diffArtifact) {
        return finishWithEvidence(runId, stepId, attempt, null, postSnapshotCommit,
                diffArtifact, null, StepStatus.RECOVERING, "RECOVERY_EVIDENCE_RECONSTRUCTED");
    }

    private StepRow finishWithEvidence(String runId, String stepId, int attempt, String executorResultJson,
                                       String postSnapshotCommit, ArtifactEnvelope<?> diffArtifact,
                                       ArtifactEnvelope<?> executionResultArtifact,
                                       StepStatus expected, String reason) {
        return transaction(connection -> {
            StepRow current = requireStep(connection, runId, stepId);
            if (current.status() != expected || current.attempt() != attempt) {
                throw new OptimisticLockException(runId, stepId);
            }
            expected.requireTransitionTo(StepStatus.VERIFYING);
            if (diffArtifact != null) {
                insertArtifact(connection, diffArtifact);
            }
            if (executionResultArtifact != null) {
                insertArtifact(connection, executionResultArtifact);
            }
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE step_attempts SET post_snapshot_commit = ?,
                    executor_result_json = COALESCE(?, executor_result_json), execution_finished_at = ?
                    WHERE run_id = ? AND step_id = ? AND attempt = ?
                    """)) {
                statement.setString(1, postSnapshotCommit);
                statement.setString(2, executorResultJson);
                statement.setString(3, now);
                statement.setString(4, runId);
                statement.setString(5, stepId);
                statement.setInt(6, attempt);
                requireOne(statement.executeUpdate(), runId, stepId);
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE workflow_steps SET status = 'VERIFYING', version = version + 1, updated_at = ?
                    WHERE run_id = ? AND step_id = ? AND status = ? AND version = ?
                    """)) {
                statement.setString(1, now);
                statement.setString(2, runId);
                statement.setString(3, stepId);
                statement.setString(4, expected.name());
                statement.setLong(5, current.version());
                requireOne(statement.executeUpdate(), runId, stepId);
            }
            insertEvent(connection, eventKey(current, attempt, StepStatus.VERIFYING, reason), runId, stepId,
                    attempt, expected, StepStatus.VERIFYING, reason, "ENGINE", current.leaseOwner(), "{}", now);
            aggregateRun(connection, runId, now);
            return requireStep(connection, runId, stepId);
        });
    }

    @Override
    public void appendArtifacts(List<ArtifactEnvelope<?>> artifacts) {
        if (artifacts == null || artifacts.isEmpty()) {
            return;
        }
        transaction(connection -> {
            for (ArtifactEnvelope<?> artifact : artifacts) {
                insertArtifact(connection, artifact);
            }
            return null;
        });
    }

    @Override
    public List<ArtifactEnvelope<?>> listArtifacts(String runId, String stepId, int attempt) {
        return listArtifacts(runId, stepId, attempt, 200);
    }

    @Override
    public List<ArtifactEnvelope<?>> listArtifacts(String runId, String stepId, int attempt, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        return query(connection -> {
            List<ArtifactEnvelope<?>> rows = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT * FROM artifacts WHERE run_id = ? AND step_id = ? AND attempt = ?
                    ORDER BY kind, artifact_id LIMIT ?
                    """)) {
                statement.setString(1, runId);
                statement.setString(2, stepId);
                statement.setInt(3, attempt);
                statement.setInt(4, boundedLimit);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        ArtifactKind kind = ArtifactKind.valueOf(result.getString("kind"));
                        Object payload = mapper.readValue(result.getString("payload_json"), payloadClass(kind));
                        rows.add(new ArtifactEnvelope<>(
                                result.getString("artifact_id"), result.getInt("schema_version"), kind,
                                result.getString("run_id"), result.getString("step_id"), result.getInt("attempt"),
                                result.getString("producer"), parseInstant(result.getString("created_at")),
                                result.getString("payload_sha256"), payload));
                    }
                }
            }
            return List.copyOf(rows);
        });
    }

    @Override
    public StepRow applyGateDecision(String runId, String stepId, GateDecision decision, Instant retryAt) {
        return transaction(connection -> {
            StepRow current = requireStep(connection, runId, stepId);
            if (current.status() != StepStatus.VERIFYING && current.status() != StepStatus.RECOVERING) {
                throw new IllegalStateException("Gate can only be applied while verifying or recovering");
            }
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE workflow_steps SET last_gate_decision = ?, last_gate_fingerprint = ?,
                    version = version + 1, updated_at = ?
                    WHERE run_id = ? AND step_id = ? AND status = ? AND version = ?
                    """)) {
                statement.setString(1, decision.type().name());
                statement.setString(2, decision.fingerprint());
                statement.setString(3, now);
                statement.setString(4, runId);
                statement.setString(5, stepId);
                statement.setString(6, current.status().name());
                statement.setLong(7, current.version());
                requireOne(statement.executeUpdate(), runId, stepId);
            }
            current = requireStep(connection, runId, stepId);
            StepStatus target;
            String reason;
            Instant effectiveRetry = null;
            if (decision.type() == GateDecisionType.PASS) {
                target = StepStatus.SUCCEEDED;
                reason = "GATE_PASS";
            } else if (decision.type() == GateDecisionType.MANUAL_APPROVAL) {
                insertApproval(connection, current, decision, now);
                target = StepStatus.WAITING_APPROVAL;
                reason = "GATE_MANUAL_APPROVAL";
            } else if (current.attempt() >= current.maxAttempts()) {
                target = StepStatus.FAILED;
                reason = "RETRY_EXHAUSTED";
            } else {
                target = StepStatus.RETRY_WAIT;
                reason = "GATE_RETRY";
                effectiveRetry = retryAt == null ? Instant.now() : retryAt;
            }
            TransitionCommand command = new TransitionCommand(runId, stepId, target, reason, "GATE", null,
                    json(decision), null, effectiveRetry, null, null,
                    decision.type() == GateDecisionType.RETRY ? decision.summary() : null);
            StepRow transitioned = transition(connection, command);
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE step_attempts SET verification_finished_at = ?
                    WHERE run_id = ? AND step_id = ? AND attempt = ?
                    """)) {
                statement.setString(1, now);
                statement.setString(2, runId);
                statement.setString(3, stepId);
                statement.setInt(4, current.attempt());
                statement.executeUpdate();
            }
            return transitioned;
        });
    }

    @Override
    public Optional<ApprovalRequestRow> findApproval(String approvalId) {
        return query(connection -> loadApproval(connection, approvalId));
    }

    @Override
    public List<ApprovalRequestRow> listPendingApprovals(String runId) {
        return query(connection -> {
            List<ApprovalRequestRow> rows = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT * FROM approval_requests WHERE run_id = ? AND status = 'PENDING' ORDER BY created_at
                    """)) {
                statement.setString(1, runId);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        rows.add(approvalRow(result));
                    }
                }
            }
            return List.copyOf(rows);
        });
    }

    @Override
    public List<ApprovalRequestRow> listApprovals(String runId, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 200));
        return query(connection -> {
            List<ApprovalRequestRow> rows = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT * FROM approval_requests WHERE run_id = ?
                    ORDER BY created_at DESC LIMIT ?
                    """)) {
                statement.setString(1, runId);
                statement.setInt(2, boundedLimit);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        rows.add(approvalRow(result));
                    }
                }
            }
            return List.copyOf(rows);
        });
    }

    @Override
    public StepRow decideApproval(String approvalId, ApprovalStatus decision, String decidedBy,
                                  String reason, Instant retryAt) {
        if (decision != ApprovalStatus.APPROVED && decision != ApprovalStatus.REJECTED
                && decision != ApprovalStatus.REVISION_REQUESTED) {
            throw new IllegalArgumentException("Unsupported approval decision: " + decision);
        }
        return transaction(connection -> {
            ApprovalRequestRow approval = loadApproval(connection, approvalId)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown approval: " + approvalId));
            StepRow step = requireStep(connection, approval.runId(), approval.stepId());
            if (approval.status() != ApprovalStatus.PENDING || step.status() != StepStatus.WAITING_APPROVAL
                    || step.attempt() != approval.attempt()
                    || !MessageDigest.isEqual(approval.gateFingerprint().getBytes(StandardCharsets.UTF_8),
                    String.valueOf(step.lastGateFingerprint()).getBytes(StandardCharsets.UTF_8))) {
                throw new WorkflowConflictException("Approval is stale: " + approvalId);
            }
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE approval_requests SET status = ?, decided_by = ?, decision_reason = ?, decided_at = ?
                    WHERE approval_id = ? AND status = 'PENDING'
                    """)) {
                statement.setString(1, decision.name());
                statement.setString(2, decidedBy);
                statement.setString(3, reason);
                statement.setString(4, now);
                statement.setString(5, approvalId);
                requireOne(statement.executeUpdate(), approval.runId(), approval.stepId());
            }
            StepStatus target;
            String reasonCode;
            Instant effectiveRetry = null;
            if (decision == ApprovalStatus.APPROVED) {
                target = StepStatus.SUCCEEDED;
                reasonCode = "APPROVED_CURRENT_GATE";
            } else if (decision == ApprovalStatus.REVISION_REQUESTED && step.attempt() < step.maxAttempts()) {
                target = StepStatus.RETRY_WAIT;
                reasonCode = "REVISION_REQUESTED";
                effectiveRetry = retryAt == null ? Instant.now() : retryAt;
            } else {
                target = StepStatus.FAILED;
                reasonCode = decision == ApprovalStatus.REJECTED ? "APPROVAL_REJECTED" : "RETRY_EXHAUSTED";
            }
            return transition(connection, new TransitionCommand(approval.runId(), approval.stepId(), target,
                    reasonCode, "HUMAN", decidedBy, "{}", "approval:" + approvalId + ":" + decision,
                    effectiveRetry, null, null, reason));
        });
    }

    @Override
    public Optional<WorkflowOperationRow> findOperationByIdempotencyKey(String idempotencyKey) {
        return query(connection -> loadOperationByIdempotencyKey(connection, requireIdempotencyKey(idempotencyKey)));
    }

    @Override
    public Optional<WorkflowOperationRow> findLatestOperation(String runId) {
        return query(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT * FROM workflow_api_operations WHERE run_id = ?
                    ORDER BY created_at DESC LIMIT 1
                    """)) {
                statement.setString(1, runId);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? Optional.of(operationRow(result)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public void updateOperation(String operationId, WorkflowOperationStatus status, String errorCode,
                                String errorMessage) {
        if (operationId == null || operationId.isBlank() || status == null) {
            throw new IllegalArgumentException("operation id and status are required");
        }
        transaction(connection -> {
            WorkflowOperationRow current = loadOperation(connection, operationId)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown workflow operation: " + operationId));
            String now = Instant.now().toString();
            String startedAt = current.startedAt() == null && status == WorkflowOperationStatus.RUNNING ? now : null;
            String finishedAt = (status == WorkflowOperationStatus.COMPLETED || status == WorkflowOperationStatus.FAILED)
                    ? now : null;
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE workflow_api_operations
                    SET status = ?, error_code = ?, error_message = ?, updated_at = ?,
                        started_at = COALESCE(started_at, ?),
                        finished_at = CASE WHEN ? IS NULL THEN finished_at ELSE ? END
                    WHERE operation_id = ?
                    """)) {
                statement.setString(1, status.name());
                statement.setString(2, blankToNull(errorCode));
                statement.setString(3, truncate(errorMessage, 2_000));
                statement.setString(4, now);
                statement.setString(5, startedAt);
                statement.setString(6, finishedAt);
                statement.setString(7, finishedAt);
                statement.setString(8, operationId);
                if (statement.executeUpdate() != 1) {
                    throw new IllegalArgumentException("Unknown workflow operation: " + operationId);
                }
            }
            return null;
        });
    }

    @Override
    public WorkflowPlanSubmission createPlanIdempotently(String templateId, String goal,
                                                          WorkflowDefinition definition,
                                                          String idempotencyKey, String requestSha256) {
        String normalizedKey = requireIdempotencyKey(idempotencyKey);
        requireSha256(requestSha256, "requestSha256");
        if (templateId == null || templateId.isBlank() || goal == null || goal.isBlank() || definition == null) {
            throw new IllegalArgumentException("templateId, goal and definition are required");
        }
        return transaction(connection -> {
            Optional<WorkflowPlanRow> existing = loadPlanByIdempotencyKey(connection, normalizedKey);
            if (existing.isPresent()) {
                if (!MessageDigest.isEqual(existing.get().requestSha256().getBytes(StandardCharsets.US_ASCII),
                        requestSha256.getBytes(StandardCharsets.US_ASCII))) {
                    throw new IdempotencyConflictException(normalizedKey);
                }
                return new WorkflowPlanSubmission(existing.get(), true);
            }
            String planId = "plan_" + UUID.randomUUID().toString().replace("-", "");
            String definitionJson = mapper.writeValueAsString(definition);
            String definitionSha256 = sha256(definitionJson);
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO workflow_plans
                    (plan_id, template_id, goal, definition_json, definition_sha256, status,
                     idempotency_key, request_sha256, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, 'PENDING_REVIEW', ?, ?, ?, ?)
                    ON CONFLICT(idempotency_key) DO NOTHING
                    """)) {
                statement.setString(1, planId);
                statement.setString(2, templateId);
                statement.setString(3, goal);
                statement.setString(4, definitionJson);
                statement.setString(5, definitionSha256);
                statement.setString(6, normalizedKey);
                statement.setString(7, requestSha256);
                statement.setString(8, now);
                statement.setString(9, now);
                if (statement.executeUpdate() != 1) {
                    throw new IdempotencyRaceException();
                }
            }
            return new WorkflowPlanSubmission(loadPlan(connection, planId).orElseThrow(), false);
        });
    }

    @Override
    public Optional<WorkflowPlanRow> findPlan(String planId) {
        if (planId == null || planId.isBlank()) {
            return Optional.empty();
        }
        return query(connection -> loadPlan(connection, planId));
    }

    @Override
    public WorkflowPlanRow decidePlan(String planId, String expectedDefinitionSha256,
                                      WorkflowPlanStatus decision, String actorId, String reason) {
        requireSha256(expectedDefinitionSha256, "definitionSha256");
        if (decision != WorkflowPlanStatus.APPROVED && decision != WorkflowPlanStatus.REJECTED
                && decision != WorkflowPlanStatus.REVISION_REQUESTED) {
            throw new IllegalArgumentException("Plan decision must be APPROVED, REJECTED or REVISION_REQUESTED");
        }
        return transaction(connection -> {
            WorkflowPlanRow plan = loadPlan(connection, planId)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown workflow plan: " + planId));
            if (!MessageDigest.isEqual(plan.definitionSha256().getBytes(StandardCharsets.US_ASCII),
                    expectedDefinitionSha256.getBytes(StandardCharsets.US_ASCII))) {
                throw new WorkflowConflictException("Plan definition fingerprint no longer matches");
            }
            if (plan.status() != WorkflowPlanStatus.PENDING_REVIEW) {
                if (plan.status() == decision && java.util.Objects.equals(plan.decidedBy(), actorId)
                        && java.util.Objects.equals(blankToNull(plan.decisionReason()), blankToNull(reason))) {
                    return plan;
                }
                throw new WorkflowConflictException("Plan has already been decided");
            }
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE workflow_plans SET status = ?, decided_by = ?, decision_reason = ?,
                      decided_at = ?, updated_at = ? WHERE plan_id = ? AND status = 'PENDING_REVIEW'
                    """)) {
                statement.setString(1, decision.name());
                statement.setString(2, actorId);
                statement.setString(3, blankToNull(reason));
                statement.setString(4, now);
                statement.setString(5, now);
                statement.setString(6, planId);
                if (statement.executeUpdate() != 1) {
                    throw new WorkflowConflictException("Plan decision raced with another request");
                }
            }
            return loadPlan(connection, planId).orElseThrow();
        });
    }

    @Override
    public WorkflowPlanRow markPlanSubmitted(String planId, String runId) {
        return transaction(connection -> {
            WorkflowPlanRow plan = loadPlan(connection, planId)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown workflow plan: " + planId));
            if (plan.status() == WorkflowPlanStatus.SUBMITTED) {
                if (java.util.Objects.equals(plan.submittedRunId(), runId)) {
                    return plan;
                }
                throw new WorkflowConflictException("Plan was submitted as another workflow");
            }
            if (plan.status() != WorkflowPlanStatus.APPROVED) {
                throw new WorkflowConflictException("Plan must be approved before submission");
            }
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE workflow_plans SET status = 'SUBMITTED', submitted_run_id = ?,
                      submitted_at = ?, updated_at = ? WHERE plan_id = ? AND status = 'APPROVED'
                    """)) {
                statement.setString(1, runId);
                statement.setString(2, now);
                statement.setString(3, now);
                statement.setString(4, planId);
                if (statement.executeUpdate() != 1) {
                    throw new WorkflowConflictException("Plan submission raced with another request");
                }
            }
            return loadPlan(connection, planId).orElseThrow();
        });
    }

    @Override
    public StepDefinition stepDefinition(String runId, String stepId) {
        StepRow row = findStep(runId, stepId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown workflow step: " + runId + "/" + stepId));
        try {
            return mapper.readValue(row.specJson(), StepDefinition.class);
        } catch (JsonProcessingException e) {
            throw failure("read frozen step definition", e);
        }
    }

    @Override
    public void refreshWorkflowStatus(String runId) {
        transaction(connection -> {
            aggregateRun(connection, runId, Instant.now().toString());
            return null;
        });
    }

    @Override
    public WorkflowRunRow cancelRun(String runId, String actorId, String reason) {
        return transaction(connection -> {
            WorkflowRunRow run = loadRun(connection, runId)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown workflow: " + runId));
            if (run.status() == WorkflowStatus.SUCCEEDED || run.status() == WorkflowStatus.FAILED
                    || run.status() == WorkflowStatus.CANCELED) {
                return run;
            }
            List<StepRow> steps = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM workflow_steps WHERE run_id = ? ORDER BY ordinal")) {
                statement.setString(1, runId);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        steps.add(stepRow(result));
                    }
                }
            }
            for (StepRow step : steps) {
                if (!step.status().isTerminal()) {
                    transition(connection, new TransitionCommand(runId, step.stepId(), StepStatus.CANCELED,
                            "WORKFLOW_CANCELED", "HUMAN", actorId, "{}", null,
                            null, null, null, reason));
                }
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE approval_requests SET status = 'CANCELED', decided_by = ?, decision_reason = ?, decided_at = ?
                    WHERE run_id = ? AND status = 'PENDING'
                    """)) {
                statement.setString(1, actorId);
                statement.setString(2, reason);
                statement.setString(3, Instant.now().toString());
                statement.setString(4, runId);
                statement.executeUpdate();
            }
            aggregateRun(connection, runId, Instant.now().toString());
            return loadRun(connection, runId).orElseThrow();
        });
    }

    @Override
    public List<StepRow> listRecoverableSteps(Instant now) {
        return query(connection -> {
            List<StepRow> rows = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT s.* FROM workflow_steps s JOIN workflow_runs r ON r.id = s.run_id
                    WHERE r.status IN ('CREATED','RUNNING','WAITING_APPROVAL')
                      AND s.status IN ('PENDING','READY','PREPARING','RUNNING','VERIFYING','RETRY_WAIT','WAITING_APPROVAL','RECOVERING')
                    ORDER BY s.run_id, s.ordinal
                    """)) {
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        StepRow row = stepRow(result);
                        if ((row.status() == StepStatus.PREPARING || row.status() == StepStatus.RUNNING
                                || row.status() == StepStatus.VERIFYING)
                                && !row.leaseExpired(now)) {
                            continue;
                        }
                        rows.add(row);
                    }
                }
            }
            return List.copyOf(rows);
        });
    }

    @Override
    public boolean acquireWorkspaceLease(String projectKey, String runId, String stepId,
                                         String ownerId, Instant leaseUntil) {
        return transaction(connection -> {
            String now = Instant.now().toString();
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO workspace_leases
                    (project_key, run_id, step_id, owner_id, lease_until, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT(project_key) DO UPDATE SET
                      run_id = excluded.run_id, step_id = excluded.step_id, owner_id = excluded.owner_id,
                      lease_until = excluded.lease_until, updated_at = excluded.updated_at
                    WHERE workspace_leases.lease_until <= ? OR workspace_leases.owner_id = excluded.owner_id
                    """)) {
                statement.setString(1, projectKey);
                statement.setString(2, runId);
                statement.setString(3, stepId);
                statement.setString(4, ownerId);
                statement.setString(5, leaseUntil.toString());
                statement.setString(6, now);
                statement.setString(7, now);
                return statement.executeUpdate() == 1;
            }
        });
    }

    @Override
    public boolean renewWorkspaceLease(String projectKey, String ownerId, Instant leaseUntil) {
        return transaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE workspace_leases SET lease_until = ?, updated_at = ?
                    WHERE project_key = ? AND owner_id = ?
                    """)) {
                statement.setString(1, leaseUntil.toString());
                statement.setString(2, Instant.now().toString());
                statement.setString(3, projectKey);
                statement.setString(4, ownerId);
                return statement.executeUpdate() == 1;
            }
        });
    }

    @Override
    public void releaseWorkspaceLease(String projectKey, String ownerId) {
        transaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    DELETE FROM workspace_leases WHERE project_key = ? AND owner_id = ?
                    """)) {
                statement.setString(1, projectKey);
                statement.setString(2, ownerId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    @Override
    public void releaseStepLease(String runId, String stepId, String ownerId) {
        transaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE workflow_steps SET lease_owner = NULL, lease_until = NULL, updated_at = ?
                    WHERE run_id = ? AND step_id = ? AND lease_owner = ?
                    """)) {
                statement.setString(1, Instant.now().toString());
                statement.setString(2, runId);
                statement.setString(3, stepId);
                statement.setString(4, ownerId);
                statement.executeUpdate();
            }
            return null;
        });
    }

    @Override
    public boolean renewStepLease(String runId, String stepId, String ownerId, Instant leaseUntil) {
        return transaction(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE workflow_steps SET lease_until = ?, updated_at = ?
                    WHERE run_id = ? AND step_id = ? AND lease_owner = ?
                      AND status IN ('PREPARING','RUNNING','VERIFYING','RECOVERING')
                    """)) {
                statement.setString(1, leaseUntil.toString());
                statement.setString(2, Instant.now().toString());
                statement.setString(3, runId);
                statement.setString(4, stepId);
                statement.setString(5, ownerId);
                return statement.executeUpdate() == 1;
            }
        });
    }

    private StepRow transition(Connection connection, TransitionCommand command) throws SQLException {
        StepRow current = requireStep(connection, command.runId(), command.stepId());
        current.status().requireTransitionTo(command.toStatus());
        if (command.toStatus() == StepStatus.SUCCEEDED) {
            requireCompletionEvidence(connection, current);
        }
        String now = Instant.now().toString();
        String finished = command.toStatus().isTerminal() ? now : null;
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE workflow_steps SET status = ?, version = version + 1, updated_at = ?,
                  next_retry_at = ?, lease_owner = ?, lease_until = ?, last_error = ?, finished_at = ?
                WHERE run_id = ? AND step_id = ? AND status = ? AND version = ?
                """)) {
            statement.setString(1, command.toStatus().name());
            statement.setString(2, now);
            statement.setString(3, instant(command.nextRetryAt()));
            statement.setString(4, command.leaseOwner());
            statement.setString(5, instant(command.leaseUntil()));
            statement.setString(6, command.lastError());
            statement.setString(7, finished);
            statement.setString(8, command.runId());
            statement.setString(9, command.stepId());
            statement.setString(10, current.status().name());
            statement.setLong(11, current.version());
            requireOne(statement.executeUpdate(), command.runId(), command.stepId());
        }
        String key = command.idempotencyKey() == null || command.idempotencyKey().isBlank()
                ? eventKey(current, current.attempt(), command.toStatus(), command.reasonCode())
                : command.idempotencyKey();
        insertEvent(connection, key, command.runId(), command.stepId(), current.attempt(), current.status(),
                command.toStatus(), command.reasonCode(), command.actorKind(), command.actorId(),
                command.payloadJson(), now);
        aggregateRun(connection, command.runId(), now);
        return requireStep(connection, command.runId(), command.stepId());
    }

    private void requireCompletionEvidence(Connection connection, StepRow current) throws SQLException {
        if ("PASS".equals(current.lastGateDecision()) && current.lastGateFingerprint() != null) {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT 1 FROM approval_requests WHERE run_id = ? AND step_id = ? AND attempt = ?
                  AND gate_fingerprint = ? AND status = 'APPROVED' LIMIT 1
                """)) {
            statement.setString(1, current.runId());
            statement.setString(2, current.stepId());
            statement.setInt(3, current.attempt());
            statement.setString(4, current.lastGateFingerprint());
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    return;
                }
            }
        }
        throw new IllegalStateException("Step cannot succeed without current Gate PASS or matching approval");
    }

    private void insertArtifact(Connection connection, ArtifactEnvelope<?> artifact) throws SQLException {
        if (!ArtifactContracts.isValid(artifact, artifact.runId(), artifact.stepId(), artifact.attempt())) {
            recordArtifactValidationFailureMetric(artifact.kind());
            throw new IllegalArgumentException("Invalid artifact contract: " + artifact.artifactId());
        }
        StepRow step = requireStep(connection, artifact.runId(), artifact.stepId());
        if (step.attempt() != artifact.attempt()) {
            throw new IllegalArgumentException("Artifact belongs to a stale attempt: " + artifact.artifactId());
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT OR IGNORE INTO artifacts
                (artifact_id, run_id, step_id, attempt, kind, schema_version, producer,
                 payload_sha256, payload_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, artifact.artifactId());
            statement.setString(2, artifact.runId());
            statement.setString(3, artifact.stepId());
            statement.setInt(4, artifact.attempt());
            statement.setString(5, artifact.kind().name());
            statement.setInt(6, artifact.schemaVersion());
            statement.setString(7, artifact.producer());
            statement.setString(8, artifact.payloadSha256());
            statement.setString(9, json(artifact.payload()));
            statement.setString(10, artifact.createdAt().toString());
            statement.executeUpdate();
        }
    }

    private void insertApproval(Connection connection, StepRow step, GateDecision decision, String now)
            throws SQLException {
        String approvalId = "approval_" + ArtifactContracts.sha256(step.runId() + ":" + step.stepId() + ":"
                + step.attempt() + ":" + decision.fingerprint()).substring(0, 24);
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT OR IGNORE INTO approval_requests
                (approval_id, run_id, step_id, attempt, gate_fingerprint, status, summary_json, created_at)
                VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?)
                """)) {
            statement.setString(1, approvalId);
            statement.setString(2, step.runId());
            statement.setString(3, step.stepId());
            statement.setInt(4, step.attempt());
            statement.setString(5, decision.fingerprint());
            statement.setString(6, json(decision));
            statement.setString(7, now);
            statement.executeUpdate();
        }
    }

    private void aggregateRun(Connection connection, String runId, String now) throws SQLException {
        WorkflowRunRow previous = loadRun(connection, runId).orElseThrow();
        int total = 0;
        int succeeded = 0;
        boolean waiting = false;
        boolean failed = false;
        boolean canceled = false;
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT status FROM workflow_steps WHERE run_id = ?
                """)) {
            statement.setString(1, runId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    total++;
                    StepStatus status = StepStatus.valueOf(result.getString(1));
                    succeeded += status == StepStatus.SUCCEEDED ? 1 : 0;
                    waiting |= status == StepStatus.WAITING_APPROVAL;
                    failed |= status == StepStatus.FAILED;
                    canceled |= status == StepStatus.CANCELED;
                }
            }
        }
        WorkflowStatus status;
        if (canceled) {
            status = WorkflowStatus.CANCELED;
        } else if (failed) {
            status = WorkflowStatus.FAILED;
        } else if (total > 0 && succeeded == total) {
            status = WorkflowStatus.SUCCEEDED;
        } else if (waiting) {
            status = WorkflowStatus.WAITING_APPROVAL;
        } else {
            status = WorkflowStatus.RUNNING;
        }
        String finished = status == WorkflowStatus.SUCCEEDED || status == WorkflowStatus.FAILED
                || status == WorkflowStatus.CANCELED ? now : null;
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE workflow_runs SET status = ?, version = version + 1, updated_at = ?, finished_at = ?
                WHERE id = ?
                """)) {
            statement.setString(1, status.name());
            statement.setString(2, now);
            statement.setString(3, finished);
            statement.setString(4, runId);
            statement.executeUpdate();
        }
        if (!isTerminal(previous.status()) && isTerminal(status)) {
            Instant completedAt = Instant.parse(now);
            Duration duration = Duration.between(previous.createdAt(), completedAt);
            recordWorkflowCompletedMetric(status, duration.isNegative() ? Duration.ZERO : duration);
        }
    }

    private Optional<WorkflowRunRow> loadRun(Connection connection, String runId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM workflow_runs WHERE id = ?")) {
            statement.setString(1, runId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                WorkflowDefinition definition = mapper.readValue(result.getString("definition_json"), WorkflowDefinition.class);
                return Optional.of(new WorkflowRunRow(
                        result.getString("id"), result.getString("goal"), result.getString("project_root"), definition,
                        WorkflowStatus.valueOf(result.getString("status")), result.getLong("version"),
                        result.getString("failure_reason"), parseInstant(result.getString("created_at")),
                        parseInstant(result.getString("updated_at")), parseInstant(result.getString("finished_at"))));
            } catch (JsonProcessingException e) {
                throw new SQLException("Invalid frozen workflow definition", e);
            }
        }
    }

    private WorkflowRunRow insertRun(Connection connection, WorkflowDefinition definition) throws SQLException {
        String now = Instant.now().toString();
        String definitionJson = json(definition);
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO workflow_runs
                (id, goal, project_root, definition_json, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'CREATED', ?, ?)
                """)) {
            statement.setString(1, definition.id());
            statement.setString(2, definition.goal());
            statement.setString(3, definition.projectRoot());
            statement.setString(4, definitionJson);
            statement.setString(5, now);
            statement.setString(6, now);
            statement.executeUpdate();
        }
        for (int ordinal = 0; ordinal < definition.steps().size(); ordinal++) {
            StepDefinition step = definition.steps().get(ordinal);
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO workflow_steps
                    (run_id, step_id, ordinal, name, kind, spec_json, status, max_attempts, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?)
                    """)) {
                statement.setString(1, definition.id());
                statement.setString(2, step.id());
                statement.setInt(3, ordinal);
                statement.setString(4, step.name());
                statement.setString(5, step.kind().name());
                statement.setString(6, json(step));
                statement.setInt(7, step.retry().maxAttempts());
                statement.setString(8, now);
                statement.setString(9, now);
                statement.executeUpdate();
            }
        }
        for (StepDefinition step : definition.steps()) {
            for (String dependency : step.dependsOn()) {
                try (PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO step_dependencies (run_id, step_id, depends_on) VALUES (?, ?, ?)
                        """)) {
                    statement.setString(1, definition.id());
                    statement.setString(2, step.id());
                    statement.setString(3, dependency);
                    statement.executeUpdate();
                }
            }
            insertEvent(connection, "create:" + definition.id() + ":" + step.id(), definition.id(),
                    step.id(), 0, null, StepStatus.PENDING, "STEP_CREATED", "SYSTEM", null, "{}", now);
        }
        return loadRun(connection, definition.id()).orElseThrow();
    }

    private Optional<StepRow> loadStep(Connection connection, String runId, String stepId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT * FROM workflow_steps WHERE run_id = ? AND step_id = ?
                """)) {
            statement.setString(1, runId);
            statement.setString(2, stepId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(stepRow(result)) : Optional.empty();
            }
        }
    }

    private StepRow requireStep(Connection connection, String runId, String stepId) throws SQLException {
        return loadStep(connection, runId, stepId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown workflow step: " + runId + "/" + stepId));
    }

    private Optional<ApprovalRequestRow> loadApproval(Connection connection, String approvalId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT * FROM approval_requests WHERE approval_id = ?
                """)) {
            statement.setString(1, approvalId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(approvalRow(result)) : Optional.empty();
            }
        }
    }

    private Optional<WorkflowOperationRow> loadOperation(Connection connection, String operationId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT * FROM workflow_api_operations WHERE operation_id = ?
                """)) {
            statement.setString(1, operationId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(operationRow(result)) : Optional.empty();
            }
        }
    }

    private Optional<WorkflowOperationRow> loadOperationByIdempotencyKey(Connection connection, String idempotencyKey)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT * FROM workflow_api_operations WHERE idempotency_key = ?
                """)) {
            statement.setString(1, idempotencyKey);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(operationRow(result)) : Optional.empty();
            }
        }
    }

    private Optional<WorkflowPlanRow> loadPlan(Connection connection, String planId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM workflow_plans WHERE plan_id = ?")) {
            statement.setString(1, planId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(planRow(result)) : Optional.empty();
            }
        }
    }

    private Optional<WorkflowPlanRow> loadPlanByIdempotencyKey(Connection connection, String key)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT * FROM workflow_plans WHERE idempotency_key = ?")) {
            statement.setString(1, key);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(planRow(result)) : Optional.empty();
            }
        }
    }

    private StepRow stepRow(ResultSet result) throws SQLException {
        return new StepRow(
                result.getString("run_id"), result.getString("step_id"), result.getInt("ordinal"),
                result.getString("name"), com.paicli.workflow.model.StepKind.valueOf(result.getString("kind")),
                result.getString("spec_json"), StepStatus.valueOf(result.getString("status")),
                result.getInt("attempt"), result.getInt("max_attempts"), result.getLong("version"),
                parseInstant(result.getString("next_retry_at")), result.getString("lease_owner"),
                parseInstant(result.getString("lease_until")), result.getString("last_gate_decision"),
                result.getString("last_gate_fingerprint"), result.getString("last_error"),
                parseInstant(result.getString("created_at")), parseInstant(result.getString("updated_at")),
                parseInstant(result.getString("finished_at")));
    }

    private StepAttemptRow attemptRow(ResultSet result) throws SQLException {
        return new StepAttemptRow(result.getString("run_id"), result.getString("step_id"), result.getInt("attempt"),
                result.getString("pre_snapshot_commit"), result.getString("post_snapshot_commit"),
                result.getString("executor_result_json"), result.getString("error"),
                parseInstant(result.getString("started_at")), parseInstant(result.getString("execution_finished_at")),
                parseInstant(result.getString("verification_finished_at")));
    }

    private TransitionEvent eventRow(ResultSet result) throws SQLException {
        String from = result.getString("from_status");
        return new TransitionEvent(result.getLong("event_id"), result.getString("idempotency_key"),
                result.getString("run_id"), result.getString("step_id"), result.getInt("attempt"),
                from == null ? null : StepStatus.valueOf(from), StepStatus.valueOf(result.getString("to_status")),
                result.getString("reason_code"), result.getString("actor_kind"), result.getString("actor_id"),
                result.getString("payload_json"), parseInstant(result.getString("created_at")));
    }

    private ApprovalRequestRow approvalRow(ResultSet result) throws SQLException {
        return new ApprovalRequestRow(result.getString("approval_id"), result.getString("run_id"),
                result.getString("step_id"), result.getInt("attempt"), result.getString("gate_fingerprint"),
                ApprovalStatus.valueOf(result.getString("status")), result.getString("summary_json"),
                result.getString("decided_by"), result.getString("decision_reason"),
                parseInstant(result.getString("created_at")), parseInstant(result.getString("decided_at")));
    }

    private WorkflowOperationRow operationRow(ResultSet result) throws SQLException {
        return new WorkflowOperationRow(result.getString("operation_id"),
                WorkflowOperationType.valueOf(result.getString("operation_type")), result.getString("run_id"),
                result.getString("idempotency_key"), result.getString("request_sha256"),
                WorkflowOperationStatus.valueOf(result.getString("status")), result.getString("error_code"),
                result.getString("error_message"), parseInstant(result.getString("created_at")),
                parseInstant(result.getString("updated_at")), parseInstant(result.getString("started_at")),
                parseInstant(result.getString("finished_at")));
    }

    private WorkflowPlanRow planRow(ResultSet result) throws SQLException {
        try {
            return new WorkflowPlanRow(result.getString("plan_id"), result.getString("template_id"),
                    result.getString("goal"),
                    mapper.readValue(result.getString("definition_json"), WorkflowDefinition.class),
                    result.getString("definition_sha256"),
                    WorkflowPlanStatus.valueOf(result.getString("status")),
                    result.getString("idempotency_key"), result.getString("request_sha256"),
                    result.getString("decided_by"), result.getString("decision_reason"),
                    result.getString("submitted_run_id"), parseInstant(result.getString("created_at")),
                    parseInstant(result.getString("updated_at")), parseInstant(result.getString("decided_at")),
                    parseInstant(result.getString("submitted_at")));
        } catch (JsonProcessingException error) {
            throw new SQLException("Invalid frozen workflow plan definition", error);
        }
    }

    private void insertEvent(Connection connection, String key, String runId, String stepId, int attempt,
                             StepStatus from, StepStatus to, String reason, String actorKind, String actorId,
                             String payload, String createdAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO step_transition_events
                (idempotency_key, run_id, step_id, attempt, from_status, to_status, reason_code,
                 actor_kind, actor_id, payload_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, key);
            statement.setString(2, runId);
            statement.setString(3, stepId);
            statement.setInt(4, attempt);
            statement.setString(5, from == null ? null : from.name());
            statement.setString(6, to.name());
            statement.setString(7, reason);
            statement.setString(8, actorKind);
            statement.setString(9, actorId);
            statement.setString(10, payload);
            statement.setString(11, createdAt);
            statement.executeUpdate();
        }
    }

    private Connection openConnection() throws SQLException {
        if (closed) {
            throw new SQLException("Workflow store is closed");
        }
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("PRAGMA journal_mode = WAL");
            statement.execute("PRAGMA synchronous = FULL");
            statement.execute("PRAGMA busy_timeout = 5000");
        }
        return connection;
    }

    private <T> T transaction(SqlWork<T> work) {
        writeLock.lock();
        try {
            for (int attempt = 0; attempt <= MAX_BUSY_RETRIES; attempt++) {
                try (Connection connection = openConnection()) {
                    connection.setAutoCommit(false);
                    try {
                        T result = work.apply(connection);
                        connection.commit();
                        return result;
                    } catch (Exception e) {
                        connection.rollback();
                        throw e;
                    }
                } catch (Exception e) {
                    if ((isSqliteBusy(e) || e instanceof IdempotencyRaceException)
                            && attempt < MAX_BUSY_RETRIES) {
                        recordSqliteBusyRetryMetric();
                        backoff(attempt);
                        continue;
                    }
                    if (e instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    throw failure("workflow transaction", e);
                }
            }
            throw new IllegalStateException("SQLite busy retry budget exhausted");
        } finally {
            writeLock.unlock();
        }
    }

    private static boolean isSqliteBusy(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sql && (sql.getErrorCode() == 5 || sql.getErrorCode() == 6)) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("SQLITE_BUSY") || message.contains("database is locked"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** Signals that a unique idempotency key winner must be re-read in a fresh transaction. */
    private static final class IdempotencyRaceException extends RuntimeException {
    }

    private static void backoff(int attempt) {
        long delayMillis = Math.min(1_000L, 10L << Math.min(attempt, 7));
        try {
            Thread.sleep(delayMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while retrying a busy SQLite transaction", e);
        }
    }

    private <T> T query(SqlWork<T> work) {
        try (Connection connection = openConnection()) {
            return work.apply(connection);
        } catch (Exception e) {
            if (e instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw failure("workflow query", e);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw failure("serialize workflow value", e);
        }
    }

    private static Class<?> payloadClass(ArtifactKind kind) {
        return switch (kind) {
            case SIDE_GIT_DIFF -> SideGitDiffArtifact.class;
            case COMMAND_RECEIPT -> CommandReceiptArtifact.class;
            case TEST_REPORT -> TestReportArtifact.class;
            case EXECUTION_RESULT -> ExecutionResultArtifact.class;
        };
    }

    private static String eventKey(StepRow current, int attempt, StepStatus target, String reason) {
        return current.runId() + ":" + current.stepId() + ":" + attempt + ":" + target + ":" + reason
                + ":" + (current.version() + 1);
    }

    private static void requireOne(int changed, String runId, String stepId) {
        if (changed != 1) {
            throw new OptimisticLockException(runId, stepId);
        }
    }

    private static String instant(Instant value) {
        return value == null ? null : value.toString();
    }

    private static String requireIdempotencyKey(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key is required");
        }
        String key = value.trim();
        if (key.length() > 128 || !key.matches("[A-Za-z0-9._:-]+")) {
            throw new IllegalArgumentException("Idempotency-Key must be 1-128 URL-safe characters");
        }
        return key;
    }

    private static String normalizeRunCursor(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String cursor = value.trim();
        if (cursor.length() > 128 || !cursor.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("cursor must be a workflow id");
        }
        return cursor;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim();
        return normalized.length() <= maxLength ? normalized : normalized.substring(0, maxLength);
    }

    private static boolean isTerminal(WorkflowStatus status) {
        return status == WorkflowStatus.SUCCEEDED
                || status == WorkflowStatus.FAILED
                || status == WorkflowStatus.CANCELED;
    }

    private static void recordWorkflowStartedMetric() {
        try {
            WorkflowMetrics.global().recordWorkflowStarted();
        } catch (RuntimeException ignored) {
            // Metrics must never change durable workflow semantics.
        }
    }

    private static void recordWorkflowCompletedMetric(WorkflowStatus status, Duration duration) {
        try {
            WorkflowMetrics.global().recordWorkflowCompleted(status, duration);
        } catch (RuntimeException ignored) {
            // Metrics must never roll back a successful state transition.
        }
    }

    private static void recordSqliteBusyRetryMetric() {
        try {
            WorkflowMetrics.global().recordSqliteBusyRetry("write_transaction");
        } catch (RuntimeException ignored) {
            // Observability failure must not consume the SQLite retry path.
        }
    }

    private static void recordArtifactValidationFailureMetric(ArtifactKind kind) {
        try {
            WorkflowMetrics.global().recordArtifactValidationFailure(
                    kind, GateReasonCode.ARTIFACT_INVALID_OR_MISSING);
        } catch (RuntimeException ignored) {
            // Artifact rejection remains authoritative when metrics are unavailable.
        }
    }

    private static Instant parseInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }

    private static void requireSha256(String value, String name) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be a lowercase SHA-256 hex digest");
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static String projectKey(Path root) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(root.toString().getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static IllegalStateException failure(String operation, Exception e) {
        return new IllegalStateException("Failed to " + operation + ": " + e.getMessage(), e);
    }

    /** Raised when an idempotency key is replayed with a different request body. */
    public static final class IdempotencyConflictException extends IllegalStateException {
        public IdempotencyConflictException(String key) {
            super("Idempotency-Key was already used with a different request: " + key);
        }
    }

    @Override
    public void close() {
        closed = true;
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T apply(Connection connection) throws Exception;
    }
}
