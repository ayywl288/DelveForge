# 工作台 MCP 连接

从「设置 → MCP 服务」管理连接，查看状态及可供 Agent 使用的工具数量。工作台将配置原子保存到数据目录中的 `mcp.json`，保存时核对 SQLite 记录的配置版本。 [数据目录设置](LOCAL_SETUP.md)


## 通过浏览器授权

点击「添加服务」，输入 Streamable HTTP URL，再点「连接」。服务需要授权时，工作台先读取资源公布的授权服务器。唯一同源地址直接继续，跨源或多个地址需要核对完整地址并选择。确认后才会访问选定的授权服务器并按其声明选择公有客户端身份。关闭页面、拒绝或超时不会写入新连接。授权在当前标签页进行。失败时可查看错误信息，点「返回 MCP 服务设置」返回。授权保存后，工作台自动回到 MCP 服务设置，恢复项目、对话和未发送的草稿，继续发现工具，连接可用时显示「已就绪」。新连接自动启用符合 schema 和数量限制的工具。

新连接默认「自动选择」。服务支持且部署方已配置匹配的公开客户端元数据文档时，工作台优先使用该文档。否则，如果服务支持公有客户端动态注册，工作台会尝试注册。两种方式都不可用时，请按服务方说明手动配置预注册应用。已有连接保留原来的注册方式。

如果注册成功后关闭授权页，5 分钟内在同一工作台进程重试可复用已验证的注册。连接配置版本、资源、授权服务器、注册端点和回调地址必须一致。每次重试都生成新的 state 和 PKCE 验证码。若页面报错，可用诊断 ID 在后端日志中查找失败阶段和原因，无需保留结果页。

Agent 实际提议调用时，未有显式策略的工具会请求审批。可以拒绝、仅批准此次，或允许当前对话的本次工作台会话使用该连接已冻结的可审批工具。会话许可最长 30 分钟，获准工具可直接向外部服务写入，可在输入框上方展开本会话已允许的 MCP 服务并撤销许可。重启仅复用 OAuth 授权。

