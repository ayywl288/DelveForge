# Windows 预览验收

## 生产链路验收

`PreviewBrowserDockerTest` 在专用于测试的安装目录中创建两个随机项目。真实的 ConversationAgent、SQLite 和 Docker 运行时处理 Bash、Lookup、Preview 的混合调用。Node 浏览器客户端只接收三条原生工具回执中的 URL。它在 Windows Chrome 中校验 Vite 双向消息、热更新、下载与 Range，并跟踪撤销前已经建立的 HTTP 流和 WebSocket。测试按 Docker 标签核对网关身份，移除 A 的网关后触发生产环境恢复，最后用最初的完整 URL 访问 A 并核对 B 的原连接。

在仓库根目录运行以下命令。需要 Docker Desktop Linux Engine、本机 Chrome、Node.js 以及开发容器可下载的 `vite@8.3.0`。测试结束时会移除本次新建项目的容器、私有网络和卷。

```powershell
$env:DF_PREVIEW_BROWSER_TEST_ROOT = Join-Path $env:TEMP ('df-browser-acceptance-' + [guid]::NewGuid().ToString('N'))
.\runtime\workbench\Initialize-Environment.ps1 -DataDirectory $env:DF_PREVIEW_BROWSER_TEST_ROOT
.\mvnw.cmd -B -ntp -pl backend/delveforge-infrastructure -am "-Dtest=PreviewBrowserDockerTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

## 上游隔离验收

下面的命令使用本机 Python 3 和 Docker Desktop 创建两个临时项目。服务返回自己的标记和 TCP 两端地址，用于核对同名开发服务各自收到的请求。另一个生产镜像实例使用不可用的本地 DNS。测试也核对开发容器停机、删除和重建，以及网关重建后的原 URL。

```powershell
python runtime/workbench/validation/test-preview-upstream.py --evidence target/preview-upstream.json
```

## Go 与 Caddy 的候选对照

候选夹具用两份合成项目比较 Go 与 Caddy 的 HTTP 转发、热重载和撤销行为。工作台采用 Go。Java 按项目、当前预览代次及端口登记路由；Bash 的执行身份由独立的进程组测试验收。

## 运行

在仓库根目录使用 Node.js 22.16 或兼容版本。浏览器测试使用 Windows Edge 或 Chrome 和临时用户目录，可用环境变量 `PREVIEW_BROWSER` 指定 Chromium 可执行文件。

| 命令 | 条件 | 验证内容 |
| --- | --- | --- |
| `node runtime/workbench/validation/preview/compare.mjs --config` | Docker Compose CLI | 生成两套配置，由 Compose 解析，校验项目私网、入口绑定约束 |
| `node runtime/workbench/validation/preview/compare.mjs --direct` | 已安装仓库的前端依赖 | 本机直连 Vite，包括 HTTP、下载、持续流、WebSocket、热更新帧和浏览器 DOM |
| `node runtime/workbench/validation/preview/compare.mjs --docker` | 可访问的本机 Windows Docker Desktop Linux Engine、Compose、浏览器与镜像构建依赖 | 逐一启动两个候选，在相同的路由和上下游上执行完整比较 |

每个候选、每个检查都有独立的成功或失败输出，任一失败使进程返回非零。完整比较还输出 Docker 服务版本和实际镜像 ID。配置检查及直连结果只用于确认夹具自身，选型依据为候选的完整比较结果。

Docker 模式启动时打印本次证据目录，默认位于 `%TEMP%\df-preview-evidence-*`。设置 `DF_PREVIEW_EVIDENCE` 可以指定其父目录。每个候选单独保存配置、路由快照、Docker 标准输出和错误、逐项结果。等待候选检查完成后采集容器状态和服务日志，再清理该候选的资源。管道预检失败的原始原因保存在证据目录根部的 `docker-stderr.log`。

## 拓扑与用例

每个项目使用单独的内部 Docker 网桥，按工作台设置 `com.docker.network.bridge.gateway_mode_ipv4=isolated`，开发容器只连该网桥。该项目的网关另接一张外侧网桥，网关仅在外侧别名 `preview-ingress` 的地址监听 8080，Windows 仅向 `127.0.0.1` 发布动态端口。IP 转发关闭。可信宿主提供只读路由快照，生产 Go 网关通过私有 Unix socket 同步校验并加载指定 SHA-256 的快照，Caddy 通过自己的私有 Unix socket 重载。

1. 项目 A、B 各自监听容器内的 5173，随后宿主为 A 登记第二个 host 到 5174。检查三个 host 返回各自的项目标记，拒绝未知及跨项目 host。
2. 对各路由检验 GET、HEAD、1 MiB 附件字节及文件名、206 与 416。Windows 浏览器打开三条路由，检验同源 WebSocket 101、双向消息及 A1 模块热更新。
3. 从开发容器核对私网归属，确认网关内部地址的 8080 和管理端口、外侧地址的 8080 均不可达。先在对侧项目的私网地址上读取应用身份，再从本项目确认无法连接该地址的 5173，也无法解析对侧服务名。两个方向各测一次。公开 URL 上的管理路径只到合成应用。
4. 撤销 A2 后，分别检查新请求、已建立的 HTTP 流和原 WebSocket。A1 与 B1 应继续使用原连接。WebSocket 断线重连也记作原连接中断。
5. 停止 A 网关时 B 应仍返回自己的内容。重启 A 后分别核对 Windows 原 URL 是否保留、当前快照能否恢复 A1，以及 A2 和跨项目 host 是否仍被拒绝。最后停止 A 上游，确认失败只影响 A。

每次运行使用随机 Compose 项目名和临时路由、浏览器目录，只清理本次创建的资源。构建用到的公开基础镜像和 Docker 构建缓存可复用。
