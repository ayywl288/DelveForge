# ADR-0037 持久指令、Skill 选择与宿主工具

每次受理消息时，SQLite 在一个事务内保存输入、规范选择和首次关联的 Run。幂等键为会话与 `requestId`。相等性包含原接口规范化后的文本、可空请求额度和去重排序后的 `selectedSkillIds`。名称、作用域标签和文件内容独立保存。重试先查已受理输入，命中后直接返回原关联，`newlyStarted` 为 false。

## 提交与公开投影

浏览器在第一次 POST 前按会话保存完整请求、草稿标识和修订号。改动文字、额度或选择都会推进修订。确认只清除匹配请求的待交付记录，清草稿还要同时匹配提交所有者、草稿标识和版本。断线重连只观察已受理的 `requestId` 和 `messageId`。同一会话和请求的成功 ACK 或流投影可以消除其传输错误，明确的 HTTP 冲突及其他请求的提示各自保留。

V11 的 `input.selected_skills` 保存面向用户的 JSON 数组，每项含 `id`、`name` 和 `scope`。投影可通过可靠的输入序号读取同一列。正文保存在私有 `skill_material` 中。新 ACK 保留 `sequence`、`runId`、`newlyStarted` 并返回 `requestId` 和 `messageId`。V10 已消费且无来源证据的旧输入可返回空的公开 ID，重试仍复用原输入。提交路径调用同步工作流维护的 `PublicTimeline.ackIdentityColumn()`，将其返回值随第一次受理保存。旧的 pending 输入在首次消费时也会取得这个回执值。正常消费和取消归档的事务共用 `consumeInput` 及 `PublicTimeline.markConsumed(inputSeq, recordSeq)`。V12 提供唯一的 `input.record_seq` 外键以关联正式用户记录，公开身份与前端消息合并归同步路径维护。历史查询和工具关联继续使用 `record.seq`。

## 模型上下文

Run 冻结两份指令、可见 Skill 目录和有序工具 schema。每次构造实际决策提示时组装一份指令和目录，并使用所选模型的计数器估算完整消息和工具开销。令 B 为该模型允许的输入窗口减去预留输出后所得的预算。持久指令两份原文件合计至多 32 KiB。目录含路径与包装，预算为 B 的 2%，上限 4000 tokens。单次显式选择的自动正文预算为 B 的 10%，上限 16000 tokens。这些值是本项目的起点。整批超限时返回每个已选 ID 和 Read 路径。

每条受理输入的衍生资料与用户原文分别保存。压缩只逐字保护用户原文。每个 Run 持久化其显式选择以及成功读取过的目录项引用，引用数量受目录界限约束。正文离开保留视图后，模型会看到重读提示和路径。普通文件读取反映读取时的工作副本状态。

### 宿主读取边界

启动时由宿主确定工作台根的真实路径。用户资料限定在 `user`，项目资料限定在与登记路径一致的 `projects/<id>`。目录项和运行中的文件内容可变。每次宿主读取都重新核验所打开的对象。目录枚举、文件类型和大小查询、有界的字节读取均使用对应的已打开句柄。普通文件须只有一个硬链接。无法确认属性、共享访问或归属时，该次操作失败。真正缺少可选文件仍按空输入处理。已受理的精确重试使用 SQLite 快照。

Windows 本地卷使用项目已有的 JNA。每一级从已核验的父目录句柄用 `NtCreateFile` 打开一个名称。每一级拒绝重解析点，并以只读共享方式保留父级句柄到操作结束。最终目录通过 `GetFileInformationByHandleEx` 枚举，普通文件通过 `ReadFile` 读取。Windows NTFS 的普通双作用域资料与真实 UI 仍须实机验收。[Windows 相对句柄打开](https://learn.microsoft.com/en-us/windows/win32/api/winternl/nf-winternl-ntcreatefile) · [按句柄枚举目录](https://learn.microsoft.com/en-us/windows/win32/api/winbase/ns-winbase-file_full_dir_info)

Linux x86-64 和 AArch64 通过 `openat2` 从工作台根解析限定的相对路径，禁止跟随链接或跨挂载，再以 `statx(AT_EMPTY_PATH)` 查询同一描述符。目录通过 `getdents64` 枚举。此路径要求内核与 libc 提供这些接口。其他平台或缺少能力时拒绝宿主读取。普通文件可在两次独立读取之间发生编辑。[Linux openat2](https://man7.org/linux/man-pages/man2/openat2.2.html) · [Linux statx](https://man7.org/linux/man-pages/man2/statx.2.html)

## GitHub Issues

宿主使用与 Spring AI 2.1.0-RC2 兼容的 MCP Java SDK 2.2.0-M2 和 JDK Streamable HTTP。受支持的服务器固定为 GitHub Issues 只读入口。宿主在发现和执行时分别限制 `issue_read` 的动作与参数，并仅向模型公布适配后的 schema。Bearer 由宿主构造请求时取得，连接状态只含布尔字段。模型使用原有循环，已准入的远端请求与容器进程独立核对。宿主在同一事务中保存成功回执和分页输出。重启发现已准入且缺少结果的调用时，配对一条结果未知的失败回执。用户纠正、停止和恢复继续服从同一执行准入次序。[GitHub 官方远端服务](https://github.com/github/github-mcp-server/blob/main/docs/remote-server.md)
