-- 保留模型原始调用，公开视图单独显示已解析的远端工具。
ALTER TABLE record ADD COLUMN display_calls TEXT;

CREATE TABLE prompt_usage (
    run_id TEXT NOT NULL REFERENCES run(id) ON DELETE CASCADE,
    request_no INTEGER NOT NULL,
    prompt_tokens INTEGER,
    cache_hit INTEGER,
    cache_miss INTEGER
);

CREATE VIEW mcp_run_metrics AS
WITH searches AS (
    SELECT run_id, COUNT(*) AS searches,
           COUNT(*) - COUNT(DISTINCT arguments) AS repeated_searches,
           SUM(json_extract(result,'$.estimatedSchemaTokens')) AS search_schema_estimate
    FROM invocation WHERE name='search_mcp_tools' AND executor='HOST' AND state='FINISHED'
    GROUP BY run_id
), calls AS (
    SELECT run_id, COUNT(*) AS proposals,
           SUM(CASE WHEN json_extract(result,'$.operationStatus')='SUCCEEDED' THEN 1 ELSE 0 END) AS successes,
           SUM(CASE WHEN json_extract(result,'$.mcpInvalid')=1 THEN 1 ELSE 0 END) AS invalid_arguments
    FROM invocation WHERE executor='MCP' OR name='call_mcp_tool' GROUP BY run_id
)
SELECT r.id AS run_id, r.requests, COALESCE(s.searches,0) AS searches,
       COALESCE(s.repeated_searches,0) AS repeated_searches, s.search_schema_estimate,
       COALESCE(c.proposals,0) AS proposals, COALESCE(c.successes,0) AS successes,
       COALESCE(c.invalid_arguments,0) AS invalid_arguments
FROM run r LEFT JOIN searches s ON r.id=s.run_id LEFT JOIN calls c ON r.id=c.run_id;
