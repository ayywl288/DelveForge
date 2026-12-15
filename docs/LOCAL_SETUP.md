# Windows 本地安装与启动

## 准备

使用 Windows PowerShell 5.1 或 PowerShell 7。安装 Git、JDK 21、Node.js（`^20.19.0 || >=22.12.0`）、pnpm 12.9.1，以及启用 Linux 容器的 Docker Desktop。仓库自带 Maven Wrapper，数据库为 SQLite。环境使用 Docker Desktop 的本机命名管道、隔离桥接网络和回环端口发布。本次验证使用 Docker Engine 29.4.0、API 1.54。

在仓库根目录运行以下命令，启动器会显示并打开本机工作台。

```powershell
.\setup-delveforge.ps1
```

脚本检查端口、运行环境和依赖，准备受信镜像目录，启动后端与前端，并等到实际服务可访问。工作台可以在尚未配置模型时启动。在对话输入框下方打开模型菜单，选择「管理模型提供方」，保存密钥并验证模型。启动器也支持提供方环境变量，只将这些值传给后端服务。前端优先使用 5173，后端优先使用 8080。默认端口被占用或系统禁止绑定时，启动器向系统申请空闲端口，以终端显示的地址为准。加 `-NoBrowser` 可只显示地址。

同一数据目录再次启动时会核对已登记的进程和实际监听端口，复用健康的工作台。若只剩一个进程，先关闭原工作台剩余进程。启动期间端口被其他进程抢占时，请按终端提示重试，启动器不会停止其他进程。

## 数据位置

