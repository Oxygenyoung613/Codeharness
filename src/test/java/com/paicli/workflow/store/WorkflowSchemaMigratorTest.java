package com.paicli.workflow.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WorkflowSchemaMigratorTest {
    @TempDir
    Path tempDir;

    @Test
    void upgradesVersionTwoArtifactsWithoutLosingEvidence() throws Exception {
        Path db = tempDir.resolve("v2.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             var statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("CREATE TABLE workflow_steps (run_id TEXT, step_id TEXT, " +
                    "PRIMARY KEY (run_id, step_id))");
            statement.execute("INSERT INTO workflow_steps VALUES ('run','step')");
            statement.execute("""
                    CREATE TABLE artifacts (
                      artifact_id TEXT PRIMARY KEY,
                      run_id TEXT NOT NULL,
                      step_id TEXT NOT NULL,
                      attempt INTEGER NOT NULL,
                      kind TEXT NOT NULL,
                      schema_version INTEGER NOT NULL,
                      producer TEXT NOT NULL,
                      payload_sha256 TEXT NOT NULL,
                      payload_json TEXT NOT NULL,
                      blob_path TEXT,
                      created_at TEXT NOT NULL,
                      FOREIGN KEY (run_id, step_id) REFERENCES workflow_steps(run_id, step_id),
                      UNIQUE (run_id, step_id, attempt, kind, payload_sha256),
                      CHECK (kind IN ('SIDE_GIT_DIFF','COMMAND_RECEIPT','TEST_REPORT'))
                    )
                    """);
            statement.execute("INSERT INTO artifacts VALUES " +
                    "('old','run','step',1,'SIDE_GIT_DIFF',1,'producer','hash','{}',NULL,'2026-08-10T00:00:00Z')");
            statement.execute("PRAGMA user_version = 2");

            new WorkflowSchemaMigrator().migrate(connection);

            try (var version = statement.executeQuery("PRAGMA user_version")) {
                version.next();
                assertEquals(5, version.getInt(1));
            }
            statement.execute("INSERT INTO artifacts VALUES " +
                    "('result','run','step',1,'EXECUTION_RESULT',1,'producer','result-hash','{}',NULL," +
                    "'2026-08-10T00:00:01Z')");
            try (var count = statement.executeQuery("SELECT COUNT(*) FROM artifacts")) {
                count.next();
                assertEquals(2, count.getInt(1));
            }
        }
    }
}
