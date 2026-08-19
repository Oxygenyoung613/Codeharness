CREATE TABLE IF NOT EXISTS workflow_plans (
    plan_id TEXT PRIMARY KEY,
    template_id TEXT NOT NULL,
    goal TEXT NOT NULL,
    definition_json TEXT NOT NULL,
    definition_sha256 TEXT NOT NULL,
    status TEXT NOT NULL,
    idempotency_key TEXT NOT NULL UNIQUE,
    request_sha256 TEXT NOT NULL,
    decided_by TEXT,
    decision_reason TEXT,
    submitted_run_id TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    decided_at TEXT,
    submitted_at TEXT,
    FOREIGN KEY (submitted_run_id) REFERENCES workflow_runs(id) ON DELETE SET NULL,
    CHECK (status IN ('PENDING_REVIEW','APPROVED','REVISION_REQUESTED','REJECTED','SUBMITTED'))
);

CREATE INDEX IF NOT EXISTS idx_workflow_plans_status
    ON workflow_plans(status, updated_at);
