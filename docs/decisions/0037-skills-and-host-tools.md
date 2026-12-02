# ADR-0037 持久指令、Skill 选择与宿主工具

每次受理消息时，SQLite 在一个事务内保存输入、规范选择和首次关联的 Run。幂等键为会话与 `requestId`。相等性包含原接口规范化后的文本、可空请求额度和去重排序后的 `selectedSkillIds`。名称、作用域标签和文件内容独立保存。重试先查已受理输入，命中后直接返回原关联，`newlyStarted` 为 false。

## 提交与公开投影

浏览器在第一次 POST 前按会话保存完整请求、草稿标识和修订号。改动文字、额度或选择都会推进修订。确认只清除匹配请求的待交付记录，清草稿还要同时匹配提交所有者、草稿标识和版本。断线重连只观察已受理的 `requestId` 和 `messageId`。

V11 的 `input.selected_skills` 保存面向用户的 JSON 数组，每项含 `id`、`name` 和 `scope`。投影可通过可靠的输入序号读取同一列。正文保存在私有 `skill_material` 中。新 ACK 保留 `sequence`、`runId`、`newlyStarted` 并返回 `requestId` 和 `messageId`。V10 已消费且无来源证据的旧输入可返回空的公开 ID，重试仍复用原输入。提交路径调用同步工作流维护的 `PublicTimeline.ackIdentityColumn()`，将其返回值随第一次受理保存。旧的 pending 输入在首次消费时也会取得这个回执值。正常消费和取消归档的事务共用 `consumeInput` 及 `PublicTimeline.markConsumed(inputSeq, recordSeq)`。V12 提供唯一的 `input.record_seq` 外键以关联正式用户记录，公开身份与前端消息合并归同步路径维护。历史查询和工具关联继续使用 `record.seq`。

## 模型上下文

Run 冻结两份指令、可见 Skill 目录和有序工具 schema。每次构造实际决策提示时组装一份指令和目录，并使用所选模型的计数器估算完整消息和工具开销。令 B 为该模型允许的输入窗口减去预留输出后所得的预算。持久指令两份原文件合计至多 32 KiB。目录含路径与包装，预算为 B 的 2%，上限 4000 tokens。单次显式选择的自动正文预算为 B 的 10%，上限 16000 tokens。这些值是本项目的起点。整批超限时返回每个已选 ID 和 Read 路径。

每条受理输入的衍生资料与用户原文分别保存。压缩只逐字保护用户原文。每个 Run 持久化其显式选择以及成功读取过的目录项引用，引用数量受目录界限约束。正文离开保留视图后，模型会看到重读提示和路径。普通文件读取反映读取时的工作副本状态。

### 宿主读取的待验证边界

`WorkbenchSkills.read` 先按路径检查目录，再打开文件，读完后再次检查。若另一个进程在此期间替换父目录，这些检查无法证明所读字节属于已登记工作副本。OpenJDK 21 的 Windows 默认文件系统提供普通 `DirectoryStream`，无法依赖 `SecureDirectoryStream` 完成相对目录句柄读取。[OpenJDK Windows 目录实现](https://github.com/openjdk/jdk21u/blob/master/src/java.base/windows/classes/sun/nio/fs/WindowsDirectoryStream.java) · [Java 21 SecureDirectoryStream](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/SecureDirectoryStream.html)

此项仍是 Windows 发布门槛。补救范围应限于宿主读取指令和 Skill 的文件边界。可信根和最终文件都用句柄固定，检查已打开文件的类型、重解析属性和规范化最终位置，只从通过检查的同一句柄读取。目录枚举也应绑定到已核验的目录。无法确认归属时拒绝操作。在 Windows 上须验证普通文件、目录改名和查询失败三种情况，确认允许正常读取且失败时没有内容进入模型或公开目录。[Windows 文件句柄](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createfilew) · [按句柄查询最终路径](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-getfinalpathnamebyhandlew)

## GitHub Issues

宿主使用与 Spring AI 2.1.0-RC2 兼容的 MCP Java SDK 2.2.0-M2 和 JDK Streamable HTTP。受支持的服务器固定为 GitHub Issues 只读入口。宿主在发现和执行时分别限制 `issue_read` 的动作与参数，并仅向模型公布适配后的 schema。Bearer 由宿主构造请求时取得，连接状态只含布尔字段。模型使用原有循环，已准入的远端请求与容器进程独立核对。宿主在同一事务中保存成功回执和分页输出。重启发现已准入且缺少结果的调用时，配对一条结果未知的失败回执。用户纠正、停止和恢复继续服从同一执行准入次序。[GitHub 官方远端服务](https://github.com/github/github-mcp-server/blob/main/docs/remote-server.md)