默认使用 `data\workbench\`。其中 `control.db` 保存项目、对话、消息、Run、调用与已采集输出，旧项目继续使用登记在 `projects\<项目 ID>\` 下的工作副本。新项目默认位于应用目录同级的 `DelveForge-workspaces`，可用 `delveforge.workbench.workspace` 指定默认工作区的本机绝对路径。选择工作区不会改变控制数据库和运行数据的位置。宿主在对应环境代次的目录中写入路由快照，只有本项目的网关以只读方式挂载它。首次执行工具时才创建项目环境。每个项目有独立的持久卷。

可用 `-BackendPort` 和 `-FrontendPort` 分别固定端口。指定端口不可用时会报错。若 OAuth 服务要求预注册精确的回调地址，请固定后端端口，并核对 MCP 设置中显示的回调地址。对同一数据目录只启动一个控制端。

```powershell
.\setup-delveforge.ps1 -DataDirectory 'D:\DelveForgeData' -BackendPort 8088 -FrontendPort 5180
```

## 停止、恢复和更新环境

在前后端各自终端按 Ctrl+C 可关闭工作台。重新执行同一条启动命令，保留原开发容器、Windows 工作副本和对话。控制端启动后会核对中断的前台调用。已登记的预览依赖网关和实际服务继续运行。

普通启动只准备本机镜像目录。一个项目在第一次调用工具时独立创建开发容器和网络。打开「工作副本」中的环境操作，可以重启或重建此项目。重启会结束该项目的后台服务，保留系统软件。重建验证新容器后再停用原容器，工作副本及私有卷继续使用。已准入的容器命令必须先核对原执行，才能重建。若唯一待核对操作是已登记的 Preview，可通过显式重建结束旧代次，详见[本机预览](WORKBENCH.md#本机预览)。

### 旧环境与现有数据

控制数据库可继续读取既有项目、对话和工具证据。运行时只接纳当前三容器格式的项目登记。旧格式项目如需继续开发，可将其 Windows 工作副本导入为新项目，获得独立环境和私有卷。原项目下的历史仍可查看。本版本不执行旧资源迁移或回收。

<a id="4-自定义配置"></a>

开发镜像预装 Git、curl、ripgrep（`rg`）和 unzip。可直接搜索工作副本、解压归档。其他项目工具仍可按需安装。

## 全局工具镜像

当前支持 Ubuntu Noble 基础镜像自带签名软件源中的 APT 命令包。宿主从干净基础镜像下载指定版本并核对归档 SHA-256、发行版及可执行文件。只有受信下载容器可写构建目录。宿主离线构建后，再在无网络、无项目挂载的容器内验证命令。预览期间关闭面板或取消，不会变更全局镜像。用户安装的未知命令及无法验证来源的包在私有环境继续使用。

`tool-images.json` 保存成功发布的不可变镜像 ID、基础镜像、归档版本及哈希。每个项目最多保留一份当前推广预览，下一次预览会回收旧预览的归档。基础镜像系列变化后，从新的受信基础镜像重新推广。恢复旧项目容器前不得删除其镜像、容器或私有卷。

## 模型和执行设置

从对话输入框的模型菜单打开「管理模型提供方」。选择供应商和对应账户区域，保存 API Key。百炼工作空间端点还需填写工作空间 ID。选择「验证连接与工具调用」会向该模型发送一次测试工具请求及其回执，两轮用量按提供方规则计费。验证后回到对话选择模型和思考强度。凭据无效或模型不支持该设置时，界面会显示原因。

Windows 保存的凭据由当前系统账户的 DPAPI 加密。仅使用环境变量时，支持 `OPENAI_API_KEY`、`ANTHROPIC_API_KEY`、`GEMINI_API_KEY`（亦支持 `GOOGLE_API_KEY`）、`DEEPSEEK_API_KEY`、`ZAI_API_KEY`、`DASHSCOPE_API_KEY`、`MOONSHOT_API_KEY`、`OPENROUTER_API_KEY`。非 Windows 的控制端如需保存密钥，单独提供由 32 个随机字节 Base64 编码的 `DELVEFORGE_CREDENTIAL_MASTER_KEY`。目录标为「待实测」的模型还需以实际账户验证。

`delveforge.workbench.model.context-window-tokens`、`response-tokens`、`compaction-threshold` 分别控制宿主窗口上限、输出预留和压缩阈值。实际 Run 取所选模型的容量与宿主上限，入队后冻结。暂停后继续同一 Run 会使用原配置。更换模型需先结束该 Run。如有未核对的工具调用，请先核对回执。

启动器参数控制 Windows 数据目录、后端端口和环境的停启方式。`delveforge.workbench.requests-per-run` 指定整项任务的默认请求总上限，默认 96。若只设置旧键 `requests-per-continuation`，其值作为总上限。每个前台命令的超时由 `delveforge.workbench.command-seconds` 配置，默认 300 秒。可在侧栏的「模型与用量」查看已解析的模型配置。

开发环境中的 shell 和 JVM 都使用各项目的持久化 HOME。Maven 从这里读取 `.m2/settings.xml`。默认本地仓库位于本项目的私有卷 `/state/cache/maven`，公共和自定义仓库的下载方式见下节。Maven Wrapper 的发行包按项目保存在 `$MAVEN_USER_HOME/wrapper`。普通重启和镜像重建都保留这些文件。

## 依赖下载与缓存维护

新安装和升级后新建的项目通过本项目的 `egress:3128` 访问 `https://repo.maven.apache.org/maven2`。默认镜像只匹配 `central`，保留仓库来源 ID `delveforge-public-central`。Maven 可继续识别本项目曾从该来源下载的依赖和构建插件。两者的发布版均启用严格校验，其他仓库继续按项目或用户配置解析。冷项目需要先联网取得构建所需文件；之后可用 `mvn -o` 执行已准备好的构建。

首次准备私有卷时，工作台为缺少 `.m2/settings.xml` 的项目写入默认配置。已有用户设置、权限和私有仓库随卷保留。重启遇到故障时，工作台根据维护记录恢复容器状态；恢复中断时可在面板选择「核对上次维护」。出口规则加载失败会关闭代理。

npm 缓存、pnpm 内容存储和 Maven Wrapper 发行包均保存在项目自己的 Linux 数据中。npm/pnpm 只在本项目内复用其安装缓存，不混用 Windows 原生二进制。APT 的安装数据库位于容器系统层。项目间公用工具采用已核验的全局镜像。APT 下载归档仅用于对应的显式推广预览。

当前版本的显式镜像回退恢复上一代开发系统层，并分配新的预览代次。普通重启、同代网关重建与端口冲突的处理见[本机预览](WORKBENCH.md#本机预览)。

## 开发验证

后端在仓库根目录执行 `.\mvnw.cmd verify`。前端在 `frontend` 目录执行 `pnpm test`、`pnpm typecheck`、`pnpm build`。真实 Docker 用例使用独立数据目录，准备命令和预期结果见[项目隔离运行时的验证](WORKBENCH_RUNTIME_VALIDATION.md)。

[项目、工具和恢复说明](WORKBENCH.md) · [项目环境的架构决定](decisions/0029-project-isolated-runtime.md)
