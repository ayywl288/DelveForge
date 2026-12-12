CREATE TABLE mcp_config_revision (
    singleton INTEGER PRIMARY KEY CHECK(singleton=1),
    sequence INTEGER NOT NULL,
    digest TEXT NOT NULL
);
INSERT INTO mcp_config_revision VALUES(1,0,'');
CREATE TABLE mcp_connection_lifecycle (
    id TEXT PRIMARY KEY,
    fingerprint TEXT NOT NULL,
    generation INTEGER NOT NULL DEFAULT 0,
    deleting_revision TEXT
);
