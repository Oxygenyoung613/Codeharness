package com.paicli.workflow.store;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

public final class WorkflowSchemaMigrator {
    private static final List<String> MIGRATIONS = List.of(
            "/db/workflow/V001__workflow_core.sql",
            "/db/workflow/V002__artifact_and_approval.sql",
            "/db/workflow/V003__execution_result_artifact.sql",
            "/db/workflow/V004__workflow_api_operations.sql",
            "/db/workflow/V005__workflow_plans.sql"
    );

    public void migrate(Connection connection) throws SQLException {
        int current = userVersion(connection);
        if (current > MIGRATIONS.size()) {
            throw new SQLException("Workflow database schema is newer than this CodeHarness build: " + current);
        }
        for (int index = current; index < MIGRATIONS.size(); index++) {
            apply(connection, index + 1, MIGRATIONS.get(index));
        }
    }

    private void apply(Connection connection, int version, String resource) throws SQLException {
        boolean oldAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            for (String sql : readResource(resource).split(";")) {
                String trimmed = sql.trim();
                if (!trimmed.isEmpty()) {
                    statement.execute(trimmed);
                }
            }
            statement.execute("PRAGMA user_version = " + version);
            connection.commit();
        } catch (Exception e) {
            connection.rollback();
            throw e instanceof SQLException sql ? sql : new SQLException("Workflow migration failed: " + resource, e);
        } finally {
            connection.setAutoCommit(oldAutoCommit);
        }
    }

    private int userVersion(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("PRAGMA user_version")) {
            return result.next() ? result.getInt(1) : 0;
        }
    }

    private String readResource(String resource) throws IOException {
        try (InputStream input = WorkflowSchemaMigrator.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IOException("Missing migration resource: " + resource);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

}