[Context7 OAuth](https://context7.com/docs/howto/oauth) 使用 `https://mcp.context7.com/mcp/oauth`。多个候选都可能支持动态注册，请按账户和服务方说明选择。[GitHub MCP](https://github.com/github/github-mcp-server/blob/main/docs/host-integration.md) 不支持动态注册。OAuth 需要预注册应用和对应回调，工作台仅支持公有客户端。PAT 可作为单独的宿主凭据，不能据此判断 OAuth 已通过。

### 高级设置

URL 表单的「高级设置 → 手动配置连接」可选择预注册公有客户端、宿主凭据或无认证。以下是用于手工维护的旧式配置示例。已有工具允许列表和显式策略继续生效。

```json
{
    "mcpServers": {
        "linear-read": {
            "enabled": true,
            "transport": "streamable-http",
            "url": "https://mcp.linear.app/mcp/readonly",
            "oauth": {
                "registration": "DYNAMIC",
                "issuer": "https://mcp.linear.app",
                "scopes": ["read"]
            }
        },
        "gitlab-read": {
            "enabled": true,
            "transport": "streamable-http",
            "url": "https://gitlab.com/api/v4/mcp",
            "oauth": {
                "registration": "PRE_REGISTERED",
                "issuer": "https://gitlab.com",
                "scopes": ["mcp"],
                "redirectHost": "127.0.0.1"
            }
        }
    }
}
```

- **公开客户端元数据文档（可选）** 由部署方在 HTTPS 非根路径发布，并将相同的公开 JSON 内容放入后端环境变量 `DELVEFORGE_MCP_CLIENT_METADATA`。其中 `client_id` 为文档本身的 URL，`client_name` 为应用名称，`token_endpoint_auth_method` 为 `none`，`redirect_uris` 必须包含完整回调地址。不要放入密钥。工作台不会代为发布文档。需要固定回调时，请固定连接 ID、issuer、回调主机及后端端口。
- **动态注册**由服务端分配公有 Client ID。服务端需要公布动态注册端点及 `none` 客户端认证。授权角色与客户端注册分别保存，兼容的注册在后续授权时复用。Linear 示例需要能够读取测试 Issue 的工作空间账号，在同意页选择相应工作空间及团队。 [Linear MCP 文档](https://linear.app/docs/mcp)
- **预注册公有客户端**先确定连接 ID、issuer 和回调主机。工作台编辑表单据此显示回调 URI。将其完整注册到服务端，复制 Application ID 到 Client ID。GitLab.com 使用支持 MCP 的测试项目，按需由顶级组 Owner 开启访问。可从个人资料的 **Access → Applications** 创建应用，清除 **Confidential**，选择 `mcp` scope。自托管与 Dedicated 实例需由实例启用 MCP，并支持预注册公有客户端。授权后可从已发现目录挑选 `get_project` 等可用读取工具。 [GitLab MCP 预注册](https://docs.gitlab.com/user/model_context_protocol/mcp_server/#reuse-a-single-oauth-application) · [OAuth 应用登记](https://docs.gitlab.com/integration/oauth_provider/#create-a-user-owned-application) · [GitLab 读取工具](https://docs.gitlab.com/user/model_context_protocol/mcp_server_tools_core/#get_project)

默认后端端口 8080 时，上例 GitLab 的回调 URI 为 `http://127.0.0.1:8080/api/workbench/mcp/oauth/callback/gitlab-read/e7be96a51bd0192a72840d2e5909f72b`。使用自定义后端端口或服务要求 `localhost` 时，点击「配置 Client ID」中的「复制回调 URI」。回调路径绑定连接 ID 和 issuer，同一预注册应用的回调必须与请求逐字一致。GitLab 公有应用需取消勾选 Confidential，选择 mcp scope。把分配的 Application ID 填入工作台并保存后，连接才可授权。

「重新授权」成功后产生新的授权身份，旧 Run 和旧审批随之失效。「更多 → 断开授权」撤销 DelveForge 对此授权的本地使用并清除本机令牌，保留可复用的 DCR 注册。服务端的应用授权可在服务端账户设置中另行撤销。正常重启复用当前 Windows 用户已保存的授权。使用到期或临近到期的令牌时按需刷新，刷新不改变授权身份。令牌失效或无法继续刷新时按状态提示重新授权。

「更多 → 删除连接」在确认后移除所选的用户连接和它的本地授权，适用于配置无效、未授权、已禁用和已授权的连接。若该连接有在途或待核对的外部写入，先核对相应 Run。服务端授权可在服务端账户设置中另行撤销，原 Run 和配对回执仍可查阅。[版本仲裁与故障恢复](decisions/0042-mcp-connection-lifecycle.md)

切换到「宿主令牌或 API Key」需要配置宿主凭据引用。Bearer 可用 `"bearerTokenEnv": "DELVEFORGE_MCP_EXAMPLE_TOKEN"`，自定义请求头可用 `"credentialHeaders": {"X-API-Key": "DELVEFORGE_MCP_EXAMPLE_KEY"}`。继续使用 GitHub Issues 内置 PAT 预设时，沿用下文步骤。

支持范围为公开的 Protected Resource Metadata、OAuth 或 OIDC 授权服务器元数据、Authorization Code 与 PKCE `S256`，配合本地 HTTP 回环回调。资源元数据与 MCP 端点同源，跨来源授权服务器需在快连时确认或在手动配置中指定 `issuer`，并由资源元数据确认，授权、注册和令牌端点与 issuer 同源且使用无查询参数的 URL。需要机密客户端、云端回调或专有协议的服务需要额外适配。CIMD 留待存在适用的公开客户端元数据文档时接入。 [MCP 授权规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization)

## GitHub Issues 与 Context7

已有 GitHub Issues 用户可以沿用 `delveforge.workbench.github-issues.enabled=true` 和宿主 `DELVEFORGE_GITHUB_MCP_TOKEN`。内置预设使用官方只读端点，公开 `issue_read` 的 `get` 和 `get_comments`。在 `mcpServers` 下显式配置同名 `github-issues` 可接管该 ID。删除同名项后，内置预设随宿主开关重新生效。开关关闭时设置页隐藏内置预设，开启时显示预设且菜单无删除入口。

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
- 手工编辑 `mcp.json` 时先停止后端，保存后再启动。修改、禁用或移除连接会停止其旧路由的后续调用。文件编辑器与工作台同时保存超出支持范围。变更启动进程的凭据值时需重启后端。
- 每次发现最多处理 8 条连接、每连接 8 页和 256 项工具。「发现」统计服务返回的可显示名称，「可用」统计通过策略和参数校验的工具。工具 schema 采用可校验的基本 JSON Schema 子集，单项上限为 8 KiB。
- 新任务有可用 MCP 服务且预算允许时，模型始终使用两个固定入口。小目录可直接按已附定义调用 `call_mcp_tool`。大目录先通过 `search_mcp_tools` 按名称或说明关键词查找，可附连接 ID。搜索结果包含完整参数定义，下一次决策起在同一任务中可复用。每次执行仍需通过宿主的校验与审批。
- MCP 披露基准为可用输入的六分之一，最多 12,000 tokens。初始定义或摘要后恢复的定义使用基准的一半以内，最多 3,000 tokens。单次搜索最多 6,000 tokens。每批最多 8 项、32 KiB，放不下的定义整项略过。模型历史仍受任务的整体上下文预算限制。目录超时、不可用、已变化、定义过大和零命中分开报告。连接变化后需开新任务重新发现。详见 [ADR-0046](decisions/0046-stable-mcp-tools.md)。

## 审批外部写入

对需要人工确认的操作使用 `REQUIRE_APPROVAL`。一个审批关联一个 Run、一个调用、该连接的配置版本、OAuth 授权身份（如有）及规范化参数。工作台进入暂停状态后，可以在当前对话中查看参数并批准或拒绝。批准只恢复这个调用。用户纠正、取消、连接配置变化或审阅依据变化会使原审批失效。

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

JSON Schema 默认使用 2020-12。宿主保留字符串 `format` 注解并精确校验数值型 `exclusiveMinimum`。Spring AI 2.1.0-RC2 的 Gemini 类型化 `parameters` 在回环请求中会省略 `exclusiveMinimum`。宿主仍按冻结定义拒绝不符合排他下限的工具调用。
