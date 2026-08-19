CREATE TABLE IF NOT EXISTS workflow_api_operations (
    operation_id TEXT PRIMARY KEY,
    operation_type TEXT NOT NULL,
    run_id TEXT NOT NULL,
    idempotency_key TEXT NOT NULL UNIQUE,
    request_sha256 TEXT NOT NULL,
    status TEXT NOT NULL,
    error_code TEXT,
    error_message TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    started_at TEXT,
    finished_at TEXT,
    FOREIGN KEY (run_id) REFERENCES workflow_runs(id) ON DELETE CASCADE,
    CHECK (operation_type IN ('SUBMIT')),
    CHECK (status IN ('PENDING','RUNNING','COMPLETED','FAILED'))
);

CREATE INDEX IF NOT EXISTS idx_workflow_api_operations_run
    ON workflow_api_operations(run_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_workflow_api_operations_status
    ON workflow_api_operations(status, updated_at);
