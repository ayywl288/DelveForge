-- 已准入的旧执行继续按容器、代次及 exec 核对，遗留查询能力到此失效。
UPDATE invocation SET token_hash=NULL WHERE token_hash IS NOT NULL;

CREATE TABLE preview_route (
    registration_id TEXT NOT NULL PRIMARY KEY REFERENCES invocation(id),
    project_id TEXT NOT NULL REFERENCES project(id),
    generation TEXT NOT NULL,
    host_port INTEGER NOT NULL CHECK (host_port BETWEEN 1 AND 65535),
    hostname TEXT NOT NULL UNIQUE,
    service_port INTEGER NOT NULL CHECK (service_port BETWEEN 1 AND 65535),
    revoked_by TEXT UNIQUE REFERENCES invocation(id)
);

CREATE INDEX preview_project_generation ON preview_route(project_id, generation) WHERE revoked_by IS NULL;
