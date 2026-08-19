import com.paicli.snapshot.SideGitManager;
import com.paicli.workflow.artifact.ArtifactContracts;
import com.paicli.workflow.artifact.ArtifactEnvelope;
import com.paicli.workflow.artifact.ArtifactKind;
import com.paicli.workflow.artifact.CommandReceiptArtifact;
import com.paicli.workflow.artifact.SideGitDiffArtifact;
import com.paicli.workflow.artifact.StepArtifactCollector;
import com.paicli.workflow.artifact.TestReportArtifact;
import com.paicli.workflow.gate.CommandSpec;
import com.paicli.workflow.gate.DeterministicGate;
import com.paicli.workflow.gate.GateDecision;
import com.paicli.workflow.gate.GateDecisionType;
import com.paicli.workflow.gate.GatePolicy;
import com.paicli.workflow.gate.OutOfScopeDiffDecision;
import com.paicli.workflow.model.RetryPolicy;
import com.paicli.workflow.model.StepAction;
import com.paicli.workflow.model.StepDefinition;
import com.paicli.workflow.model.StepKind;
import com.paicli.workflow.model.StepStatus;
import com.paicli.workflow.model.WorkflowDefinition;
import com.paicli.workflow.runtime.WorkflowRecovery;
import com.paicli.workflow.store.SqliteWorkflowStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Deterministic Artifact Gate fault-injection load and interrupted-step recovery benchmark.
 *
 * <p>This benchmark does not call an LLM and does not require an API key.</p>
 */
public final class WorkflowResilienceBenchmark {
    private static final DeterministicGate GATE = new DeterministicGate();
    private static final CommandSpec TEST_COMMAND =
            new CommandSpec("tests", List.of("mvn", "test"), 30);
    private static final GatePolicy POLICY = new GatePolicy(
            true,
            List.of("src/**"),
            List.of(TEST_COMMAND),
            List.of("target/surefire-reports/TEST-*.xml"),
            true,
            OutOfScopeDiffDecision.MANUAL_APPROVAL,
            List.of(),
            false);

    public static void main(String[] args) throws Exception {
        int concurrency = args.length > 0 ? Integer.parseInt(args[0]) : 16;
        int workflows = args.length > 1 ? Integer.parseInt(args[1]) : 1000;
        Path base = Path.of("target", "workflow-resilience-" + System.currentTimeMillis())
                .toAbsolutePath().normalize();
        Files.createDirectories(base);
        benchmarkGateInterception(base.resolve("gate.db"), base, concurrency, workflows);
        benchmarkRecovery(base.resolve("recovery.db"), base.resolve("recovery-workspace"),
                concurrency, workflows);
        System.out.println("RESILIENCE_BENCHMARK_DIR=" + base);
    }

