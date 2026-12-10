# 工作台 MCP 连接

在 [工作台数据目录](LOCAL_SETUP.md) 根目录创建 `mcp.json`，与 `control.db` 同级。项目工作副本与 Skills 无法登记 MCP。启动工作台后，打开「用户指令与 MCP」，点击「刷新状态」查看连接启用、凭据配置、就绪状态、可用工具数量及诊断。

## GitHub Issues 与 Context7

已有 GitHub Issues 用户可以沿用 `delveforge.workbench.github-issues.enabled=true` 和宿主 `DELVEFORGE_GITHUB_MCP_TOKEN`。内置预设使用官方只读端点，公开 `issue_read` 的 `get` 和 `get_comments`。在 `mcpServers` 下显式配置同名 `github-issues` 可接管该 ID。

下例同时显示两台服务器的完整配置。GitHub 使用仅有目标仓库 Issues 读取权限的令牌，Context7 使用其控制台发放的 API key。将两个值设置到启动 DelveForge 的后端进程环境。使用 `setup-delveforge.ps1` 时，从设置了这些变量的同一终端启动，启动脚本只把凭据交给后端。配置文件只写变量名。

```json
{
    "mcpServers": {
        "github-issues": {
            "enabled": true,
            "transport": "streamable-http",
            "url": "https://api.githubcopilot.com/mcp/x/issues/readonly",
            "bearerTokenEnv": "DELVEFORGE_GITHUB_MCP_TOKEN",
            "allowedTools": ["issue_read"],
            "toolPolicies": { "issue_read": "ALLOW" },
            "argumentConstraints": { "issue_read": { "method": ["get", "get_comments"] } }
        },
        "context7": {
            "enabled": true,
            "transport": "streamable-http",
            "url": "https://mcp.context7.com/mcp",
            "bearerTokenEnv": "DELVEFORGE_MCP_CONTEXT7_API_KEY",
            "allowedTools": ["resolve-library-id", "query-docs"],
            "toolPolicies": { "resolve-library-id": "ALLOW", "query-docs": "ALLOW" }
        }
    }
}
```

可以在任意项目对话中说明目标，例如「读取我指定的 GitHub Issue 和评论，通过 Context7 核对相关库的文档，再读取工作副本的 README 对照」。工具调用和回执沿原对话时间线展示。已选服务器不可用时，工作台保留其他能力，模型会收到不可用项和原因。

## 配置其他连接

- `mcpServers` 的键是稳定 ID。使用至多 40 个小写字母、数字、连字符或下划线。传输为 `streamable-http`。
- 使用 HTTPS。仅在本机夹具使用 `allowLoopbackHttp: true` 和数字回环地址。
- 无认证时省略认证字段。Bearer 使用 `bearerTokenEnv`。其他凭据请求头可使用 `"credentialHeaders": {"X-API-Key": "DELVEFORGE_MCP_EXAMPLE_KEY"}`。
- `allowedTools` 指定 MCP 原始工具名。`toolPolicies` 分别配置执行权限。需要自主运行的读取工具显式使用 `ALLOW`，缺失策略按 `DENY` 处理。`argumentConstraints` 用有限值列表收窄必填参数。
- 修改 `mcp.json` 后刷新状态，新 Run 取得新路由。修改、禁用或移除连接会停止其旧路由的后续调用。变更启动进程的凭据值时需重启后端。
- 每次发现最多处理 8 条连接、每连接 8 页和 256 项工具。公开工具限制为每连接 16 项、每次发现 32 项。工具 schema 采用可校验的基本 JSON Schema 子集，单项上限为 8 KiB。

外部文档：[GitHub MCP 只读端点](https://github.com/github/github-mcp-server/blob/main/docs/remote-server.md) · [Context7 安装与工具](https://github.com/upstash/context7#installation)
