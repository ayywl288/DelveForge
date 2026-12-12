-- 必须等宿主成功读取 mcp.json 才能对账旧授权。
ALTER TABLE mcp_connection_lifecycle ADD COLUMN oauth_owner TEXT;
ALTER TABLE mcp_connection_lifecycle ADD COLUMN refresh_pending INTEGER NOT NULL DEFAULT 0
    CHECK(refresh_pending IN (0,1));
