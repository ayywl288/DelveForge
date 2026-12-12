-- 仅按需披露的 Run 在助手批次上冻结本次实际可调用的定义与路由。旧 Run 沿用入队快照。
ALTER TABLE record ADD COLUMN mcp_routes TEXT;
