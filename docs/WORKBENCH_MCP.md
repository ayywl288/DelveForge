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

## 审批外部写入

对需要人工确认的操作使用 `REQUIRE_APPROVAL`。一个审批关联一个 Run、一个调用、该连接的配置版本及规范化参数。工作台进入暂停状态后，可以在当前对话中查看参数并批准或拒绝。批准只恢复这个调用。用户纠正、取消、连接配置变化或审阅依据变化会使原审批失效。

以下是 `mcpServers` 内的一项示例。启用前，将仓库和分支换成自己有权操作的测试目标，并从后端进程环境提供细粒度 PAT。创建分支和发布文件需要 Contents 读写权限，开 Draft PR 需要 Pull requests 读写权限。查看远端检查需要相应的 Checks 读取权限。

```json
{
    "github-test-write": {
        "enabled": false,
        "transport": "streamable-http",
        "url": "https://api.githubcopilot.com/mcp/",
        "bearerTokenEnv": "DELVEFORGE_MCP_GITHUB_WRITE_TOKEN",
        "allowedTools": ["create_branch", "push_files", "create_pull_request", "pull_request_read"],
        "toolPolicies": {
            "create_branch": "REQUIRE_APPROVAL",
            "push_files": "REQUIRE_APPROVAL",
            "create_pull_request": "REQUIRE_APPROVAL",
            "pull_request_read": "ALLOW"
        },
        "argumentConstraints": {
            "create_branch": {
                "owner": ["owner"], "repo": ["test-repo"], "from_branch": ["main"], "branch": ["test/mcp-review"]
            },
            "push_files": {"owner": ["owner"], "repo": ["test-repo"], "branch": ["test/mcp-review"]},
            "create_pull_request": {
                "owner": ["owner"], "repo": ["test-repo"], "base": ["main"], "head": ["test/mcp-review"], "draft": [true]
            },
            "pull_request_read": {
                "owner": ["owner"], "repo": ["test-repo"], "method": ["get", "get_diff", "get_files", "get_check_runs"]
            }
        },
        "approvals": {
            "create_branch": {"targetArguments": ["owner", "repo", "branch"]},
            "push_files": {"targetArguments": ["owner", "repo", "branch"]},
            "create_pull_request": {"targetArguments": ["owner", "repo", "base", "head"]}
        }
    }
}
```

`targetArguments` 选择用于识别同一外部目标的参数。若写入未返回可确认的结果，工作台保留原回执，并拦下对同一目标的同类操作。进行中的操作也保有这个限制。

在原对话的「核对外部操作结果」中查看原操作参数，用远端界面或只读工具独立核对。只有确认远端结果后才选择「确认已执行」或「确认未执行」。无法确认时保留待核对状态，同一目标继续受限，刷新后可回到原对话查看。

工作台为原调用记录核对结果和时间，保留原审批与未知回执。确认已执行只记录事实。确认未执行后，如需再次操作，请发起新请求，工作台会为新调用单独申请审批。

### 审阅特定提交

可为需要版本保护的操作配置 `approvals.<工具名>.versionGuard`。`revision`、`diff` 和 `checks` 指向已许可的只读探测，并从 `targetArguments` 取得目标。探测可以用 `server` 指明另一条只读连接，用 `targetFields` 传递该探测需要的目标字段。`headPointer`、`baselinePointer`、`checkFields` 和 `successPointer` 从其 JSON 结果中提取审阅依据及执行确认。

版本保护要求当前与审批时的 Head、基线、差异摘要及必需检查一致，每项检查必须关联审阅的 Head。GitHub 合并还要求显式的合并方式、`expectedHeadSha` 和可核验的成功字段。只在已验证实际端点能原子拒绝过期提交后，才设置 `atomicExpectedHeadVerified`。

隔离测试仓库的临时分支已通过真实验收。托管端点拒绝了过期 SHA，工作台通过只读 Actions 工具验证了检查所属 Head，并在人工审批后合并了同一提交。默认配置仍未开放合并，上方示例开放的是分支发布、Draft PR 和读取。配置合并的检查探测时，须选择实际返回 `head_sha` 的接口。验收使用 `actions_list` 的 `list_workflow_jobs`，托管端点的 `get_check_runs` 省略了该字段。

外部文档：[GitHub MCP 只读端点](https://github.com/github/github-mcp-server/blob/main/docs/remote-server.md) · [Context7 安装与工具](https://github.com/upstash/context7#installation)
