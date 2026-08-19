package com.paicli.runtime.api.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paicli.workflow.artifact.ArtifactContracts;
import com.paicli.workflow.artifact.ArtifactEnvelope;
import com.paicli.workflow.artifact.CommandReceiptArtifact;
import com.paicli.workflow.artifact.ExecutionResultArtifact;
import com.paicli.workflow.artifact.SideGitDiffArtifact;
import com.paicli.workflow.artifact.TestReportArtifact;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.model.WorkflowStatus;
import com.paicli.workflow.runtime.WorkflowDispatcher;
import com.paicli.workflow.runtime.WorkflowRuntimeService;
import com.paicli.workflow.store.SqliteWorkflowStore.IdempotencyConflictException;
import com.paicli.workflow.store.WorkflowConflictException;
import com.paicli.workflow.store.WorkflowRows.ApprovalRequestRow;
import com.paicli.workflow.store.WorkflowRows.ApprovalStatus;
import com.paicli.workflow.store.WorkflowRows.StepRow;
import com.paicli.workflow.store.WorkflowRows.TransitionEvent;
import com.paicli.workflow.store.WorkflowRows.WorkflowOperationRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowPlanRow;
import com.paicli.workflow.store.WorkflowRows.WorkflowPlanStatus;
import com.paicli.workflow.store.WorkflowRows.WorkflowRunRow;
import com.paicli.workflow.store.WorkflowStore.WorkflowSubmission;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.time.Duration;

/**
 * Authorized Runtime API handler for the safe, server-owned Workflow REST MVP.
 *
 * <p>Register this handler at both {@code /v1/workflows} and
 * {@code /v1/approvals} after Runtime API authentication. It supports only
 * template submissions; clients never provide a workspace, step action, gate
 * command, process argv, or raw {@code WorkflowDefinition}.</p>
 */
public final class WorkflowApiHandler {
    private static final ObjectMapper JSON = ArtifactContracts.mapper();
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_REQUEST_BYTES = 64 * 1024;
    private static final int MAX_ARTIFACTS_PER_RESPONSE = 100;
    private static final int MAX_ARTIFACT_RESPONSE_BYTES = 256 * 1024;

    private final WorkflowRuntimeService runtime;
    private final WorkflowDispatcher dispatcher;
    private final WorkflowTemplateRegistry templates;
    private final String actorId;

    public WorkflowApiHandler(WorkflowRuntimeService runtime, WorkflowDispatcher dispatcher,
                              WorkflowTemplateRegistry templates, String actorId) {
        this.runtime = require(runtime, "runtime");
        this.dispatcher = require(dispatcher, "dispatcher");
        this.templates = require(templates, "templates");
        this.actorId = actorId == null || actorId.isBlank() ? "runtime-api" : actorId.trim();
    }

