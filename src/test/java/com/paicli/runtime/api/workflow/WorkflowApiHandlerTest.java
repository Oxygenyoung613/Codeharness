package com.paicli.runtime.api.workflow;

import com.paicli.snapshot.SideGitManager;
import com.paicli.snapshot.SnapshotConfig;
import com.paicli.workflow.artifact.ArtifactContracts;
import com.paicli.workflow.artifact.ArtifactKind;
import com.paicli.workflow.artifact.CommandReceiptArtifact;
import com.paicli.workflow.gate.GatePolicy;
import com.paicli.workflow.model.RetryPolicy;
import com.paicli.workflow.model.StepAction;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.runtime.StepExecutionOutcome;
import com.paicli.workflow.runtime.WorkflowDispatcher;
import com.paicli.workflow.runtime.WorkflowEngine;
import com.paicli.workflow.runtime.WorkflowRuntimeService;
import com.paicli.workflow.store.SqliteWorkflowStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowApiHandlerTest {
    @Test
    void submitsOnlyServerOwnedTemplateAndExposesWorkflowReadModels(@TempDir Path tempDir) throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("workflow.db"))) {
            WorkflowRuntimeService runtime = runtime(store, project);
            try (WorkflowDispatcher dispatcher = new WorkflowDispatcher(runtime, 1, 4);
                 TestHttpServer server = new TestHttpServer(new WorkflowApiHandler(runtime, dispatcher,
                         new WorkflowTemplateRegistry(project), "test-api"))) {
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + server.port();

                HttpResponse<String> submitted = client.send(request(base + "/v1/workflows", "POST",
                        "{\"template_id\":\"noop\",\"goal\":\"smoke\"}", "same-request").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(202, submitted.statusCode(), submitted.body());
                String runId = extract(submitted.body(), "wf_");

                HttpResponse<String> replay = client.send(request(base + "/v1/workflows", "POST",
                        "{\"template_id\":\"noop\",\"goal\":\"smoke\"}", "same-request").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(202, replay.statusCode(), replay.body());
                assertTrue(replay.body().contains("\"replayed\":true"));
                assertTrue(replay.body().contains(runId));

                waitFor(() -> isTerminal(runtime.get(runId).status()));
                waitFor(() -> !dispatcher.isScheduled(runId));
                HttpResponse<String> detail = client.send(request(base + "/v1/workflows/" + runId, "GET", "", null)
                                .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, detail.statusCode());
                assertTrue(detail.body().contains("\"succeeded\""), detail.body());
                assertTrue(detail.body().contains("verify_runtime"));
                assertTrue(!detail.body().contains(project.toAbsolutePath().toString()), detail.body());

                HttpResponse<String> events = client.send(request(base + "/v1/workflows/" + runId
                                + "/events?after_event_id=0", "GET", "", null).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, events.statusCode());
                assertTrue(events.body().contains("STEP_CREATED"));
            }
        }
    }

    @Test
    void rejectsClientDefinedActionsAndIdempotencyKeyReuseWithAnotherBody(@TempDir Path tempDir) throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("workflow.db"))) {
            WorkflowRuntimeService runtime = runtime(store, project);
            try (WorkflowDispatcher dispatcher = new WorkflowDispatcher(runtime, 1, 4);
                 TestHttpServer server = new TestHttpServer(new WorkflowApiHandler(runtime, dispatcher,
                         new WorkflowTemplateRegistry(project), "test-api"))) {
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + server.port();
                HttpResponse<String> unsafe = client.send(request(base + "/v1/workflows", "POST",
                        "{\"template_id\":\"noop\",\"argv\":[\"cmd\"]}", "unsafe").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(400, unsafe.statusCode());
                assertTrue(unsafe.body().contains("unsupported_field"));

                HttpResponse<String> first = client.send(request(base + "/v1/workflows", "POST",
                        "{\"template_id\":\"noop\",\"goal\":\"one\"}", "conflict").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(202, first.statusCode());
                HttpResponse<String> conflict = client.send(request(base + "/v1/workflows", "POST",
                        "{\"template_id\":\"noop\",\"goal\":\"two\"}", "conflict").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(409, conflict.statusCode());
                assertTrue(conflict.body().contains("idempotency_conflict"));
                String runId = extract(first.body(), "wf_");
                waitFor(() -> isTerminal(runtime.get(runId).status()));
                waitFor(() -> !dispatcher.isScheduled(runId));
            }
        }
    }

    @Test
    void boundsRequestBodiesAndRedactsCommandArtifactPayload(@TempDir Path tempDir) throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("workflow.db"))) {
            WorkflowRuntimeService runtime = runtime(store, project);
            try (WorkflowDispatcher dispatcher = new WorkflowDispatcher(runtime, 1, 4);
                 TestHttpServer server = new TestHttpServer(new WorkflowApiHandler(runtime, dispatcher,
                         new WorkflowTemplateRegistry(project), "test-api"))) {
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + server.port();
                String oversized = "{\"template_id\":\"noop\",\"goal\":\"" + "x".repeat(70_000) + "\"}";
                HttpResponse<String> rejected = client.send(request(base + "/v1/workflows", "POST", oversized,
                        "too-large").build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(413, rejected.statusCode(), rejected.body());

                prepareCommandArtifact(store, project);
                HttpResponse<String> artifacts = client.send(request(base
                                + "/v1/workflows/artifact-run/steps/step/attempts/1/artifacts", "GET", "", null)
                                .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, artifacts.statusCode(), artifacts.body());
                assertTrue(artifacts.body().contains("command_id"), artifacts.body());
                assertTrue(artifacts.body().contains("redacted"), artifacts.body());
                assertTrue(!artifacts.body().contains("C:\\\\secret"), artifacts.body());
                assertTrue(!artifacts.body().contains("TOP_SECRET_COMMAND_OUTPUT"), artifacts.body());
                assertTrue(!artifacts.body().contains("--dangerous-flag"), artifacts.body());
            }
        }
    }

    @Test
    void persistsReviewsAndSubmitsFrozenPlanWithReconnectableSse(@TempDir Path tempDir) throws Exception {
        Path project = Files.createDirectories(tempDir.resolve("project"));
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(tempDir.resolve("workflow.db"))) {
            WorkflowRuntimeService runtime = runtime(store, project);
            try (WorkflowDispatcher dispatcher = new WorkflowDispatcher(runtime, 1, 4);
                 TestHttpServer server = new TestHttpServer(new WorkflowApiHandler(runtime, dispatcher,
                         new WorkflowTemplateRegistry(project), "test-api"))) {
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + server.port();
                HttpResponse<String> created = client.send(request(base + "/v1/workflow-plans", "POST",
                        "{\"template_id\":\"noop\",\"goal\":\"review first\"}", "plan-key").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(201, created.statusCode(), created.body());
                var createdJson = ArtifactContracts.mapper().readTree(created.body());
                String planId = createdJson.path("id").asText();
                String fingerprint = createdJson.path("definition_sha256").asText();
                assertTrue(created.body().contains("pending_review"));

                HttpResponse<String> approved = client.send(request(base + "/v1/workflow-plans/" + planId
                                + "/decisions", "POST", "{\"decision\":\"approve\","
                                + "\"definition_sha256\":\"" + fingerprint + "\"}", null).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, approved.statusCode(), approved.body());
                assertTrue(approved.body().contains("approved"));

                HttpResponse<String> submitted = client.send(request(base + "/v1/workflows", "POST",
                        "{\"plan_id\":\"" + planId + "\"}", "plan-run-key").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(202, submitted.statusCode(), submitted.body());
                String runId = extract(submitted.body(), "wf_");
                waitFor(() -> isTerminal(runtime.get(runId).status()));

                HttpRequest sseRequest = HttpRequest.newBuilder(URI.create(base + "/v1/workflows/" + runId
                                + "/events?stream=true"))
                        .timeout(Duration.ofSeconds(3)).header("Accept", "text/event-stream")
                        .header("Last-Event-ID", "0").GET().build();
                HttpResponse<String> sse = client.send(sseRequest, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, sse.statusCode(), sse.body());
                assertTrue(sse.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));
                assertTrue(sse.body().contains("event: workflow.transition"), sse.body());
                assertTrue(sse.body().contains("event: workflow.terminal"), sse.body());

                HttpResponse<String> plan = client.send(request(base + "/v1/workflow-plans/" + planId,
                        "GET", "", null).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, plan.statusCode(), plan.body());
                assertTrue(plan.body().contains("submitted"));
                assertTrue(plan.body().contains(runId));

                HttpResponse<String> replay = client.send(request(base + "/v1/workflows", "POST",
                        "{\"plan_id\":\"" + planId + "\"}", "another-key").build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, replay.statusCode(), replay.body());
                assertTrue(replay.body().contains("\"replayed\":true"), replay.body());
                assertTrue(replay.body().contains(runId), replay.body());
            }
        }
    }

    private static void prepareCommandArtifact(SqliteWorkflowStore store, Path project) {
        WorkflowDefinition definition = new WorkflowDefinition("artifact-run", "artifact redaction",
                project.toString(), List.of(new StepDefinition("step", "step", List.of(), StepKind.READ_ONLY,
                new StepAction(StepAction.ActionType.NOOP, "", List.of()), RetryPolicy.none(),
                GatePolicy.passWithoutEvidence())));
        store.createRun(definition);
        store.promoteReadySteps("artifact-run");
        store.claimReadyStep("artifact-run", "worker", Duration.ofSeconds(30));
        store.startAttempt("artifact-run", "step", null, "worker");
        store.finishExecution("artifact-run", "step", 1, "{}", null, null);
        CommandReceiptArtifact receipt = new CommandReceiptArtifact("verify", List.of("tool", "--dangerous-flag"),
                "C:\\secret", Instant.now(), Instant.now(), 7L, 0, false, false,
                "TOP_SECRET_COMMAND_OUTPUT", "TOP_SECRET_COMMAND_ERROR", false, false,
                ArtifactContracts.sha256("out"), ArtifactContracts.sha256("err"));
        store.appendArtifacts(List.of(ArtifactContracts.envelope(ArtifactKind.COMMAND_RECEIPT,
                "artifact-run", "step", 1, ArtifactContracts.COMMAND_PRODUCER, receipt)));
    }

    private static WorkflowRuntimeService runtime(SqliteWorkflowStore store, Path project) {
        SideGitManager snapshots = new SideGitManager(project,
                new SnapshotConfig(false, project.resolve("snapshots"), 2, List.of("target")));
        WorkflowEngine engine = new WorkflowEngine(store, snapshots, context -> StepExecutionOutcome.completed("ok"));
        return new WorkflowRuntimeService(store, engine);
    }

    private static HttpRequest.Builder request(String url, String method, String body, String key) {
        HttpRequest.BodyPublisher publisher = body == null || body.isEmpty()
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json").method(method, publisher);
        if (key != null) {
            builder.header("Idempotency-Key", key);
        }
        return builder;
    }

    private static String extract(String body, String prefix) {
        int start = body.indexOf(prefix);
        assertTrue(start >= 0, body);
        int end = body.indexOf('"', start);
        return body.substring(start, end);
    }

    private static void waitFor(java.util.function.BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (done.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertTrue(done.getAsBoolean(), "workflow did not finish in time");
    }

    private static boolean isTerminal(com.paicli.workflow.model.WorkflowStatus status) {
        return status == com.paicli.workflow.model.WorkflowStatus.SUCCEEDED
                || status == com.paicli.workflow.model.WorkflowStatus.FAILED
                || status == com.paicli.workflow.model.WorkflowStatus.CANCELED;
    }

    private static final class TestHttpServer implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor;

        private TestHttpServer(WorkflowApiHandler handler) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            executor = Executors.newSingleThreadExecutor();
            server.setExecutor(executor);
            server.createContext("/v1/workflows", handler::handleAuthorized);
            server.createContext("/v1/workflow-plans", handler::handleAuthorized);
            server.createContext("/v1/approvals", handler::handleAuthorized);
            server.start();
        }

        private int port() {
            return server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
