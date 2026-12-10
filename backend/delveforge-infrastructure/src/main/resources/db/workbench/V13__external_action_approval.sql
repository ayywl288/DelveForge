CREATE TABLE external_approval (
    invocation_id TEXT PRIMARY KEY REFERENCES invocation(id),
    run_id TEXT NOT NULL REFERENCES run(id),
    server TEXT NOT NULL,
    remote_tool TEXT NOT NULL,
    connection_revision TEXT NOT NULL,
    normalized_args TEXT NOT NULL,
    target TEXT NOT NULL,
    review TEXT,
    state TEXT NOT NULL CHECK(state IN ('PENDING','APPROVED','REJECTED','STALE','EXECUTING','SUCCEEDED','UNKNOWN')),
    requested_at TEXT NOT NULL,
    decided_at TEXT
);

CREATE UNIQUE INDEX external_approval_waiting ON external_approval(run_id) WHERE state='PENDING';
CREATE INDEX external_approval_target ON external_approval(server,remote_tool,target)
    WHERE state IN ('EXECUTING','UNKNOWN');
