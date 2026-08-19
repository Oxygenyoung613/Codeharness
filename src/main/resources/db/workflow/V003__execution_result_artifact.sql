CREATE TABLE artifacts_v3 (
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
    FOREIGN KEY (run_id, step_id) REFERENCES workflow_steps(run_id, step_id) ON DELETE CASCADE,
    UNIQUE (run_id, step_id, attempt, kind, payload_sha256),
    CHECK (kind IN ('SIDE_GIT_DIFF','COMMAND_RECEIPT','TEST_REPORT','EXECUTION_RESULT'))
);

INSERT INTO artifacts_v3
    (artifact_id, run_id, step_id, attempt, kind, schema_version, producer,
     payload_sha256, payload_json, blob_path, created_at)
SELECT artifact_id, run_id, step_id, attempt, kind, schema_version, producer,
       payload_sha256, payload_json, blob_path, created_at
FROM artifacts;

DROP TABLE artifacts;

ALTER TABLE artifacts_v3 RENAME TO artifacts;
