import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paicli.agent.Agent;
import com.paicli.hitl.ApprovalRequest;
import com.paicli.hitl.ApprovalResult;
import com.paicli.llm.DeepSeekClient;
import com.paicli.llm.LlmClient;
import com.paicli.render.Renderer;
import com.paicli.render.StatusInfo;
import com.paicli.snapshot.SnapshotService;
import com.paicli.tool.ToolRegistry;
import com.paicli.workflow.gate.CommandSpec;
import com.paicli.workflow.gate.ExecutionResultAssertion;
import com.paicli.workflow.gate.GatePolicy;
import com.paicli.workflow.gate.OutOfScopeDiffDecision;
import com.paicli.workflow.model.RetryPolicy;
import com.paicli.workflow.model.StepAction;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.runtime.PaiCliStepExecutor;
import com.paicli.workflow.runtime.WorkflowEngine;
import com.paicli.workflow.store.SqliteWorkflowStore;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * End-to-end benchmark for the real Agent -> tool -> Side-Git -> SQLite -> Artifact Gate path.
 *
 * <p>This is intentionally outside the Maven production source set. See benchmarks/README.md
 * for compilation and execution instructions.</p>
 */
public final class AgentFullChainBenchmark {
    public static void main(String[] args) throws Exception {
        String apiKey = System.getenv("DEEPSEEK_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("DEEPSEEK_API_KEY missing");
        }
        Path base = Path.of("target", "agent-full-chain-" + System.currentTimeMillis())
                .toAbsolutePath().normalize();
        Files.createDirectories(base);
        int[] levels = args.length > 0
                ? java.util.Arrays.stream(args[0].split(",")).mapToInt(Integer::parseInt).toArray()
                : new int[]{1, 2, 4};
        int requestOverride = args.length > 1 ? Integer.parseInt(args[1]) : -1;
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(base.resolve("workflow.db"))) {
            for (int concurrency : levels) {
                int requests = requestOverride > 0 ? requestOverride : Math.max(4, concurrency);
                LevelResult result = runLevel(apiKey, base, store, concurrency, requests);
                print(result);
                if (result.failures() > Math.max(1, requests / 10)) {
                    System.out.println("FULL_CHAIN_STOP_REASON=failure_rate_above_10_percent");
                    break;
                }
            }
        }
        System.out.println("FULL_CHAIN_DIR=" + base);
    }

    private static LevelResult runLevel(String apiKey, Path base, SqliteWorkflowStore store,
                                        int concurrency, int requests) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(Math.min(concurrency, requests));
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Result>> futures = new ArrayList<>();
        for (int i = 0; i < requests; i++) {
            int index = i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                return runWorkflow(apiKey, base, store, concurrency, index);
            }));
        }
        ready.await();
        long began = System.nanoTime();
        start.countDown();
        List<Result> results = new ArrayList<>();
        for (Future<Result> future : futures) {
            results.add(future.get());
        }
        double seconds = (System.nanoTime() - began) / 1_000_000_000.0;
        pool.shutdownNow();
        return new LevelResult(concurrency, requests, seconds, results);
    }

    private static Result runWorkflow(String apiKey, Path base, SqliteWorkflowStore store,
                                      int concurrency, int index) {
        long began = System.nanoTime();
        SnapshotService snapshots = null;
        try {
            String suffix = concurrency + "-" + index + "-"
                    + UUID.randomUUID().toString().substring(0, 8);
            String runId = "full-" + suffix;
            String nonce = "TOKEN_"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 20).toUpperCase();
            Path workspace = base.resolve("workspace-" + suffix);
            Files.createDirectories(workspace);
            Path source = workspace.resolve("LargeContext.java");
            Files.writeString(source, largeJavaSource(nonce));
            long contextBytes = Files.size(source);

            CountingDeepSeekClient client = new CountingDeepSeekClient(
                    apiKey, "deepseek-v4-flash");
            ToolRegistry tools = new ToolRegistry();
            tools.setProjectPath(workspace.toString());
            snapshots = tools.getSnapshotService();
            Agent agent = new Agent(client, tools);
            agent.setRenderer(new SilentRenderer());
            agent.setReturnFinalResponseWhenStreamed(true);

            String report = "reports/TEST-" + runId + ".xml";
            String xml = "<testsuite name=\"FullChain\" tests=\"1\" failures=\"0\" errors=\"0\" "
                    + "skipped=\"0\" time=\"0.001\"><testcase classname=\"FullChain\" "
                    + "name=\"verified\"/></testsuite>";
            String encodedXml = java.util.Base64.getEncoder().encodeToString(
                    xml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String script = "New-Item -ItemType Directory -Force 'reports' | Out-Null; "
                    + "[IO.File]::WriteAllBytes('" + report
                    + "',[Convert]::FromBase64String('" + encodedXml + "'))";
            CommandSpec verification = new CommandSpec("verify-" + runId,
                    List.of("powershell", "-NoProfile", "-NonInteractive", "-Command", script), 30);
            GatePolicy gate = new GatePolicy(false, List.of("**"), List.of(verification),
                    List.of(report), true, OutOfScopeDiffDecision.MANUAL_APPROVAL,
                    List.of(), false,
                    List.of(ExecutionResultAssertion.stringContains(
                            "verification-token", "/summary", nonce)));
            StepDefinition step = new StepDefinition(
                    "inspect",
                    "Long-context tool and Gate verification",
                    List.of(),
                    StepKind.READ_ONLY,
                    StepAction.paicliTask(
                            "You must call read_file with path=LargeContext.java and omit offset/limit. "
                                    + "After reading the entire file, extract the value of the "
                                    + "VERIFICATION_TOKEN constant at the end. Do not call any other tool. "
                                    + "Reply exactly in the form CHAIN_OK <token>."),
                    RetryPolicy.none(),
                    gate);
            WorkflowDefinition definition = new WorkflowDefinition(
                    runId,
                    "Read long code through a tool and pass deterministic Artifact Gate",
                    workspace.toString(),
                    List.of(step));

            WorkflowEngine engine = new WorkflowEngine(
                    store, snapshots.manager(), new PaiCliStepExecutor(agent));
            store.createRun(definition);
            var completed = engine.resume(runId);
            var attempt = store.findAttempt(runId, "inspect", 1).orElseThrow();
            String receipt = attempt.executorResultJson();
            int artifacts = store.listArtifacts(runId, "inspect", 1).size();
            int events = store.listEvents(runId, "inspect").size();
            boolean verified = completed.status().name().equals("SUCCEEDED")
                    && receipt.contains(nonce)
                    && artifacts == 4
                    && events == 6
                    && client.calls() >= 2;
            double totalMs = (System.nanoTime() - began) / 1_000_000.0;
            return new Result(verified, totalMs, client.llmMillis(), client.calls(),
                    client.inputTokens(), client.outputTokens(), client.cachedTokens(), contextBytes,
                    artifacts, events, verified ? null
                    : "contract_mismatch status=" + completed.status()
                            + " artifacts=" + artifacts
                            + " events=" + events
                            + " calls=" + client.calls()
                            + " tokenFound=" + receipt.contains(nonce));
        } catch (Exception error) {
            return new Result(false, (System.nanoTime() - began) / 1_000_000.0,
                    0, 0, 0, 0, 0, 0, 0, 0,
                    error.getClass().getSimpleName() + ":" + error.getMessage());
        } finally {
            if (snapshots != null) {
                snapshots.close();
            }
        }
    }

    private static String largeJavaSource(String nonce) {
        StringBuilder source = new StringBuilder(
                "package benchmark;\npublic final class LargeContext {\n");
        for (int i = 0; i < 600; i++) {
            source.append("  public static int compute").append(i)
                    .append("(int value) { return value * ")
                    .append((i % 17) + 1).append(" + ").append(i)
                    .append("; } // deterministic code context line ").append(i).append('\n');
        }
        source.append("  public static final String VERIFICATION_TOKEN = \"")
                .append(nonce).append("\";\n}\n");
        return source.toString();
    }

    private static void print(LevelResult level) {
        List<Double> total = level.results().stream().map(Result::totalMillis).sorted().toList();
        List<Double> llm = level.results().stream().map(Result::llmMillis).sorted().toList();
        long success = level.results().stream().filter(Result::success).count();
        long input = level.results().stream().mapToLong(Result::inputTokens).sum();
        long output = level.results().stream().mapToLong(Result::outputTokens).sum();
        long cached = level.results().stream().mapToLong(Result::cachedTokens).sum();
        long calls = level.results().stream().mapToLong(Result::llmCalls).sum();
        long bytes = level.results().stream().mapToLong(Result::contextBytes).sum();
        long artifacts = level.results().stream().mapToLong(Result::artifacts).sum();
        long events = level.results().stream().mapToLong(Result::events).sum();
        System.out.printf(Locale.ROOT,
                "FULL_CHAIN concurrency=%d requests=%d successes=%d failures=%d duration=%.2fs "
                        + "throughput=%.3f/s e2e_p50=%.2fms e2e_p95=%.2fms e2e_p99=%.2fms "
                        + "llm_p50=%.2fms llm_p95=%.2fms llm_calls=%d input_tokens=%d "
                        + "output_tokens=%d cached_tokens=%d context_bytes=%d artifacts=%d events=%d%n",
                level.concurrency(), level.requests(), success, level.failures(), level.seconds(),
                success / level.seconds(), percentile(total, .50), percentile(total, .95),
                percentile(total, .99), percentile(llm, .50), percentile(llm, .95), calls,
                input, output, cached, bytes, artifacts, events);
        level.results().stream().filter(result -> !result.success()).map(Result::error)
                .distinct().limit(5)
                .forEach(error -> System.out.println("FULL_CHAIN_ERROR=" + sanitize(error)));
    }

    private static double percentile(List<Double> sorted, double percentile) {
        int index = (int) Math.ceil(percentile * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private static String sanitize(String value) {
        return value == null ? "none"
                : value.replaceAll("(?i)sk-[a-z0-9]+", "***")
                        .replace('\n', ' ').replace('\r', ' ');
    }

    private record Result(boolean success, double totalMillis, double llmMillis, long llmCalls,
                          long inputTokens, long outputTokens, long cachedTokens, long contextBytes,
                          long artifacts, long events, String error) {
    }

    private record LevelResult(int concurrency, int requests, double seconds, List<Result> results) {
        long failures() {
            return results.stream().filter(result -> !result.success()).count();
        }
    }

    private static final class CountingDeepSeekClient extends DeepSeekClient {
        private final AtomicLong calls = new AtomicLong();
        private final AtomicLong input = new AtomicLong();
        private final AtomicLong output = new AtomicLong();
        private final AtomicLong cached = new AtomicLong();
        private final AtomicLong nanos = new AtomicLong();

        private CountingDeepSeekClient(String apiKey, String model) {
            super(apiKey, model);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws java.io.IOException {
            long began = System.nanoTime();
            try {
                ChatResponse response = super.chat(messages, tools, listener);
                calls.incrementAndGet();
                input.addAndGet(response.inputTokens());
                output.addAndGet(response.outputTokens());
                cached.addAndGet(response.cachedInputTokens());
                return response;
            } finally {
                nanos.addAndGet(System.nanoTime() - began);
            }
        }

        @Override
        protected void customizeRequestBody(ObjectNode requestBody) {
            requestBody.put("max_tokens", 512);
            requestBody.put("temperature", 0.0);
        }

        long calls() {
            return calls.get();
        }

        long inputTokens() {
            return input.get();
        }

        long outputTokens() {
            return output.get();
        }

        long cachedTokens() {
            return cached.get();
        }

        double llmMillis() {
            return nanos.get() / 1_000_000.0;
        }
    }

    private static final class SilentRenderer implements Renderer {
        private final PrintStream sink = new PrintStream(OutputStream.nullOutputStream());

        @Override
        public void start() {
        }

        @Override
        public void close() {
            sink.close();
        }

        @Override
        public PrintStream stream() {
            return sink;
        }

        @Override
        public void appendToolCalls(List<LlmClient.ToolCall> toolCalls) {
        }

        @Override
        public void appendDiff(String filePath, String before, String after) {
        }

        @Override
        public void updateStatus(StatusInfo status) {
        }

        @Override
        public ApprovalResult promptApproval(ApprovalRequest request) {
            return ApprovalResult.reject("non-interactive benchmark");
        }

        @Override
        public int openPalette(String title, List<String> items) {
            return -1;
        }

        @Override
        public boolean rendersReasoning() {
            return false;
        }
    }
}
