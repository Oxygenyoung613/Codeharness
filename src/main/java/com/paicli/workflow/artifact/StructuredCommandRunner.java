package com.paicli.workflow.artifact;

import com.paicli.workflow.gate.CommandSpec;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class StructuredCommandRunner {
    private static final int DEFAULT_PREVIEW_BYTES = 64 * 1024;
    private final int previewBytes;

    public StructuredCommandRunner() {
        this(DEFAULT_PREVIEW_BYTES);
    }

    public StructuredCommandRunner(int previewBytes) {
        this.previewBytes = Math.max(1024, previewBytes);
    }

    public CommandReceiptArtifact run(CommandSpec spec, Path projectRoot) {
        Path root = normalize(projectRoot);
        return run(spec, root, root);
    }

    public CommandReceiptArtifact run(CommandSpec spec, Path projectRoot, Path cwd) {
        Path root = normalize(projectRoot);
        Path workingDirectory = normalize(cwd);
        if (!workingDirectory.startsWith(root)) {
            throw new IllegalArgumentException("Command cwd escapes workflow project root: " + workingDirectory);
        }
        Instant started = Instant.now();
        Process process;
        try {
            process = new ProcessBuilder(spec.argv()).directory(workingDirectory.toFile()).start();
        } catch (IOException e) {
            Instant finished = Instant.now();
            String error = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            return receipt(spec, workingDirectory, started, finished, null, false, false,
                    StreamResult.empty(), StreamResult.of(error, previewBytes));
        }

        ExecutorService readers = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "paicli-workflow-command-stream");
            thread.setDaemon(true);
            return thread;
        });
        Future<StreamResult> stdout = readers.submit(new StreamCollector(process.getInputStream(), previewBytes));
        Future<StreamResult> stderr = readers.submit(new StreamCollector(process.getErrorStream(), previewBytes));
        boolean timedOut = false;
        boolean canceled = false;
        Integer exitCode = null;
        try {
            if (process.waitFor(spec.timeoutSeconds(), TimeUnit.SECONDS)) {
                exitCode = process.exitValue();
            } else {
                timedOut = true;
                stop(process);
            }
        } catch (InterruptedException e) {
            canceled = true;
            stop(process);
            Thread.currentThread().interrupt();
        }
        Instant finished = Instant.now();
        StreamResult out = await(stdout);
        StreamResult err = await(stderr);
        readers.shutdownNow();
        return receipt(spec, workingDirectory, started, finished, exitCode, timedOut, canceled, out, err);
    }

    public ArtifactEnvelope<CommandReceiptArtifact> runArtifact(
            String runId, String stepId, int attempt, CommandSpec spec, Path projectRoot) {
        CommandReceiptArtifact payload = run(spec, projectRoot);
        return ArtifactContracts.envelope(ArtifactKind.COMMAND_RECEIPT, runId, stepId, attempt,
                ArtifactContracts.COMMAND_PRODUCER, payload);
    }

    private static CommandReceiptArtifact receipt(CommandSpec spec, Path cwd, Instant started, Instant finished,
                                                   Integer exitCode, boolean timedOut, boolean canceled,
                                                   StreamResult stdout, StreamResult stderr) {
        return new CommandReceiptArtifact(spec.id(), spec.argv(), cwd.toString(), started, finished,
                Math.max(0, finished.toEpochMilli() - started.toEpochMilli()), exitCode, timedOut, canceled,
                stdout.preview(), stderr.preview(), stdout.truncated(), stderr.truncated(),
                stdout.sha256(), stderr.sha256());
    }

    private static void stop(Process process) {
        process.destroy();
        try {
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private static StreamResult await(Future<StreamResult> future) {
        try {
            return future.get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            future.cancel(true);
            return StreamResult.of("stream read failed: " + e.getMessage(), DEFAULT_PREVIEW_BYTES);
        }
    }

    private static Path normalize(Path path) {
        if (path == null) {
            throw new IllegalArgumentException("Command path cannot be null");
        }
        return path.toAbsolutePath().normalize();
    }

    private record StreamResult(String preview, boolean truncated, String sha256) {
        static StreamResult empty() {
            return of("", DEFAULT_PREVIEW_BYTES);
        }

        static StreamResult of(String value, int limit) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            int length = Math.min(bytes.length, limit);
            return new StreamResult(new String(bytes, 0, length, StandardCharsets.UTF_8), bytes.length > limit,
                    ArtifactContracts.sha256(bytes));
        }
    }

    private static final class StreamCollector implements Callable<StreamResult> {
        private final InputStream input;
        private final int previewLimit;

        private StreamCollector(InputStream input, int previewLimit) {
            this.input = input;
            this.previewLimit = previewLimit;
        }

        @Override
        public StreamResult call() throws Exception {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] preview = new byte[previewLimit];
            int previewLength = 0;
            long total = 0;
            byte[] buffer = new byte[8192];
            int read;
            try (input) {
                while ((read = input.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                    total += read;
                    int copy = Math.min(read, previewLimit - previewLength);
                    if (copy > 0) {
                        System.arraycopy(buffer, 0, preview, previewLength, copy);
                        previewLength += copy;
                    }
                }
            }
            return new StreamResult(new String(preview, 0, previewLength, StandardCharsets.UTF_8),
                    total > previewLimit, HexFormat.of().formatHex(digest.digest()));
        }
    }
}
