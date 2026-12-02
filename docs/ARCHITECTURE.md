# 架构

Vue 工作台从 `frontend/src/main.ts` 挂载 `ProjectWorkbench`，通过同源 `/api/workbench` 访问宿主上的 `WorkbenchApplication`。控制端只监听回环地址，并校验 Host 和浏览器来源。项目预览使用独立来源。

每页使用 SSE 订阅当前对话的公开快照和已提交的增量，命令与分页输出继续使用 HTTP。[工作台状态订阅](decisions/0038-workbench-state-stream.md)

| Maven 模块 | 职责 |
| --- | --- |
| `delveforge-application` | 定义 Run 状态、前台占用规则和能力端口，编排项目、对话、准入、恢复与上下文 |
| `delveforge-infrastructure` | 实现 SQLite、工作副本导入、Docker 执行、预览网关、模型目录、凭据和 Spring AI 适配器 |
| `delveforge-app` | Spring Boot 启动、配置、依赖装配、REST 和本机来源检查 |

Application 独立构建。Infrastructure 依赖 Application，实现模型、存储、工作副本和执行环境端口。App 组装两者。模块边界见 [ADR-0034](decisions/0034-application-domain-module.md)。

宿主通过有界的 SQLite 短事务串行化关键决定，提供方请求、Git 导入和容器执行都在事务外发生。每个控制数据库使用单实例锁。Flyway 只加载 `classpath:db/workbench`，已发布的工作台迁移保持可校验。项目数据和对话在设定的数据目录中。独立的旧流程数据库不参与启动。

Windows 的原始项目目录只供导入读取。Read、Edit、Write、Bash 在项目专属开发容器中使用工作副本。Lookup 在 Java 宿主中按已准入调用查询本对话的公开记录和捕获输出。Preview 由 Java 核对当前项目和预览代次，在 SQLite 持久化路由意图，并向网关发布完整快照。Docker 管道、模型凭据和控制数据库均由宿主管理。[工具准入与历史查询](decisions/0035-host-lookup-and-maven-egress.md)

Windows 浏览器从固定回环端口直达项目 Go 网关，由网关转发到开发容器的已登记 HTTP 端口。新环境只有开发容器、egress 和预览网关。开发容器仅接项目隔离内网。egress 通过 Squid、nftables 和可信 DNS 管理外部下载。网关另接外侧网桥，仅在外侧地址接收入站请求，按预留的 Dev 私网 IPv4 直连服务。[预览路由和代次](decisions/0036-native-preview.md) · [安装与环境格式](LOCAL_SETUP.md)

每个 Run 以独立配置调用 Spring AI `ChatModel`。工具的 JSON Schema 由应用定义，提议的准入和执行归 `ConversationAgent`。有序消息部件及厂商签名保存在宿主，工作台 HTTP 和原生 Lookup 只返回公开投影。控制数据使用 Jackson 2 保持已有 SQLite 编码兼容，HTTP 与 Spring AI 使用 Jackson 3。[模型配置与重放](decisions/0030-workbench-model-configuration-and-replay.md) · [旧流程退役](decisions/0031-retire-workflow-runtime.md)
