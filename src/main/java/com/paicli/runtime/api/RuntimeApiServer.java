package com.paicli.runtime.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paicli.config.RuntimeConfigResolver;
import com.paicli.runtime.health.RuntimeCapabilityStatus;
import com.paicli.runtime.health.RuntimeHealthReport;
import com.paicli.runtime.health.RuntimeHealthService;
import com.paicli.runtime.task.TaskRunner;
import com.paicli.workflow.observability.WorkflowMetrics;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Authenticated, loopback-first HTTP boundary for the runtime.
 *
 * <p>The server intentionally keeps the thread API and workflow API separate:
 * a supplied workflow handler owns only the /v1/workflows and /v1/approvals
 * route families. It never turns arbitrary HTTP JSON into a shell command or
 * a workflow definition.</p>
 */
public class RuntimeApiServer implements AutoCloseable {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_THREAD_INPUT_BYTES = 32 * 1024;
    private static final int HTTP_WORKERS = 4;
    private static final int HTTP_QUEUE_CAPACITY = 128;
    private static final int TURN_WORKERS = 2;
    private static final int TURN_QUEUE_CAPACITY = 32;

    private final RuntimeThreadStore store;
    private final TaskRunner runner;
    private final String apiKey;
    private final String metricsKey;
    private final RuntimeHealthService health;
    private final BooleanSupplier llmAvailable;
    private final HttpServer server;
    private final ThreadPoolExecutor requestExecutor;
    private final ThreadPoolExecutor turnExecutor;

    /** Backward-compatible loopback-only constructor. */
    public RuntimeApiServer(RuntimeThreadStore store, TaskRunner runner, int port, String apiKey) throws IOException {
        this(store, runner, port, "127.0.0.1", apiKey, apiKey, null, null, () -> true);
    }

    /**
     * Creates the runtime HTTP surface with explicitly supplied capabilities
     * and an optional workflow route handler. The caller is responsible for
     * keeping the API key out of logs and response payloads.
     */
    public RuntimeApiServer(RuntimeThreadStore store, TaskRunner runner, int port, String bindAddress,
                            String apiKey, RuntimeHealthService health, HttpHandler workflowHandler)
            throws IOException {
        this(store, runner, port, bindAddress, apiKey, null, health, workflowHandler, () -> true);
    }

    /**
     * Allows a degraded runtime to reject LLM-dependent Thread Turns at the
     * HTTP boundary rather than accepting a turn that can only fail later.
     */
    public RuntimeApiServer(RuntimeThreadStore store, TaskRunner runner, int port, String bindAddress,
                            String apiKey, RuntimeHealthService health, HttpHandler workflowHandler,
                            BooleanSupplier llmAvailable)
            throws IOException {
        this(store, runner, port, bindAddress, apiKey, null, health, workflowHandler, llmAvailable);
    }

