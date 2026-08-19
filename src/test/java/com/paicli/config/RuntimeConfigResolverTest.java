package com.paicli.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RuntimeConfigResolverTest {

    @Test
    void resolvesProjectThenUserDotEnvAndHandlesQuotedValues(@TempDir Path tempDir) throws Exception {
        Path project = tempDir.resolve("project.env");
        Path user = tempDir.resolve("user.env");
        Files.writeString(project, "# comment\nexport PAICLI_RUNTIME_TEST_VALUE=\"project-value\"\n");
        Files.writeString(user, "PAICLI_RUNTIME_TEST_VALUE=user-value\n");

        assertEquals("project-value", RuntimeConfigResolver.resolve(
                "missing.runtime.test.property", "PAICLI_RUNTIME_TEST_VALUE", project, user));

        Files.delete(project);
        assertEquals("user-value", RuntimeConfigResolver.resolve(
                "missing.runtime.test.property", "PAICLI_RUNTIME_TEST_VALUE", project, user));
    }

    @Test
    void returnsNullWhenNoConfigurationExists(@TempDir Path tempDir) {
        assertNull(RuntimeConfigResolver.resolve("missing.runtime.test.property", "MISSING_RUNTIME_TEST_ENV",
                tempDir.resolve("project.env"), tempDir.resolve("user.env")));
    }
}