    private static void benchmarkGateInterception(Path db, Path root, int concurrency,
                                                  int workflows) throws Exception {
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(db)) {
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            CountDownLatch ready = new CountDownLatch(Math.min(concurrency, workflows));
            CountDownLatch start = new CountDownLatch(1);
            List<Future<GateResult>> futures = new ArrayList<>();
            for (int i = 0; i < workflows; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return runGateCase(store, root, index);
                }));
            }
            ready.await();
            long began = System.nanoTime();
            start.countDown();
            List<GateResult> results = new ArrayList<>();
            for (Future<GateResult> future : futures) {
                results.add(future.get());
            }
            double seconds = (System.nanoTime() - began) / 1_000_000_000.0;
            pool.shutdownNow();

            long invalid = results.stream().filter(result -> !result.expectedPass()).count();
            long intercepted = results.stream()
                    .filter(result -> !result.expectedPass() && result.correct()).count();
            long valid = results.stream().filter(GateResult::expectedPass).count();
            long validPassed = results.stream()
                    .filter(result -> result.expectedPass() && result.correct()).count();
            long retry = results.stream()
                    .filter(result -> result.decision() == GateDecisionType.RETRY).count();
            long approval = results.stream()
                    .filter(result -> result.decision() == GateDecisionType.MANUAL_APPROVAL).count();
            long failures = results.stream().filter(result -> result.error() != null).count();
            List<Double> latencies = results.stream().map(GateResult::millis).sorted().toList();
            System.out.printf(Locale.ROOT,
                    "GATE_LOAD concurrency=%d workflows=%d valid=%d valid_passed=%d invalid=%d "
                            + "intercepted=%d interception_rate=%.4f retry=%d approval=%d errors=%d "
                            + "throughput=%.2f/s p50=%.2fms p95=%.2fms p99=%.2fms%n",
                    concurrency, workflows, valid, validPassed, invalid, intercepted,
                    invalid == 0 ? 1.0 : intercepted / (double) invalid,
                    retry, approval, failures, workflows / seconds,
                    percentile(latencies, .50), percentile(latencies, .95),
                    percentile(latencies, .99));
            results.stream().filter(result -> result.error() != null).map(GateResult::error)
                    .distinct().limit(5)
                    .forEach(error -> System.out.println("GATE_LOAD_ERROR=" + error));
        }
    }

    private static GateResult runGateCase(SqliteWorkflowStore store, Path root, int index) {
        long began = System.nanoTime();
        int scenario = index % 5;
        String runId = "gate-" + index;
        boolean expectedPass = scenario == 0;
        try {
            store.createRun(definition(runId, root, StepKind.READ_ONLY, POLICY));
            store.promoteReadySteps(runId);
            store.claimReadyStep(runId, "worker-" + index, Duration.ofSeconds(30))
                    .orElseThrow();
            store.startAttempt(runId, "step", null, "worker-" + index);

            String path = scenario == 4 ? "README.md" : "src/A.java";
            ArtifactEnvelope<SideGitDiffArtifact> diff = diff(runId, path);
            ArtifactEnvelope<CommandReceiptArtifact> command = command(
                    runId, scenario == 2 ? 1 : 0);
            List<ArtifactEnvelope<?>> artifacts = new ArrayList<>();
            artifacts.add(diff);
            if (scenario != 1) {
                artifacts.add(command);
                artifacts.add(report(runId, command.artifactId(), scenario == 3 ? 1 : 0));
            }

            store.finishExecution(runId, "step", 1, "{}", null, diff);
            store.appendArtifacts(artifacts.stream()
                    .filter(artifact -> artifact.kind() != ArtifactKind.SIDE_GIT_DIFF).toList());
            GateDecision decision = GATE.evaluate(
                    POLICY, store.listArtifacts(runId, "step", 1), runId, "step", 1);
            store.applyGateDecision(runId, "step", decision, null);
            StepStatus status = store.findStep(runId, "step").orElseThrow().status();
            boolean correct = expectedPass
                    ? decision.type() == GateDecisionType.PASS && status == StepStatus.SUCCEEDED
                    : decision.type() != GateDecisionType.PASS && status != StepStatus.SUCCEEDED;
            return new GateResult(expectedPass, correct, decision.type(), elapsedMillis(began), null);
        } catch (Exception error) {
            return new GateResult(expectedPass, false, null, elapsedMillis(began),
                    error.getClass().getSimpleName() + ":" + error.getMessage());
        }
    }

    private static void benchmarkRecovery(Path db, Path workspace, int concurrency, int workflows)
            throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("README.md"), "recovery load\n");
        try (SqliteWorkflowStore store = new SqliteWorkflowStore(db)) {
            for (int i = 0; i < workflows; i++) {
                String runId = "recover-" + i;
                store.createRun(definition(
                        runId, workspace, StepKind.READ_ONLY, GatePolicy.passWithoutEvidence()));
                store.promoteReadySteps(runId);
                store.claimReadyStep(runId, "dead-worker", Duration.ZERO).orElseThrow();
            }
            SideGitManager sideGit = new SideGitManager(workspace);
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        new WorkflowRecovery(store, sideGit, new StepArtifactCollector(sideGit), GATE)
                                .recoverAll();
                        return null;
                    } catch (Exception error) {
                        return error.getClass().getSimpleName() + ":" + error.getMessage();
                    }
                }));
            }
            ready.await();
            long began = System.nanoTime();
            start.countDown();
            List<String> errors = new ArrayList<>();
            for (Future<String> future : futures) {
                String error = future.get();
                if (error != null) {
                    errors.add(error);
                }
            }
            double millis = elapsedMillis(began);
            pool.shutdownNow();
            long recovered = 0;
            for (int i = 0; i < workflows; i++) {
                StepStatus status = store.findStep("recover-" + i, "step").orElseThrow().status();
                if (status == StepStatus.READY) {
                    recovered++;
                }
            }
            System.out.printf(Locale.ROOT,
                    "RECOVERY_SOAK concurrency=%d stale=%d recovered=%d recovery_rate=%.4f "
                            + "errors=%d rto=%.2fms rate=%.2f_steps/s%n",
                    concurrency, workflows, recovered, recovered / (double) workflows,
                    errors.size(), millis, recovered / (millis / 1000.0));
            errors.stream().distinct().limit(5)
                    .forEach(error -> System.out.println("RECOVERY_SOAK_ERROR=" + error));
        }
    }

    private static WorkflowDefinition definition(String runId, Path root, StepKind kind,
                                                 GatePolicy policy) {
        return new WorkflowDefinition(runId, "resilience benchmark", root.toString(), List.of(
                new StepDefinition("step", "step", List.of(), kind,
                        new StepAction(StepAction.ActionType.NOOP, "", List.of()),
                        RetryPolicy.none(), policy)));
    }

    private static ArtifactEnvelope<SideGitDiffArtifact> diff(String runId, String path) {
        return ArtifactContracts.envelope(
                ArtifactKind.SIDE_GIT_DIFF,
                runId,
                "step",
                1,
                ArtifactContracts.SIDE_GIT_PRODUCER,
                new SideGitDiffArtifact(
                        "a",
                        "b",
                        List.of(new SideGitDiffArtifact.FileChange(
                                path,
                                SideGitDiffArtifact.ChangeType.MODIFY,
                                "old",
                                "new",
                                1,
                                1,
                                false))));
    }

    private static ArtifactEnvelope<CommandReceiptArtifact> command(String runId, int exitCode) {
        Instant now = Instant.now();
        return ArtifactContracts.envelope(
                ArtifactKind.COMMAND_RECEIPT,
                runId,
                "step",
                1,
                ArtifactContracts.COMMAND_PRODUCER,
                new CommandReceiptArtifact(
                        "tests",
                        TEST_COMMAND.argv(),
                        ".",
                        now,
                        now,
                        1,
                        exitCode,
                        false,
                        false,
                        "",
                        "",
                        false,
                        false,
                        ArtifactContracts.sha256(""),
                        ArtifactContracts.sha256("")));
    }

    private static ArtifactEnvelope<TestReportArtifact> report(String runId,
                                                               String commandArtifactId,
                                                               int failures) {
        return ArtifactContracts.envelope(
                ArtifactKind.TEST_REPORT,
                runId,
                "step",
                1,
                ArtifactContracts.JUNIT_PRODUCER,
                new TestReportArtifact(
                        commandArtifactId,
                        List.of("target/surefire-reports/TEST-A.xml"),
                        1,
                        failures,
                        0,
                        0,
                        1,
                        failures == 0 ? List.of() : List.of(
                                new TestReportArtifact.FailedCase(
                                        "A", "fails", "failure", "boom"))));
    }

    private static double percentile(List<Double> sorted, double percentile) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int index = (int) Math.ceil(percentile * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    private static double elapsedMillis(long began) {
        return (System.nanoTime() - began) / 1_000_000.0;
    }

    private record GateResult(boolean expectedPass, boolean correct,
                              GateDecisionType decision, double millis, String error) {
    }
}