    /**
     * Creates separate control-plane and metrics credentials. When the
     * metrics credential is absent, the control credential is retained only
     * for source compatibility; production deployments should set a distinct
     * value so a Prometheus scrape token cannot mutate workflows.
     */
    public RuntimeApiServer(RuntimeThreadStore store, TaskRunner runner, int port, String bindAddress,
                            String apiKey, String metricsKey, RuntimeHealthService health,
                            HttpHandler workflowHandler, BooleanSupplier llmAvailable)
            throws IOException {
        if (store == null || runner == null) {
            throw new IllegalArgumentException("Runtime thread store and runner are required");
        }
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("Runtime API requires PAICLI_RUNTIME_API_KEY or -Dpaicli.runtime.api.key");
        }
        this.store = store;
        this.runner = runner;
        this.apiKey = apiKey.trim();
        this.metricsKey = metricsKey == null || metricsKey.isBlank() ? this.apiKey : metricsKey.trim();
        this.health = health == null ? new RuntimeHealthService() : health;
        this.llmAvailable = llmAvailable == null ? () -> true : llmAvailable;
        this.server = HttpServer.create(new InetSocketAddress(requireBindAddress(bindAddress), port), 0);
        this.requestExecutor = boundedExecutor(HTTP_WORKERS, HTTP_QUEUE_CAPACITY, "paicli-runtime-http");
        this.turnExecutor = boundedExecutor(TURN_WORKERS, TURN_QUEUE_CAPACITY, "paicli-runtime-turn");
        this.server.createContext("/v1/threads", this::handleThreads);
        this.server.createContext("/metrics", this::handleMetrics);
        this.server.createContext("/health/live", exchange -> handleHealth(exchange, true));
        this.server.createContext("/health/ready", exchange -> handleHealth(exchange, false));
        this.server.createContext("/v1/capabilities", this::handleCapabilities);
        if (workflowHandler != null) {
            this.server.createContext("/v1/workflows", exchange -> handleProtected(exchange, workflowHandler));
            this.server.createContext("/v1/workflow-plans", exchange -> handleProtected(exchange, workflowHandler));
            this.server.createContext("/v1/approvals", exchange -> handleProtected(exchange, workflowHandler));
        }
        this.server.setExecutor(requestExecutor);
    }

    /**
     * Reads a key from a system property, then environment, then an explicit
     * secret file. The file form supports Docker secrets without injecting a
     * credential into a container image or command line.
     */
    public static String configuredApiKey() {
        return configuredKey("paicli.runtime.api.key", "PAICLI_RUNTIME_API_KEY",
                "paicli.runtime.api.key.file", "PAICLI_RUNTIME_API_KEY_FILE", "Runtime API");
    }

    /** Resolves the least-privilege credential accepted by {@code GET /metrics}. */
    public static String configuredMetricsKey() {
        return configuredKey("paicli.runtime.metrics.key", "PAICLI_RUNTIME_METRICS_KEY",
                "paicli.runtime.metrics.key.file", "PAICLI_RUNTIME_METRICS_KEY_FILE", "Runtime metrics");
    }

    /** System property takes precedence; exposing off-loopback is explicit opt-in. */
    public static String configuredBindAddress() {
        String configured = RuntimeConfigResolver.resolve("paicli.runtime.bind.address",
                "PAICLI_RUNTIME_BIND_ADDRESS");
        return configured == null || configured.isBlank() ? "127.0.0.1" : requireBindAddress(configured);
    }

    public static boolean isLoopbackBindAddress(String bindAddress) {
        try {
            return InetAddress.getByName(requireBindAddress(bindAddress)).isLoopbackAddress();
        } catch (IOException ignored) {
            return false;
        }
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String bindAddress() {
        return server.getAddress().getHostString();
    }

    private void handleThreads(HttpExchange exchange) throws IOException {
        try {
            if (!authorized(exchange)) {
                writeJson(exchange, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("POST".equals(method) && "/v1/threads".equals(path)) {
                String id = store.createThread();
                writeJson(exchange, 200, "{\"id\":\"" + id + "\",\"object\":\"thread\"}");
                return;
            }
            if ("POST".equals(method) && path.matches("/v1/threads/[^/]+/turns")) {
                handleTurn(exchange, threadId(path));
                return;
            }
            if ("GET".equals(method) && path.matches("/v1/threads/[^/]+/events")) {
                handleEvents(exchange, threadId(path));
                return;
            }
            writeJson(exchange, 404, "{\"error\":\"not_found\"}");
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"invalid_request\"}");
        } catch (RejectedExecutionException e) {
            writeJson(exchange, 503, "{\"error\":\"runtime_overloaded\"}");
        } catch (Exception e) {
            writeJson(exchange, 500, "{\"error\":\"internal_error\"}");
        }
    }

    private void handleMetrics(HttpExchange exchange) throws IOException {
        if (!metricsAuthorized(exchange)) {
            writeJson(exchange, 401, "{\"error\":\"unauthorized\"}");
            return;
        }
        if (!"GET".equals(exchange.getRequestMethod())) {
            writeJson(exchange, 405, "{\"error\":\"method_not_allowed\"}");
            return;
        }
        byte[] body = WorkflowMetrics.global().scrape().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", WorkflowMetrics.PROMETHEUS_CONTENT_TYPE);
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private void handleHealth(HttpExchange exchange, boolean live) throws IOException {
        if (!authorized(exchange)) {
            writeJson(exchange, 401, "{\"error\":\"unauthorized\"}");
            return;
        }
        if (!"GET".equals(exchange.getRequestMethod())) {
            writeJson(exchange, 405, "{\"error\":\"method_not_allowed\"}");
            return;
        }
        boolean probe = !live && queryFlag(exchange, "probe");
        RuntimeHealthReport report = live ? health.live()
                : probe ? health.readyWithOptionalProbes() : health.ready();
        String body = live ? health.liveJson()
                : probe ? health.readyWithOptionalProbesJson() : health.readyJson();
        writeJson(exchange, report.status() == RuntimeCapabilityStatus.DOWN ? 503 : 200, body);
    }

    private void handleCapabilities(HttpExchange exchange) throws IOException {
        if (!authorized(exchange)) {
            writeJson(exchange, 401, "{\"error\":\"unauthorized\"}");
            return;
        }
        if (!"GET".equals(exchange.getRequestMethod())) {
            writeJson(exchange, 405, "{\"error\":\"method_not_allowed\"}");
            return;
        }
        writeJson(exchange, 200, queryFlag(exchange, "probe")
                ? health.capabilitiesWithOptionalProbesJson() : health.capabilitiesJson());
    }

    private static boolean queryFlag(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return false;
        }
        for (String part : query.split("&")) {
            String[] pair = part.split("=", 2);
            if (name.equals(pair[0])) {
                return pair.length == 1 || "true".equalsIgnoreCase(pair[1]) || "1".equals(pair[1]);
            }
        }
        return false;
    }

    private void handleProtected(HttpExchange exchange, HttpHandler handler) throws IOException {
        if (!authorized(exchange)) {
            writeJson(exchange, 401, "{\"error\":\"unauthorized\"}");
            return;
        }
        try {
            handler.handle(exchange);
        } catch (IllegalArgumentException e) {
            writeJson(exchange, 400, "{\"error\":\"invalid_request\"}");
        } catch (RejectedExecutionException e) {
            writeJson(exchange, 503, "{\"error\":\"runtime_overloaded\"}");
        } catch (Exception e) {
            writeJson(exchange, 500, "{\"error\":\"internal_error\"}");
        }
    }

    private void handleTurn(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        if (!llmAvailable.getAsBoolean()) {
            writeJson(exchange, 503,
                    "{\"error\":\"capability_unavailable\",\"capability\":\"llm\"}");
            return;
        }
        JsonNode body = MAPPER.readTree(readBody(exchange, MAX_THREAD_INPUT_BYTES));
        if (body == null || !body.isObject()) {
            writeJson(exchange, 400, "{\"error\":\"invalid_request\"}");
            return;
        }
        String input = body.path("input").asText("");
        if (input.isBlank()) {
            writeJson(exchange, 400, "{\"error\":\"input_required\"}");
            return;
        }
        if (input.getBytes(StandardCharsets.UTF_8).length > MAX_THREAD_INPUT_BYTES) {
            writeJson(exchange, 413, "{\"error\":\"input_too_large\"}");
            return;
        }
        String turnId = "turn_" + Long.toHexString(System.nanoTime());
        store.appendEvent(threadId, "turn.started",
                "{\"turn_id\":\"" + turnId + "\",\"input\":\"" + escape(input) + "\"}");
        try {
            turnExecutor.submit(() -> runTurn(threadId, turnId, input));
        } catch (RejectedExecutionException e) {
            store.appendEvent(threadId, "turn.failed",
                    "{\"turn_id\":\"" + turnId + "\",\"error\":\"runtime_overloaded\"}");
            writeJson(exchange, 503, "{\"error\":\"runtime_overloaded\"}");
            return;
        }
        writeJson(exchange, 202, "{\"id\":\"" + turnId + "\",\"object\":\"turn\",\"status\":\"running\"}");
    }

    private void runTurn(String threadId, String turnId, String input) {
        try {
            String result = runner.run(input);
            store.appendEvent(threadId, "message.delta",
                    "{\"turn_id\":\"" + turnId + "\",\"content\":\"" + escape(result) + "\"}");
            store.appendEvent(threadId, "turn.completed",
                    "{\"turn_id\":\"" + turnId + "\",\"status\":\"completed\"}");
        } catch (Exception e) {
            store.appendEvent(threadId, "turn.failed",
                    "{\"turn_id\":\"" + turnId + "\",\"error\":\"task_failed\"}");
        }
    }

    private void handleEvents(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        long after = parseAfter(exchange.getRequestURI().getQuery());
        List<RuntimeEvent> events = store.events(threadId, after);
        byte[] body = formatSse(events).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    private boolean authorized(HttpExchange exchange) {
        return authorized(exchange, apiKey);
    }

    private boolean metricsAuthorized(HttpExchange exchange) {
        return authorized(exchange, metricsKey);
    }

    private static boolean authorized(HttpExchange exchange, String expectedKey) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        String direct = exchange.getRequestHeaders().getFirst("X-PaiCLI-API-Key");
        return equalsSecret("Bearer " + expectedKey, authorization) || equalsSecret(expectedKey, direct);
    }

    private static boolean equalsSecret(String expected, String actual) {
        if (actual == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    private static String threadId(String path) {
        String[] parts = path.split("/");
        return parts.length >= 4 ? parts[3] : "";
    }

    private static long parseAfter(String query) {
        if (query == null || query.isBlank()) {
            return 0;
        }
        for (String part : query.split("&")) {
            if (part.startsWith("after=")) {
                try {
                    return Long.parseLong(part.substring("after=".length()));
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static String formatSse(List<RuntimeEvent> events) {
        StringBuilder sb = new StringBuilder();
        for (RuntimeEvent event : events) {
            sb.append("id: ").append(event.id()).append('\n');
            sb.append("event: ").append(event.type()).append('\n');
            sb.append("data: ").append(event.data()).append("\n\n");
        }
        return sb.toString();
    }

    private static byte[] readBody(HttpExchange exchange, int maxBytes) throws IOException {
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null && !length.isBlank()) {
            try {
                if (Long.parseLong(length) > maxBytes) {
                    throw new IllegalArgumentException("request body is too large");
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("invalid Content-Length", e);
            }
        }
        try (InputStream input = exchange.getRequestBody()) {
            byte[] body = input.readNBytes(maxBytes + 1);
            if (body.length > maxBytes) {
                throw new IllegalArgumentException("request body is too large");
            }
            return body;
        }
    }

    private static void writeJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    private static String requireBindAddress(String bindAddress) {
        if (bindAddress == null || bindAddress.isBlank()) {
            throw new IllegalArgumentException("Runtime API bind address must not be blank");
        }
        return bindAddress.trim();
    }

    private static ThreadPoolExecutor boundedExecutor(int workers, int queueCapacity, String name) {
        return new ThreadPoolExecutor(
                workers,
                workers,
                30,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                runnable -> {
                    Thread thread = new Thread(runnable, name);
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static String configuredKey(String propertyName, String environmentName,
                                        String filePropertyName, String fileEnvironmentName,
                                        String displayName) {
        String configured = RuntimeConfigResolver.resolve(propertyName, environmentName);
        if (configured == null || configured.isBlank()) {
            String keyFile = RuntimeConfigResolver.resolve(filePropertyName, fileEnvironmentName);
            if (keyFile != null && !keyFile.isBlank()) {
                try {
                    configured = Files.readString(Path.of(keyFile), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalArgumentException("Unable to read " + displayName + " key file", e);
                }
            }
        }
        return configured == null ? null : configured.trim();
    }

    @Override
    public void close() {
        server.stop(0);
        requestExecutor.shutdownNow();
        turnExecutor.shutdownNow();
    }
}
