-- 已获准决策消费过的最近搜索批次，使用本 Run 助手记录的 seq。摘要和传输重试只累计请求次数。
ALTER TABLE run ADD COLUMN mcp_search_through INTEGER NOT NULL DEFAULT 0;