    /** Handles an authenticated exchange; authorization remains owned by RuntimeApiServer. */
    public void handleAuthorized(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            if ("/v1/workflows".equals(path) || path.startsWith("/v1/workflows/")) {
                handleWorkflow(exchange, path);
                return;
            }
            if ("/v1/approvals".equals(path) || path.startsWith("/v1/approvals/")) {
                handleApproval(exchange, path);
                return;
            }
            if ("/v1/workflow-plans".equals(path) || path.startsWith("/v1/workflow-plans/")) {
                handlePlan(exchange, path);
                return;
            }
            writeError(exchange, 404, "not_found", "Workflow endpoint was not found");
        } catch (ApiException error) {
            writeError(exchange, error.status(), error.code(), error.getMessage());
        } catch (IdempotencyConflictException error) {
            writeError(exchange, 409, "idempotency_conflict", error.getMessage());
        } catch (IllegalArgumentException error) {
            String message = error.getMessage();
            if (message != null && message.startsWith("Unknown workflow")) {
                writeError(exchange, 404, "workflow_not_found", "Workflow was not found");
            } else if (message != null && message.startsWith("Unknown approval")) {
                writeError(exchange, 404, "approval_not_found", "Approval was not found");
            } else if (message != null && message.startsWith("Unknown workflow plan")) {
                writeError(exchange, 404, "plan_not_found", "Workflow plan was not found");
            } else {
                writeError(exchange, 400, "invalid_request", message);
            }
        } catch (WorkflowConflictException | com.paicli.workflow.store.OptimisticLockException
                 | com.paicli.workflow.model.IllegalStepTransitionException error) {
            writeError(exchange, 409, "workflow_conflict", safeMessage(error));
        } catch (Exception error) {
            writeError(exchange, 500, "internal_error", safeMessage(error));
        }
    }

    private void handleWorkflow(HttpExchange exchange, String path) throws IOException {
        String method = exchange.getRequestMethod();
        String[] segments = segments(path);
        if (segments.length == 2) {
            if ("POST".equals(method)) {
                submit(exchange);
                return;
            }
            if ("GET".equals(method)) {
                list(exchange);
                return;
            }
        }
        if (segments.length == 3 && "GET".equals(method)) {
            get(exchange, segments[2]);
            return;
        }
        if (segments.length == 4 && "POST".equals(method) && "resume".equals(segments[3])) {
            resume(exchange, segments[2]);
            return;
        }
        if (segments.length == 4 && "POST".equals(method) && "cancel".equals(segments[3])) {
            cancel(exchange, segments[2]);
            return;
        }
        if (segments.length == 4 && "GET".equals(method) && "events".equals(segments[3])) {
            events(exchange, segments[2]);
            return;
        }
        if (segments.length == 8 && "GET".equals(method) && "steps".equals(segments[3])
                && "attempts".equals(segments[5]) && "artifacts".equals(segments[7])) {
            artifacts(exchange, segments[2], segments[4], parsePositiveInt(segments[6], "attempt"));
            return;
        }
        if (segments.length == 4 && "GET".equals(method) && "approvals".equals(segments[3])) {
            approvals(exchange, segments[2]);
            return;
        }
        writeError(exchange, 404, "not_found", "Workflow endpoint was not found");
    }

    private void handleApproval(HttpExchange exchange, String path) throws IOException {
        String[] segments = segments(path);
        if (segments.length == 4 && "POST".equals(exchange.getRequestMethod())
                && "decisions".equals(segments[3])) {
            decideApproval(exchange, segments[2]);
            return;
        }
        writeError(exchange, 404, "not_found", "Approval endpoint was not found");
    }

    private void handlePlan(HttpExchange exchange, String path) throws IOException {
        String[] segments = segments(path);
        String method = exchange.getRequestMethod();
        if (segments.length == 2 && "POST".equals(method)) {
            createPlan(exchange);
            return;
        }
        if (segments.length == 3 && "GET".equals(method)) {
            writeJson(exchange, 200, planJson(requirePlan(segments[2])));
            return;
        }
        if (segments.length == 4 && "POST".equals(method) && "decisions".equals(segments[3])) {
            decidePlan(exchange, segments[2]);
            return;
        }
        writeError(exchange, 404, "not_found", "Workflow plan endpoint was not found");
    }

    private void submit(HttpExchange exchange) throws IOException {
        JsonNode request = readJson(exchange);
        rejectUnknownFields(request, "template_id", "goal", "plan_id");
        String key = requireHeader(exchange, "Idempotency-Key");
        String planId = text(request, "plan_id", false);
        String templateId = text(request, "template_id", false);
        String goal = text(request, "goal", false);
        if ((planId == null) == (templateId == null)) {
            throw new ApiException(400, "invalid_submission", "Specify exactly one of plan_id or template_id");
        }
        WorkflowPlanRow plan = null;
        WorkflowDefinition definition;
        if (planId != null) {
            if (goal != null) {
                throw new ApiException(400, "invalid_submission", "goal cannot override a frozen plan");
            }
            plan = requirePlan(planId);
            if (plan.status() == WorkflowPlanStatus.SUBMITTED && plan.submittedRunId() != null) {
                WorkflowRunRow existing = requireRun(plan.submittedRunId());
                ObjectNode replay = runJson(existing, false);
                replay.put("replayed", true);
                replay.put("plan_id", plan.planId());
                replay.put("dispatch", terminal(existing.status()) ? "terminal" : "already_scheduled");
                writeJson(exchange, 200, replay);
                return;
            }
            if (plan.status() != WorkflowPlanStatus.APPROVED) {
                throw new ApiException(409, "plan_not_approved", "Workflow plan must be approved before submission");
            }
            definition = plan.definition();
            if (runtime.exists(definition.id())) {
                WorkflowRunRow recovered = runtime.get(definition.id());
                runtime.markPlanSubmitted(plan.planId(), recovered.id());
                ObjectNode response = runJson(recovered, false);
                response.put("replayed", true);
                response.put("plan_id", plan.planId());
                response.put("dispatch", dispatcher.enqueueResume(recovered.id()).name().toLowerCase(Locale.ROOT));
                writeJson(exchange, 200, response);
                return;
            }
        } else {
            definition = templates.create(templateId, goal);
        }
        String hash = ArtifactContracts.sha256(ArtifactContracts.canonicalJson(request));
        WorkflowSubmission submission = runtime.submit(definition, key, hash);
        if (plan != null) {
            runtime.markPlanSubmitted(plan.planId(), submission.run().id());
        }
        WorkflowDispatcher.DispatchResult result = dispatcher.enqueueSubmission(submission);
        writeSubmission(exchange, submission, result);
    }

    private void createPlan(HttpExchange exchange) throws IOException {
        JsonNode request = readJson(exchange);
        rejectUnknownFields(request, "template_id", "goal");
        String key = requireHeader(exchange, "Idempotency-Key");
        String templateId = text(request, "template_id", true);
        String goal = text(request, "goal", false);
        WorkflowDefinition definition = templates.create(templateId, goal);
        String effectiveGoal = definition.goal();
        String hash = ArtifactContracts.sha256(ArtifactContracts.canonicalJson(request));
        var submission = runtime.createPlan(templateId, effectiveGoal, definition, key, hash);
        ObjectNode response = planJson(submission.plan());
        response.put("replayed", submission.replayed());
        writeJson(exchange, 201, response);
    }

    private void decidePlan(HttpExchange exchange, String planId) throws IOException {
        requirePlan(planId);
        JsonNode request = readJson(exchange);
        rejectUnknownFields(request, "decision", "reason", "definition_sha256");
        String decisionText = text(request, "decision", true).toLowerCase(Locale.ROOT);
        WorkflowPlanStatus decision = switch (decisionText) {
            case "approve" -> WorkflowPlanStatus.APPROVED;
            case "revise" -> WorkflowPlanStatus.REVISION_REQUESTED;
            case "reject" -> WorkflowPlanStatus.REJECTED;
            default -> throw new ApiException(400, "invalid_decision", "decision must be approve, revise, or reject");
        };
        WorkflowPlanRow decided = runtime.decidePlan(planId, text(request, "definition_sha256", true),
                decision, actorId, text(request, "reason", false));
        writeJson(exchange, 200, planJson(decided));
    }

    private void writeSubmission(HttpExchange exchange, WorkflowSubmission submission,
                                 WorkflowDispatcher.DispatchResult result) throws IOException {
        if (result == WorkflowDispatcher.DispatchResult.QUEUE_FULL) {
            writeQueueFull(exchange, submission.run().id(), submission.operation().operationId(),
                    "Workflow was persisted but dispatch is temporarily full; the durable scanner will retry it");
            return;
        }
        ObjectNode response = object();
        response.put("id", submission.run().id());
        response.put("object", "workflow");
        response.put("status", submission.run().status().name().toLowerCase(Locale.ROOT));
        response.put("operation_id", submission.operation().operationId());
        response.put("replayed", submission.replayed());
        response.put("dispatch", result.name().toLowerCase(Locale.ROOT));
        writeJson(exchange, 202, response);
    }

    private static void writeQueueFull(HttpExchange exchange, String runId, String operationId, String message)
            throws IOException {
        ObjectNode body = object();
        ObjectNode error = body.putObject("error");
        error.put("code", "workflow_queue_full");
        error.put("message", message);
        error.put("durable", true);
        error.put("workflow_id", runId);
        if (operationId == null) {
            error.putNull("operation_id");
        } else {
            error.put("operation_id", operationId);
        }
        error.put("resume_url", "/v1/workflows/" + runId + "/resume");
        writeJson(exchange, 503, body);
    }

    private void list(HttpExchange exchange) throws IOException {
        int limit = queryInt(exchange, "limit", DEFAULT_LIMIT, 1, 200);
        WorkflowStatus status = parseWorkflowStatus(query(exchange, "status"));
        String cursor = query(exchange, "cursor");
        List<WorkflowRunRow> page = runtime.list(status, cursor, limit + 1);
        boolean hasMore = page.size() > limit;
        ArrayNode data = array();
        for (int index = 0; index < Math.min(limit, page.size()); index++) {
            data.add(runJson(page.get(index), false));
        }
        ObjectNode response = object();
        response.put("object", "list");
        response.set("data", data);
        response.put("has_more", hasMore);
        if (data.isEmpty()) {
            response.putNull("next_cursor");
        } else {
            response.put("next_cursor", data.get(data.size() - 1).path("id").asText());
        }
        writeJson(exchange, 200, response);
    }

    private void get(HttpExchange exchange, String runId) throws IOException {
        WorkflowRunRow run = requireRun(runId);
        ObjectNode response = runJson(run, true);
        ArrayNode steps = array();
        for (StepRow step : runtime.steps(runId)) {
            steps.add(stepJson(step));
        }
        response.set("steps", steps);
        ArrayNode approvals = array();
        for (ApprovalRequestRow approval : runtime.approvals(runId, 100)) {
            approvals.add(approvalJson(approval));
        }
        response.set("approvals", approvals);
        WorkflowOperationRow operation = runtime.operation(runId);
        if (operation != null) {
            response.set("operation", operationJson(operation));
        }
        writeJson(exchange, 200, response);
    }

    private void resume(HttpExchange exchange, String runId) throws IOException {
        WorkflowRunRow run = requireRun(runId);
        WorkflowDispatcher.DispatchResult result = dispatcher.enqueueResume(runId);
        if (result == WorkflowDispatcher.DispatchResult.QUEUE_FULL) {
            writeQueueFull(exchange, run.id(), null,
                    "Workflow is durable but dispatch is temporarily full; the durable scanner will retry it");
            return;
        }
        ObjectNode response = object();
        response.put("id", run.id());
        response.put("object", "workflow");
        response.put("status", run.status().name().toLowerCase(Locale.ROOT));
        response.put("dispatch", result.name().toLowerCase(Locale.ROOT));
        writeJson(exchange, 202, response);
    }

    private void cancel(HttpExchange exchange, String runId) throws IOException {
        requireRun(runId);
        JsonNode request = readJson(exchange);
        rejectUnknownFields(request, "reason");
        WorkflowRunRow canceled = runtime.cancel(runId, actorId, text(request, "reason", false));
        writeJson(exchange, 200, runJson(canceled, true));
    }

    private void events(HttpExchange exchange, String runId) throws IOException {
        requireRun(runId);
        if (wantsEventStream(exchange)) {
            streamEvents(exchange, runId);
            return;
        }
        long after = queryLong(exchange, "after_event_id", 0, 0);
        int limit = queryInt(exchange, "limit", DEFAULT_LIMIT, 1, 500);
        ArrayNode data = array();
        for (TransitionEvent event : runtime.events(runId, after, limit)) {
            data.add(eventJson(event));
        }
        ObjectNode response = object();
        response.put("object", "list");
        response.set("data", data);
        response.put("has_more", data.size() == limit);
        response.put("next_after_event_id", data.isEmpty() ? after : data.get(data.size() - 1).path("event_id").asLong());
        writeJson(exchange, 200, response);
    }

    private void streamEvents(HttpExchange exchange, String runId) throws IOException {
        long cursor = queryLong(exchange, "after_event_id", headerEventId(exchange), 0);
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        long lastHeartbeat = 0L;
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream output = exchange.getResponseBody()) {
            while (System.nanoTime() < deadline) {
                List<TransitionEvent> events = runtime.events(runId, cursor, 100);
                for (TransitionEvent event : events) {
                    cursor = event.eventId();
                    writeSse(output, "workflow.transition", cursor, eventJson(event));
                }
                WorkflowRunRow run = requireRun(runId);
                if (terminal(run.status())) {
                    ObjectNode terminal = object();
                    terminal.put("run_id", run.id());
                    terminal.put("status", run.status().name().toLowerCase(Locale.ROOT));
                    writeSse(output, "workflow.terminal", cursor, terminal);
                    return;
                }
                long now = System.nanoTime();
                if (lastHeartbeat == 0L || now - lastHeartbeat >= Duration.ofSeconds(5).toNanos()) {
                    output.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    lastHeartbeat = now;
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            ObjectNode reconnect = object();
            reconnect.put("after_event_id", cursor);
            writeSse(output, "workflow.reconnect", cursor, reconnect);
        }
    }

    private void artifacts(HttpExchange exchange, String runId, String stepId, int attempt) throws IOException {
        requireRun(runId);
        ArrayNode data = array();
        int encodedBytes = 0;
        boolean truncated = false;
        for (ArtifactEnvelope<?> artifact : runtime.artifacts(runId, stepId, attempt, MAX_ARTIFACTS_PER_RESPONSE + 1)) {
            if (data.size() >= MAX_ARTIFACTS_PER_RESPONSE) {
                truncated = true;
                break;
            }
            ObjectNode safeArtifact = artifactJson(artifact);
            int nextBytes = JSON.writeValueAsBytes(safeArtifact).length;
            if (encodedBytes + nextBytes > MAX_ARTIFACT_RESPONSE_BYTES) {
                truncated = true;
                break;
            }
            encodedBytes += nextBytes;
            data.add(safeArtifact);
        }
        ObjectNode response = object();
        response.put("object", "list");
        response.set("data", data);
        response.put("has_more", truncated);
        response.put("truncated", truncated);
        writeJson(exchange, 200, response);
    }

    private void approvals(HttpExchange exchange, String runId) throws IOException {
        requireRun(runId);
        int limit = queryInt(exchange, "limit", DEFAULT_LIMIT, 1, 200);
        ArrayNode data = array();
        for (ApprovalRequestRow approval : runtime.approvals(runId, limit)) {
            data.add(approvalJson(approval));
        }
        ObjectNode response = object();
        response.put("object", "list");
        response.set("data", data);
        response.put("has_more", false);
        writeJson(exchange, 200, response);
    }

    private void decideApproval(HttpExchange exchange, String approvalId) throws IOException {
        ApprovalRequestRow approval = runtime.approval(approvalId);
        JsonNode request = readJson(exchange);
        rejectUnknownFields(request, "decision", "reason", "gate_fingerprint");
        String expectedFingerprint = text(request, "gate_fingerprint", true);
        if (!constantTimeEquals(expectedFingerprint, approval.gateFingerprint())) {
            throw new ApiException(409, "stale_approval", "Approval evidence fingerprint no longer matches");
        }
        String decision = text(request, "decision", true).toLowerCase(Locale.ROOT);
        String reason = text(request, "reason", false);
        ApprovalStatus expectedStatus = approvalStatusFor(decision);
        if (approval.status() != ApprovalStatus.PENDING) {
            if (approval.status() == expectedStatus
                    && actorId.equals(approval.decidedBy())
                    && java.util.Objects.equals(normalizeReason(reason), normalizeReason(approval.decisionReason()))) {
                // A successful decision can be replayed safely after a lost
                // response. Different decisions/reasons remain a conflict.
                WorkflowRunRow existingRun = requireRun(approval.runId());
                WorkflowDispatcher.DispatchResult replayDispatch = decision.equals("reject")
                        ? WorkflowDispatcher.DispatchResult.TERMINAL : dispatcher.enqueueResume(existingRun.id());
                if (replayDispatch == WorkflowDispatcher.DispatchResult.QUEUE_FULL) {
                    writeQueueFull(exchange, existingRun.id(), null,
                            "Approval was already persisted but dispatch is temporarily full; the durable scanner will retry it");
                    return;
                }
                writeApprovalDecision(exchange, existingRun, approvalId, decision, replayDispatch, true);
                return;
            }
            throw new ApiException(409, "approval_conflict", "Approval has already been decided");
        }
        WorkflowRunRow run = switch (decision) {
            case "approve" -> runtime.approveWithoutResume(approvalId, actorId, reason);
            case "retry" -> runtime.retryWithoutResume(approvalId, actorId, reason);
            case "reject" -> runtime.rejectWithoutResume(approvalId, actorId, reason);
            default -> throw new AssertionError("validated decision was not handled");
        };
        WorkflowDispatcher.DispatchResult result = decision.equals("reject")
                ? WorkflowDispatcher.DispatchResult.TERMINAL : dispatcher.enqueueResume(run.id());
        if (result == WorkflowDispatcher.DispatchResult.QUEUE_FULL) {
            writeQueueFull(exchange, run.id(), null,
                    "Approval was persisted but dispatch is temporarily full; the durable scanner will retry it");
            return;
        }
        writeApprovalDecision(exchange, run, approvalId, decision, result, false);
    }

    private static ApprovalStatus approvalStatusFor(String decision) {
        return switch (decision) {
            case "approve" -> ApprovalStatus.APPROVED;
            case "retry" -> ApprovalStatus.REVISION_REQUESTED;
            case "reject" -> ApprovalStatus.REJECTED;
            default -> throw new ApiException(400, "invalid_decision", "decision must be approve, retry, or reject");
        };
    }

    private static String normalizeReason(String reason) {
        return reason == null || reason.isBlank() ? null : reason.trim();
    }

    private static void writeApprovalDecision(HttpExchange exchange, WorkflowRunRow run, String approvalId,
                                              String decision, WorkflowDispatcher.DispatchResult result,
                                              boolean replayed) throws IOException {
        ObjectNode response = object();
        response.put("id", run.id());
        response.put("object", "workflow");
        response.put("status", run.status().name().toLowerCase(Locale.ROOT));
        response.put("approval_id", approvalId);
        response.put("decision", decision);
        response.put("dispatch", result.name().toLowerCase(Locale.ROOT));
        response.put("replayed", replayed);
        writeJson(exchange, 202, response);
    }

    private WorkflowRunRow requireRun(String runId) {
        if (runId == null || runId.isBlank() || !runId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new ApiException(400, "invalid_run_id", "Invalid workflow id");
        }
        return runtime.get(runId);
    }

    private WorkflowPlanRow requirePlan(String planId) {
        if (planId == null || planId.isBlank() || !planId.matches("plan_[A-Za-z0-9]{1,128}")) {
            throw new ApiException(400, "invalid_plan_id", "Invalid workflow plan id");
        }
        return runtime.plan(planId);
    }

    private static ObjectNode planJson(WorkflowPlanRow plan) {
        ObjectNode result = object();
        result.put("id", plan.planId());
        result.put("object", "workflow_plan");
        result.put("template_id", plan.templateId());
        result.put("goal", plan.goal());
        result.put("status", plan.status().name().toLowerCase(Locale.ROOT));
        result.put("definition_sha256", plan.definitionSha256());
        ArrayNode steps = array();
        plan.definition().steps().forEach(step -> {
            ObjectNode summary = object();
            summary.put("id", step.id());
            summary.put("name", step.name());
            summary.put("kind", step.kind().name().toLowerCase(Locale.ROOT));
            summary.put("action_type", step.action().type().name().toLowerCase(Locale.ROOT));
            ArrayNode dependencies = summary.putArray("depends_on");
            step.dependsOn().forEach(dependencies::add);
            ArrayNode checks = summary.putArray("verification_commands");
            step.gate().commands().forEach(command -> checks.add(command.id()));
            summary.put("requires_test_report", step.gate().requireTestReport());
            summary.put("requires_manual_approval", step.gate().alwaysRequireApproval());
            steps.add(summary);
        });
        result.set("steps", steps);
        putNullable(result, "decided_by", plan.decidedBy());
        putNullable(result, "decision_reason", plan.decisionReason());
        putNullable(result, "submitted_run_id", plan.submittedRunId());
        result.put("created_at", timestamp(plan.createdAt()));
        result.put("updated_at", timestamp(plan.updatedAt()));
        putNullable(result, "decided_at", timestamp(plan.decidedAt()));
        putNullable(result, "submitted_at", timestamp(plan.submittedAt()));
        return result;
    }

    private static ObjectNode runJson(WorkflowRunRow run, boolean includeGoal) {
        ObjectNode result = object();
        result.put("id", run.id());
        result.put("object", "workflow");
        result.put("status", run.status().name().toLowerCase(Locale.ROOT));
        result.put("created_at", timestamp(run.createdAt()));
        result.put("updated_at", timestamp(run.updatedAt()));
        putNullable(result, "finished_at", timestamp(run.finishedAt()));
        putNullable(result, "failure_reason", run.failureReason());
        if (includeGoal) {
            result.put("goal", run.goal());
        }
        return result;
    }

    private static ObjectNode stepJson(StepRow step) {
        ObjectNode result = object();
        result.put("id", step.stepId());
        result.put("name", step.name());
        result.put("status", step.status().name().toLowerCase(Locale.ROOT));
        result.put("kind", step.kind().name().toLowerCase(Locale.ROOT));
        result.put("attempt", step.attempt());
        result.put("max_attempts", step.maxAttempts());
        putNullable(result, "next_retry_at", timestamp(step.nextRetryAt()));
        putNullable(result, "gate_decision", step.lastGateDecision());
        putNullable(result, "gate_fingerprint", step.lastGateFingerprint());
        putNullable(result, "last_error", step.lastError());
        return result;
    }

    private static ObjectNode eventJson(TransitionEvent event) {
        ObjectNode result = object();
        result.put("event_id", event.eventId());
        result.put("run_id", event.runId());
        result.put("step_id", event.stepId());
        result.put("attempt", event.attempt());
        putNullable(result, "from_status", event.fromStatus() == null ? null : event.fromStatus().name().toLowerCase(Locale.ROOT));
        result.put("to_status", event.toStatus().name().toLowerCase(Locale.ROOT));
        result.put("reason_code", event.reasonCode());
        result.put("actor_kind", event.actorKind());
        putNullable(result, "actor_id", event.actorId());
        result.put("created_at", timestamp(event.createdAt()));
        return result;
    }

    private static boolean wantsEventStream(HttpExchange exchange) {
        String accept = exchange.getRequestHeaders().getFirst("Accept");
        String stream = query(exchange, "stream");
        return (accept != null && accept.toLowerCase(Locale.ROOT).contains("text/event-stream"))
                || "true".equalsIgnoreCase(stream) || "1".equals(stream);
    }

    private static long headerEventId(HttpExchange exchange) {
        String value = exchange.getRequestHeaders().getFirst("Last-Event-ID");
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed < 0) {
                throw new NumberFormatException();
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new ApiException(400, "invalid_last_event_id", "Last-Event-ID must be a non-negative integer");
        }
    }

    private static void writeSse(OutputStream output, String eventName, long id, JsonNode payload)
            throws IOException {
        output.write(("id: " + id + "\n").getBytes(StandardCharsets.UTF_8));
        output.write(("event: " + eventName + "\n").getBytes(StandardCharsets.UTF_8));
        output.write(("data: " + JSON.writeValueAsString(payload) + "\n\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private static boolean terminal(WorkflowStatus status) {
        return status == WorkflowStatus.SUCCEEDED || status == WorkflowStatus.FAILED
                || status == WorkflowStatus.CANCELED;
    }

    private static ObjectNode artifactJson(ArtifactEnvelope<?> artifact) {
        ObjectNode result = object();
        result.put("id", artifact.artifactId());
        result.put("kind", artifact.kind().name().toLowerCase(Locale.ROOT));
        result.put("schema_version", artifact.schemaVersion());
        result.put("producer", artifact.producer());
        result.put("payload_sha256", artifact.payloadSha256());
        result.put("created_at", timestamp(artifact.createdAt()));
        result.set("payload", safeArtifactPayload(artifact));
        return result;
    }

    private static JsonNode safeArtifactPayload(ArtifactEnvelope<?> artifact) {
        Object payload = artifact.payload();
        if (payload instanceof SideGitDiffArtifact diff) {
            ObjectNode safe = object();
            putNullable(safe, "base_commit", diff.baseCommit());
            putNullable(safe, "head_commit", diff.headCommit());
            ArrayNode files = array();
            for (SideGitDiffArtifact.FileChange change : diff.files()) {
                ObjectNode file = object();
                file.put("path", safeRelativePath(change.path()));
                file.put("change_type", change.changeType().name().toLowerCase(Locale.ROOT));
                file.put("additions", change.additions());
                file.put("deletions", change.deletions());
                file.put("binary", change.binary());
                files.add(file);
            }
            safe.set("files", files);
            return safe;
        }
        if (payload instanceof CommandReceiptArtifact command) {
            ObjectNode safe = object();
            safe.put("command_id", command.commandId());
            safe.put("duration_millis", command.durationMillis());
            putNullable(safe, "exit_code", command.exitCode() == null ? null : String.valueOf(command.exitCode()));
            safe.put("timed_out", command.timedOut());
            safe.put("canceled", command.canceled());
            safe.put("stdout_truncated", command.stdoutTruncated());
            safe.put("stderr_truncated", command.stderrTruncated());
            putNullable(safe, "stdout_sha256", command.stdoutSha256());
            putNullable(safe, "stderr_sha256", command.stderrSha256());
            safe.put("redacted", true);
            return safe;
        }
        if (payload instanceof TestReportArtifact report) {
            ObjectNode safe = object();
            putNullable(safe, "command_artifact_id", report.commandArtifactId());
            safe.put("tests", report.tests());
            safe.put("failures", report.failures());
            safe.put("errors", report.errors());
            safe.put("skipped", report.skipped());
            safe.put("duration_millis", report.durationMillis());
            ArrayNode failures = array();
            for (TestReportArtifact.FailedCase failed : report.failedCases()) {
                ObjectNode entry = object();
                putNullable(entry, "class_name", failed.className());
                putNullable(entry, "name", failed.name());
                putNullable(entry, "type", failed.type());
                failures.add(entry);
            }
            safe.set("failed_cases", failures);
            safe.put("redacted", true);
            return safe;
        }
        if (payload instanceof ExecutionResultArtifact) {
            ObjectNode safe = object();
            safe.put("redacted", true);
            safe.put("reason", "execution_result_not_exposed");
            return safe;
        }
        // Side-Git contracts contain only structural file metadata. Serialize
        // defensively rather than exposing an arbitrary deserialized payload.
        ObjectNode safe = object();
        safe.put("redacted", true);
        safe.put("reason", "artifact_payload_not_exposed");
        return safe;
    }

    private static String safeRelativePath(String path) {
        if (path == null || path.isBlank() || path.startsWith("/") || path.matches("^[A-Za-z]:.*")
                || path.contains("..")) {
            return "[redacted]";
        }
        return path.replace('\\', '/');
    }

    private static ObjectNode approvalJson(ApprovalRequestRow approval) {
        ObjectNode result = object();
        result.put("id", approval.approvalId());
        result.put("run_id", approval.runId());
        result.put("step_id", approval.stepId());
        result.put("attempt", approval.attempt());
        result.put("gate_fingerprint", approval.gateFingerprint());
        result.put("status", approval.status().name().toLowerCase(Locale.ROOT));
        result.set("summary", parseSummary(approval.summaryJson()));
        putNullable(result, "decided_by", approval.decidedBy());
        putNullable(result, "decision_reason", approval.decisionReason());
        result.put("created_at", timestamp(approval.createdAt()));
        putNullable(result, "decided_at", timestamp(approval.decidedAt()));
        return result;
    }

    private static ObjectNode operationJson(WorkflowOperationRow operation) {
        ObjectNode result = object();
        result.put("id", operation.operationId());
        result.put("type", operation.operationType().name().toLowerCase(Locale.ROOT));
        result.put("status", operation.status().name().toLowerCase(Locale.ROOT));
        putNullable(result, "error_code", operation.errorCode());
        putNullable(result, "error_message", operation.errorMessage());
        result.put("created_at", timestamp(operation.createdAt()));
        return result;
    }

    private static JsonNode parseSummary(String value) {
        try {
            return value == null || value.isBlank() ? object() : JSON.readTree(value);
        } catch (JsonProcessingException invalid) {
            ObjectNode fallback = object();
            fallback.put("unavailable", true);
            return fallback;
        }
    }

    private static JsonNode readJson(HttpExchange exchange) throws IOException {
        String contentLength = exchange.getRequestHeaders().getFirst("Content-Length");
        if (contentLength != null && !contentLength.isBlank()) {
            try {
                if (Long.parseLong(contentLength.trim()) > MAX_REQUEST_BYTES) {
                    throw new ApiException(413, "payload_too_large", "Request body must not exceed 64 KiB");
                }
            } catch (NumberFormatException invalid) {
                throw new ApiException(400, "invalid_content_length", "Content-Length must be a number");
            }
        }
        byte[] body;
        try (InputStream input = exchange.getRequestBody()) {
            body = input.readNBytes(MAX_REQUEST_BYTES + 1);
        }
        if (body.length == 0) {
            return object();
        }
        if (body.length > MAX_REQUEST_BYTES) {
            throw new ApiException(413, "payload_too_large", "Request body must not exceed 64 KiB");
        }
        try {
            JsonNode parsed = JSON.readTree(body);
            if (parsed == null || !parsed.isObject()) {
                throw new ApiException(400, "invalid_json", "Request body must be a JSON object");
            }
            return parsed;
        } catch (JsonProcessingException invalid) {
            throw new ApiException(400, "invalid_json", "Request body is not valid JSON");
        }
    }

    private static void rejectUnknownFields(JsonNode node, String... allowed) {
        java.util.Set<String> permitted = java.util.Set.of(allowed);
        node.fieldNames().forEachRemaining(field -> {
            if (!permitted.contains(field)) {
                throw new ApiException(400, "unsupported_field", "Unsupported field: " + field);
            }
        });
    }

    private static String text(JsonNode node, String field, boolean required) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            if (required) {
                throw new ApiException(400, "missing_field", field + " is required");
            }
            return null;
        }
        if (!value.isTextual()) {
            throw new ApiException(400, "invalid_field", field + " must be a string");
        }
        String text = value.asText().trim();
        if (required && text.isBlank()) {
            throw new ApiException(400, "missing_field", field + " is required");
        }
        if (text.length() > 2_000) {
            throw new ApiException(400, "invalid_field", field + " is too long");
        }
        return text;
    }

    private static String requireHeader(HttpExchange exchange, String header) {
        String value = exchange.getRequestHeaders().getFirst(header);
        if (value == null || value.isBlank()) {
            throw new ApiException(400, "missing_header", header + " header is required");
        }
        return value;
    }

    private static String[] segments(String path) {
        if (path == null || path.isBlank() || "/".equals(path)) {
            return new String[0];
        }
        return java.util.Arrays.stream(path.split("/"))
                .filter(part -> !part.isBlank())
                .toArray(String[]::new);
    }

    private static String query(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String part : query.split("&")) {
            int equals = part.indexOf('=');
            String key = equals < 0 ? part : part.substring(0, equals);
            if (name.equals(key)) {
                return equals < 0 ? "" : java.net.URLDecoder.decode(part.substring(equals + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static int queryInt(HttpExchange exchange, String name, int fallback, int minimum, int maximum) {
        String raw = query(exchange, name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        int parsed = parsePositiveInt(raw, name);
        if (parsed < minimum || parsed > maximum) {
            throw new ApiException(400, "invalid_query", name + " must be between " + minimum + " and " + maximum);
        }
        return parsed;
    }

    private static WorkflowStatus parseWorkflowStatus(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return WorkflowStatus.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new ApiException(400, "invalid_query", "status is not a workflow status");
        }
    }

    private static long queryLong(HttpExchange exchange, String name, long fallback, long minimum) {
        String raw = query(exchange, name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            long parsed = Long.parseLong(raw);
            if (parsed < minimum) {
                throw new NumberFormatException();
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new ApiException(400, "invalid_query", name + " must be at least " + minimum);
        }
    }

    private static int parsePositiveInt(String raw, String name) {
        try {
            int parsed = Integer.parseInt(raw);
            if (parsed < 1) {
                throw new NumberFormatException();
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new ApiException(400, "invalid_field", name + " must be a positive integer");
        }
    }

    private static void writeJson(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static void writeError(HttpExchange exchange, int status, String code, String message) throws IOException {
        ObjectNode body = object();
        ObjectNode error = body.putObject("error");
        error.put("code", code);
        error.put("message", message == null ? "Request failed" : message);
        writeJson(exchange, status, body);
    }

    private static ObjectNode object() {
        return JSON.createObjectNode();
    }

    private static ArrayNode array() {
        return JSON.createArrayNode();
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static String timestamp(java.time.Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static boolean constantTimeEquals(String left, String right) {
        return left != null && right != null && java.security.MessageDigest.isEqual(
                left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    private static String safeMessage(Exception error) {
        // Do not expose SQLite paths, provider URLs, command output or nested
        // implementation exceptions through a public control-plane endpoint.
        // Structured API errors above retain actionable client guidance.
        return "Workflow operation could not be completed";
    }

    private static <T> T require(T value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private static final class ApiException extends RuntimeException {
        private final int status;
        private final String code;

        private ApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        private int status() {
            return status;
        }

        private String code() {
            return code;
        }
    }
}
