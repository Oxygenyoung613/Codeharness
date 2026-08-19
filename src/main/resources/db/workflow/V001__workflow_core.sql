CREATE TABLE IF NOT EXISTS workflow_runs (
    id TEXT PRIMARY KEY,
    goal TEXT NOT NULL,
    project_root TEXT NOT NULL,
    definition_json TEXT NOT NULL,
    status TEXT NOT NULL,
    version INTEGER NOT NULL DEFAULT 0,
    failure_reason TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    finished_at TEXT,
    CHECK (status IN ('CREATED','RUNNING','WAITING_APPROVAL','SUCCEEDED','FAILED','CANCELED'))
);

CREATE TABLE IF NOT EXISTS workflow_steps (
    run_id TEXT NOT NULL,
    step_id TEXT NOT NULL,
    ordinal INTEGER NOT NULL,
    name TEXT NOT NULL,
    kind TEXT NOT NULL,
    spec_json TEXT NOT NULL,
    status TEXT NOT NULL,
    attempt INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL,
    version INTEGER NOT NULL DEFAULT 0,
    next_retry_at TEXT,
    lease_owner TEXT,
    lease_until TEXT,
    last_gate_decision TEXT,
    last_gate_fingerprint TEXT,
    last_error TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    finished_at TEXT,
    PRIMARY KEY (run_id, step_id),
    FOREIGN KEY (run_id) REFERENCES workflow_runs(id) ON DELETE CASCADE,
    CHECK (attempt >= 0),
    CHECK (max_attempts >= 1),
    CHECK (status IN ('PENDING','READY','PREPARING','RUNNING','VERIFYING','RETRY_WAIT','WAITING_APPROVAL','RECOVERING','SUCCEEDED','FAILED','CANCELED'))
);

CREATE TABLE IF NOT EXISTS step_dependencies (
    run_id TEXT NOT NULL,
    step_id TEXT NOT NULL,
    depends_on TEXT NOT NULL,
    PRIMARY KEY (run_id, step_id, depends_on),
    FOREIGN KEY (run_id, step_id) REFERENCES workflow_steps(run_id, step_id) ON DELETE CASCADE,
    FOREIGN KEY (run_id, depends_on) REFERENCES workflow_steps(run_id, step_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS step_attempts (
    run_id TEXT NOT NULL,
    step_id TEXT NOT NULL,
    attempt INTEGER NOT NULL,
    pre_snapshot_commit TEXT,
    post_snapshot_commit TEXT,
    executor_result_json TEXT,
    error TEXT,
    started_at TEXT NOT NULL,
    execution_finished_at TEXT,
    verification_finished_at TEXT,
    PRIMARY KEY (run_id, step_id, attempt),
    FOREIGN KEY (run_id, step_id) REFERENCES workflow_steps(run_id, step_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS step_transition_events (
    event_id INTEGER PRIMARY KEY AUTOINCREMENT,
    idempotency_key TEXT NOT NULL UNIQUE,
    run_id TEXT NOT NULL,
    step_id TEXT NOT NULL,
    attempt INTEGER NOT NULL,
    from_status TEXT,
    to_status TEXT NOT NULL,
    reason_code TEXT NOT NULL,
    actor_kind TEXT NOT NULL,
    actor_id TEXT,
    payload_json TEXT NOT NULL DEFAULT '{}',
    created_at TEXT NOT NULL,
    FOREIGN KEY (run_id, step_id) REFERENCES workflow_steps(run_id, step_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_steps_runnable ON workflow_steps(status, next_retry_at, lease_until);
CREATE INDEX IF NOT EXISTS idx_events_step ON step_transition_events(run_id, step_id, event_id);
