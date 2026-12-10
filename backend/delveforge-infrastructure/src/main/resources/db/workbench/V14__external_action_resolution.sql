CREATE TABLE external_action_resolution (
    invocation_id TEXT PRIMARY KEY REFERENCES external_approval(invocation_id),
    outcome TEXT NOT NULL CHECK(outcome IN ('EXECUTED','NOT_EXECUTED')),
    resolved_at TEXT NOT NULL
);
