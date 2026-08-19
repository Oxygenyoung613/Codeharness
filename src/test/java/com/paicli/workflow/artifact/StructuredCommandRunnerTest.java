package com.paicli.workflow.artifact;

import com.paicli.workflow.gate.CommandSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StructuredCommandRunnerTest {
    @TempDir
    Path tempDir;

    @Test
    void returnsExitCodeAndHashesWithoutParsingHumanText() {
        Path java = Path.of(System.getProperty("java.home"), "bin", executable("java"));
        CommandReceiptArtifact receipt = new StructuredCommandRunner().run(
                new CommandSpec("java-version", List.of(java.toString(), "-version"), 10), tempDir);

        assertEquals(0, receipt.exitCode());
        assertTrue(receipt.succeeded());
        assertNotNull(receipt.stdoutSha256());
        assertNotNull(receipt.stderrSha256());
    }

    @Test
    void rejectsCwdOutsideProjectRoot() {
        Path java = Path.of(System.getProperty("java.home"), "bin", executable("java"));
        assertThrows(IllegalArgumentException.class, () -> new StructuredCommandRunner().run(
                new CommandSpec("x", List.of(java.toString(), "-version"), 10),
                tempDir.resolve("project"), tempDir));
    }

    private static String executable(String name) {
        return System.getProperty("os.name", "").toLowerCase().contains("win") ? name + ".exe" : name;
    }
}
