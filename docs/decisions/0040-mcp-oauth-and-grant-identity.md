# ADR-0040 宿主 MCP OAuth 与授权身份

本决定扩展 [ADR-0039](0039-configurable-mcp-connections.md) 的宿主 MCP。连接仍由工作台数据目录的 `mcp.json` 定义。设置界面使用文件摘要拒绝过期表单，以同目录原子替换保存。工具允许列表、参数约束和审批策略由配置文件管理。认证方式由互斥的 OAuth 配置、宿主凭据引用或无凭据配置决定。

## 发现与浏览器回调

MCP Java SDK 2.2.0-M2 完成 MCP 初始化、认证异常与请求定制、工具发现及调用。宿主复用 SDK 的未授权初始化响应读取 Bearer challenge。按 MCP 2025-11-25 发现资源及授权服务器元数据。优先读取 challenge 指定的资源文档，再支持 well-known 路径。按 RFC 8414 及 OIDC 的路径发现并核验 issuer、资源、Authorization Code 和 `S256`。资源元数据与 MCP 同源，授权服务器由资源文档和配置共同约束。授权、注册、令牌端点与 issuer 同源。出站请求禁用重定向，OAuth 请求有 5 秒时限和 64 KiB 响应上限。本机 HTTP 依赖显式启用且授权服务器须与资源同源。 [MCP 授权](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization) · [RFC 9728](https://www.rfc-editor.org/rfc/rfc9728.html) · [RFC 8414](https://www.rfc-editor.org/rfc/rfc8414.html)

认证挑战提供的 scope 是当前请求的权限要求。显式配置继续限定授权请求，挑战需要额外权限时返回配置错误。自动选择优先使用挑战的 scope，缺少挑战 scope 时才使用受保护资源元数据公布的范围。

Spring Boot 4.2.0-RC2 管理 Spring Security 7.2.0-RC1。仅使用 OAuth2 Client 的授权请求、PKCE 和令牌参数构造。Spring AI 2.1.0-RC2 继续承担模型调用。DelveForge 管理 MCP 元数据、注册、浏览器交互、令牌传输和授权存储。资源标识贯穿授权码和刷新请求。预注册模式使用显式 issuer 和公有 Client ID，按该应用的公有注册使用 `none`。动态注册核对服务端公布的 `none`，保存与资源、issuer、注册端点和回调关联的 Client ID。CIMD 留待已有适用的公开元数据文档。 [RFC 7591](https://www.rfc-editor.org/rfc/rfc7591.html) · [RFC 7636](https://www.rfc-editor.org/rfc/rfc7636.html) · [RFC 8707](https://www.rfc-editor.org/rfc/rfc8707.html)

浏览器回调使用 Workbench 后端的固定回环端口和每个连接、issuer 独有的路径。内存中的尝试锁定配置版本、issuer、资源、注册、回调 URI、随机 state、PKCE 和五分钟有效期。回调先校验并消费绑定，再交换并保存令牌。配置变化会拒绝旧回调，多条连接可以分别授权。浏览器仅跳转到无 OAuth 参数的结果页。 [RFC 8252](https://www.rfc-editor.org/rfc/rfc8252.html) · [RFC 9207](https://www.rfc-editor.org/rfc/rfc9207.html) · [RFC 9700](https://www.rfc-editor.org/rfc/rfc9700.html)

## 存储和执行

V15 将注册引用、授权身份、授权服务器与资源绑定、令牌和有效期作为一条加密记录写入 `control.db`。复用模型凭据的 Windows 用户级 DPAPI，以及其他已有宿主系统的独立主密钥与 AES-GCM。密文范围按连接 ID 隔离。主管理进程独占令牌，工作台只返回非密钥配置、连接状态和去敏工具名。已有 Flyway 迁移继续校验。

每次交互授权创建独立的随机授权身份。有效期内授权跨重启复用，按连接串行刷新并原子保存轮换凭据。已知权限减小、远端拒绝令牌、拒绝刷新或到期且无刷新令牌时，停止使用相关授权。网络异常返回暂时不可用，后续操作可重试发现或刷新。显式中断的授权尝试和主动断开的授权停止用于新请求。

授权码交换和刷新按相同规则接收不透明访问令牌。长度合格的非空令牌必须由非空白可见 ASCII 组成，按服务方返回的值原样写入与原资源绑定的 Authorization 请求头。

MCP 会话从同一个宿主凭据源取得不可变租约。现有 Run 路由和审批均保存配置版本与授权身份派生的非秘密摘要。调用前核对当前路由，SDK 每次发送前复核租约与目的地。刷新同一授权保留摘要，另一次交互授权生成新摘要。现有事务继续一次性消费审批。SDK 的认证重试关闭，已发出而结果未知的写入仍由原调用及原审批核对。
