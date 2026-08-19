CREATE TABLE IF NOT EXISTS artifacts (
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
    CHECK (kind IN ('SIDE_GIT_DIFF','COMMAND_RECEIPT','TEST_REPORT'))
);

CREATE TABLE IF NOT EXISTS approval_requests (
    approval_id TEXT PRIMARY KEY,
    run_id TEXT NOT NULL,
    step_id TEXT NOT NULL,
    attempt INTEGER NOT NULL,
    gate_fingerprint TEXT NOT NULL,
    status TEXT NOT NULL,
    summary_json TEXT NOT NULL,
    decided_by TEXT,
    decision_reason TEXT,
    created_at TEXT NOT NULL,
    decided_at TEXT,
    FOREIGN KEY (run_id, step_id) REFERENCES workflow_steps(run_id, step_id) ON DELETE CASCADE,
    UNIQUE (run_id, step_id, attempt, gate_fingerprint),
    CHECK (status IN ('PENDING','APPROVED','REJECTED','REVISION_REQUESTED','CANCELED'))
);

CREATE TABLE IF NOT EXISTS workspace_leases (
    project_key TEXT PRIMARY KEY,
    run_id TEXT NOT NULL,
    step_id TEXT NOT NULL,
    owner_id TEXT NOT NULL,
    lease_until TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
