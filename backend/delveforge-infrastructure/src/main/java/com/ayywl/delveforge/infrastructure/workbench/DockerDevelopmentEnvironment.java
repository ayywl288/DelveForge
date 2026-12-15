package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentException;
import com.ayywl.delveforge.application.workbench.ExecutionEnvironment;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchChanges;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/** 宿主核对登记的容器、网桥及挂载，执行项目工具并向对应网关发布受信路由。 */
public final class DockerDevelopmentEnvironment implements ExecutionEnvironment, AutoCloseable {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Settings(
            String owner,
            String endpoint,
            String container,
            String parent,
            int previewPort,
            String installation, String project, String containerId, String image,
            String stateVolume, Map<String, String> images, int previewRuntime, String previewGeneration,
            String gatewayId) {}

    private final ObjectMapper json;
    private final Path userSkills;
    private final ProjectRuntime runtime;
    private final Map<String, Object> projectLocks = new ConcurrentHashMap<>();
    private final Workbench store;
    private final WorkbenchChanges changes;
    private final int timeout;
    private DockerClient docker;
    private String endpoint;

    public DockerDevelopmentEnvironment(Path root, ObjectMapper json, int timeout) {
        this(root, json, timeout, 2, 3072, 768);
    }

    public DockerDevelopmentEnvironment(Path root, ObjectMapper json, int timeout, int cpu, int memory, int pids) {
        this(root, json, timeout, cpu, memory, pids, null);
    }

    public DockerDevelopmentEnvironment(Path root, ObjectMapper json, int timeout, int cpu, int memory, int pids,
            Workbench store) {
        this(root, json, timeout, cpu, memory, pids, store, WorkbenchChanges.NONE);
    }

    public DockerDevelopmentEnvironment(Path root, ObjectMapper json, int timeout, int cpu, int memory, int pids,
            Workbench store, WorkbenchChanges changes) {
        this.json = json;
        this.changes = changes;
        this.userSkills = root.toAbsolutePath().normalize().resolve("user/skills");
        this.timeout = timeout;
        this.store = store;
        runtime = new ProjectRuntime(root, json, cpu, memory, pids, store);
    }

    Settings registered(String project) {
        return runtime.registered(project);
    }

    @Override
    public void checkMaintenanceRegistration(String project) {
        registered(project);
    }

    private Settings ensure(String project, boolean preparingTool) {
        synchronized (projectLock(project)) {
            Settings settings = registered(project);
            var running = settings == null ? List.<String>of() : client().listContainersCmd()
                    .withLabelFilter(Map.of("dev.delveforge.workbench", settings.owner())).exec().stream()
                    .map(container -> container.getId()).toList();
            if (settings == null || running.size() != 3 || !running.contains(settings.gatewayId())) {
                provision(project, "Ensure", settings, preparingTool);
                settings = registered(project);
                restoreRoutes(settings);
            }
            return settings;
        }
    }

    private void provision(String project, String action, Settings previous, boolean preparingTool) {
        try {
            runtime.provision(project, action, preparingTool);
        } catch (IllegalStateException unavailable) {
            if (previous != null && ("Ensure".equals(action) || "Restart".equals(action))) {
                throw new WorkbenchRejection(WorkbenchRejection.Kind.BUSY,
                        "原预览地址未确认恢复，请核对环境日志和回环端口 " + previous.previewPort()
                                + "。释放被占用的端口后重试，或显式重建并重新登记");
            }
            throw unavailable;
        } finally {
            // 外部维护可能只完成一部分；此时重新读取公开登记，不能只在成功返回时通知。
            changes.changed(WorkbenchChanges.Part.ENVIRONMENT, project);
        }
    }

    @Override
    public boolean maintenanceEnded(String project) {
        Path directory = runtime.directory(project);
        if (Files.notExists(directory.resolve("environment.json")) || Files.exists(directory.resolve("provisioning.json"))
                || Files.exists(directory.resolve("handover.json"))) {
            try {
                String action = Files.exists(directory.resolve("environment.json")) ? "Recover" : "Ensure";
                runtime.provision(project, action, false);
            } catch (RuntimeException unresolved) {
                return false;
            } finally {
                changes.changed(WorkbenchChanges.Part.ENVIRONMENT, project);
            }
        }
        try (var channel = FileChannel.open(directory.resolve("provision.lock"), StandardOpenOption.WRITE);
                var lock = channel.tryLock()) {
            if (lock == null || !Files.notExists(directory.resolve("provisioning.json"))
                    || !Files.notExists(directory.resolve("handover.json"))) {
                return false;
            }
            Settings settings = registered(project);
            if (settings == null) {
                return false;
            }
            // 候选未提交且维护已结束。原端口仍可能被占用，解开维护锁以便重试，Run 继续持有前台。
            if (store != null && store.blockedPreviewTarget(project).filter(target(settings)::equals).isPresent()) {
                return true;
            }
            development(settings, false);
            restoreRoutes(settings);
            return true;
        } catch (RuntimeException | IOException unavailable) {
            return false;
        }
    }

    @Override
    public void maintain(String project, String action) {
        synchronized (projectLock(project)) {
            provision(project, action, registered(project), false);
            development(registered(project), action.equals("Rebuild"));
            restoreRoutes(registered(project));
        }
    }

    private synchronized DockerClient client() {
        String registeredEndpoint = runtime.catalog().path("endpoint").asText();
        if (!registeredEndpoint.startsWith("npipe:////./pipe/")) {
            throw new IllegalStateException("需要本机 Docker Desktop Linux 引擎");
        }
        if (docker != null && registeredEndpoint.equals(endpoint)) {
            return docker;
        }
        if (docker != null) {
            close();
        }
        var config =
                DefaultDockerClientConfig.createDefaultConfigBuilder()
                        .withDockerHost(registeredEndpoint)
                        .withDockerTlsVerify(false)
                        .withApiVersion("1.44")
                        .build();
        var transport =
                new ApacheDockerHttpClient.Builder()
                        .dockerHost(config.getDockerHost())
                        .sslConfig(config.getSSLConfig())
                        .connectionTimeout(Duration.ofSeconds(5))
                        .responseTimeout(Duration.ofSeconds(timeout + 20L))
                        .build();
        docker = DockerClientImpl.getInstance(config, transport);
        endpoint = registeredEndpoint;
        return docker;
    }

    private InspectContainerResponse development(Settings s, boolean requireSkillMount) {
        var c = client();
        var dev = c.inspectContainerCmd(s.container()).exec();
        var hc = dev.getHostConfig();
        var net = c.inspectNetworkCmd().withNetworkId(s.owner() + "-inside").exec();
        if (!Boolean.TRUE.equals(dev.getState().getRunning())
                || !dev.getId().equals(s.containerId()) || !dev.getImageId().equals(s.image())
                || !s.project().equals(dev.getConfig().getLabels().get("dev.delveforge.project"))
                || !s.installation().equals(dev.getConfig().getLabels().get("dev.delveforge.installation"))
                || !s.owner().equals(dev.getConfig().getLabels().get("dev.delveforge.workbench"))
                || !Boolean.TRUE.equals(net.getInternal())
                || !"isolated"
                        .equals(net.getOptions().get("com.docker.network.bridge.gateway_mode_ipv4"))
                || !dev.getNetworkSettings().getNetworks().keySet().equals(Set.of(net.getName()))
                || Boolean.TRUE.equals(hc.getPrivileged())
                || hc.getCapDrop() == null
                || java.util.Arrays.stream(hc.getCapDrop())
                        .noneMatch(cap -> cap.name().equals("ALL"))
                || hc.getCapAdd() != null
                        && java.util.Arrays.stream(hc.getCapAdd())
                                .anyMatch(
                                        cap ->
                                                !Set.of(
                                                                "CHOWN",
                                                                "DAC_OVERRIDE",
                                                                "FOWNER",
                                                                "SETUID",
                                                                "SETGID",
                                                                "SYS_CHROOT")
                                                        .contains(cap.name()))) {
            throw new IllegalStateException("开发容器未运行或隔离配置与登记不符");
        }
        validateMounts(dev, s, userSkills, requireSkillMount);
        return dev;
    }

    static void validateMounts(InspectContainerResponse dev, Settings s, Path userSkills, boolean requireSkillMount) {
        var hc = dev.getHostConfig();
        boolean project = false;
        boolean state = false;
        boolean skills = false;
        for (var m : dev.getMounts()) {
            String dest = m.getDestination().getPath();
            if (dest.equals("/projects/" + s.project())
                    && Boolean.TRUE.equals(m.getRW())
                    && mountPath(m.getSource()).equalsIgnoreCase(mountPath(s.parent()))) {
                project = true;
            } else if (dest.equals(WorkbenchSkills.USER_MOUNT) && Boolean.FALSE.equals(m.getRW())
                    && hc.getMounts() != null && hc.getMounts().stream().anyMatch(config ->
                            config.getType() == MountType.BIND && dest.equals(config.getTarget()))
                    && mountPath(m.getSource()).equalsIgnoreCase(mountPath(userSkills.toString()))) {
                skills = true;
            } else if (dest.equals("/state") && s.stateVolume().equals(m.getName()) && Boolean.TRUE.equals(m.getRW())) {
                state = true;
            } else {
                throw new IllegalStateException("开发容器包含未登记的挂载");
            }
        }
        if (!skills && requireSkillMount) {
            throw new AgentException("SKILLS_MOUNT_REQUIRED",
                    "原项目环境缺少只读用户 Skills 挂载，请在工作副本面板显式重建环境");
        }
        if (!project || !state) {
            throw new IllegalStateException("工作副本或状态卷缺失");
        }
    }

    static String mountPath(String value) {
        String p = value.replace('\\', '/');
        for (String prefix : List.of("/run/desktop/mnt/host/", "/host_mnt/")) {
            if (p.startsWith(prefix) && p.length() > prefix.length() + 1) {
                return p.charAt(prefix.length()) + ":" + p.substring(prefix.length() + 1);
            }
        }
        return p;
    }

    @Override
    public Prepared prepare(Workbench.Run run, Workbench.Call call) {
        Settings s = ensure(run.projectId(), true);
        var dev = development(s, true);
        String home = "/state/projects/" + run.projectId() + "/home";
        String exec =
                client()
                        .execCreateCmd(dev.getId())
                        .withWorkingDir("/projects/" + run.projectId())
                        .withTty(false)
                        .withAttachStdout(true)
                        .withAttachStderr(true)
                        .withEnv(
                                List.of(
                                        "HOME=" + home,
                                        "DF_PROJECT_ID=" + run.projectId(),
                                        "MAVEN_USER_HOME=" + home + "/.m2"))
                        .withCmd(commandArguments(call))
                        .exec()
                        .getId();
        return new Prepared(dev.getId(), dev.getState().getStartedAt(), exec);
    }

    private static String[] commandArguments(Workbench.Call call) {
        var parts =
                new ArrayList<>(
                        List.of(
                                "python3",
                                "/opt/delveforge/invocation.py",
                                "run",
                                call.id(),
                                call.name()));
        // Linux 为单个 argv 项设置了独立上限。按 UTF-16 字符边界分段，再在客体内还原原始 JSON。
        String arguments = call.arguments();
        for (int start = 0; start < arguments.length(); ) {
            int end = Math.min(start + 16384, arguments.length());
            if (end < arguments.length() && Character.isHighSurrogate(arguments.charAt(end - 1))) {
                end--;
            }
            parts.add(arguments.substring(start, end));
            start = end;
        }
        return parts.toArray(String[]::new);
    }

    @Override
    public void execute(Workbench.Call prepared, BiConsumer<String, byte[]> capture) {
        attach(client(), prepared.execId(), timeout, capture);
    }

    private Object projectLock(String project) {
        return projectLocks.computeIfAbsent(project, ignored -> new Object());
    }

    private PreviewTarget target(Settings settings) {
        if (settings == null) {
            throw new IllegalStateException("项目尚未登记开发环境");
        }
        return new PreviewTarget(settings.previewGeneration(), settings.previewPort());
    }

    @Override
    public Optional<PreviewTarget> registeredPreviewTarget(String project) {
        try {
            return Optional.of(target(registered(project)));
        } catch (RuntimeException unavailable) {
            // 展示历史不依赖可用的运行时；损坏或旧版登记都不能证明原链接仍是当前入口。
            return Optional.empty();
        }
    }

    private DockerPreviewGateway gateway(Settings settings) {
        var network = development(settings, false).getNetworkSettings().getNetworks().get(settings.owner() + "-inside");
        if (network.getIpamConfig() == null || network.getIpAddress() == null
                || !network.getIpAddress().equals(network.getIpamConfig().getIpv4Address())) {
            throw new IllegalStateException("开发容器未使用已预留的项目内网地址");
        }
        return new DockerPreviewGateway(client(), settings, runtime.directory(settings.project()), json,
                network.getIpAddress());
    }

    @Override
    public PreviewTarget previewTarget(String project) {
        return previewTarget(project, false);
    }

    @Override
    public PreviewTarget newPreviewTarget(String project) {
        return previewTarget(project, true);
    }

    private PreviewTarget previewTarget(String project, boolean preparingTool) {
        synchronized (projectLock(project)) {
            Settings settings = ensure(project, preparingTool);
            PreviewTarget current = target(settings);
            gateway(settings).verify();
            return current;
        }
    }

    private Settings currentPreview(String project, PreviewTarget expected) {
        Settings settings = registered(project);
        if (!target(settings).equals(expected)) {
            throw new IllegalStateException("预览环境已切换，请在当前环境重新登记");
        }
        return settings;
    }

    @Override
    public void probePreview(String project, PreviewTarget expected, int port) {
        synchronized (projectLock(project)) {
            gateway(currentPreview(project, expected)).probe(port);
        }
    }

    @Override
    public void applyPreview(String project, PreviewTarget expected, Map<String, Integer> routes) {
        synchronized (projectLock(project)) {
            gateway(currentPreview(project, expected)).publish(routes);
        }
    }

    @Override
    public boolean previewRetired(String project, PreviewTarget prior) {
        synchronized (projectLock(project)) {
            Path directory = runtime.directory(project);
            // 在与维护脚本相同的锁中核实退役已经提交。端口连不上不能证明原网关已退出。
            try (var channel = FileChannel.open(directory.resolve("provision.lock"), StandardOpenOption.WRITE);
                    var lock = channel.tryLock()) {
                if (lock == null || !Files.notExists(directory.resolve("handover.json"))
                        || !Files.notExists(directory.resolve("provisioning.json"))) {
                    return false;
                }
                Settings active = registered(project);
                if (active == null || prior.generation().equals(active.previewGeneration())) {
                    return false;
                }
                Settings old = runtime.retired(project, prior);
                if (old == null || old.owner().equals(active.owner())) {
                    return false;
                }
                Path snapshot = directory.resolve("preview-" + old.owner()).resolve("routes.json");
                var routes = json.readTree(snapshot.toFile());
                return routes != null && routes.isObject() && routes.isEmpty()
                        && gatewayOffline(old.gatewayId()) && gatewayOffline(old.owner() + "-gateway");
            } catch (RuntimeException | IOException unavailable) {
                return false;
            }
        }
    }

    private boolean gatewayOffline(String idOrName) {
        try {
            return Boolean.FALSE.equals(client().inspectContainerCmd(idOrName).exec().getState().getRunning());
        } catch (NotFoundException missing) {
            return true;
        }
    }

    private void restoreRoutes(Settings settings) {
        if (store != null && settings != null) {
            gateway(settings).publish(store.previewRoutes(settings.project(), settings.previewGeneration()));
        }
    }

    /** 只对已经运行的项目重新投影 SQLite 中的当前代次，不启动已停止的容器。 */
    public void restoreRunningPreviews() {
        for (var project : store.projects()) {
            String id = (String) project.get("id");
            synchronized (projectLock(id)) {
                try {
                    Settings settings = registered(id);
                    if (settings == null || !store.maintenance(id).isEmpty()
                            || !Boolean.TRUE.equals(client().inspectContainerCmd(settings.containerId())
                                    .exec().getState().getRunning())) {
                        continue;
                    }
                    development(settings, false);
                    try {
                        if (Boolean.TRUE.equals(client().inspectContainerCmd(settings.gatewayId())
                                .exec().getState().getRunning())) {
                            restoreRoutes(settings);
                        }
                    } catch (NotFoundException missingGateway) {
                        // 开发容器仍属当前代次。沿普通 Ensure 路径重新申领原端口并发布 SQLite 快照。
                        ensure(id, false);
                    }
                } catch (RuntimeException unavailable) {
                    System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                            "项目 {0} 的预览尚未恢复，请核对环境登记与网关状态", id);
                }
            }
        }
    }

    static void attach(
            DockerClient docker, String exec, int seconds, BiConsumer<String, byte[]> receiver) {
        var failed = new AtomicReference<RuntimeException>();
        try (var callback =
                new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        try {
                            receiver.accept(
                                    frame.getStreamType() == StreamType.STDERR
                                            ? "stderr"
                                            : "stdout",
                                    frame.getPayload());
                        } catch (RuntimeException e) {
                            failed.compareAndSet(null, e);
                            onError(e);
                        }
                    }
                }) {
            if (!docker.execStartCmd(exec)
                    .withTty(false)
                    .exec(callback)
                    .awaitCompletion(seconds, TimeUnit.SECONDS)) {
                throw new ExecutionEnvironment.TimedOut();
            }
            if (failed.get() != null) {
                throw failed.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("前台采集已中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("执行输出连接已中断", e);
        }
    }

    @Override
    public End reconcile(Workbench.Call call, boolean stop) {
        var client = client();
        InspectContainerResponse dev;
        try {
            dev = client.inspectContainerCmd(call.container()).exec();
        } catch (NotFoundException e) {
            return new End(true, null, "原容器已不存在，历史结果未知");
        }
        var labels = dev.getConfig().getLabels();
        String installation = runtime.catalog().path("owner").asText();
        boolean legacy = installation.equals(labels.get("dev.delveforge.workbench"))
                && dev.getName().equals("/" + installation + "-dev");
        if (!legacy && (!installation.equals(labels.get("dev.delveforge.installation"))
                || call.projectId() != null && !call.projectId().equals(labels.get("dev.delveforge.project")))) {
            return new End(false, null, "容器归属与已记录的执行不符");
        }
        if (!Boolean.TRUE.equals(dev.getState().getRunning())
                || !call.generation().equals(dev.getState().getStartedAt())) {
            return new End(true, null, "原容器实例已停止或重启，历史结果未知");
        }
        String fence =
                client.execCreateCmd(call.container())
                        .withTty(false)
                        .withAttachStdout(true)
                        .withAttachStderr(true)
                        .withCmd(
                                "python3",
                                "/opt/delveforge/invocation.py",
                                "fence",
                                call.id(),
                                stop ? "stop" : "inspect")
                        .exec()
                        .getId();
        var out = new ByteArrayOutputStream();
        attach(
                client,
                fence,
                8,
                (channel, bytes) -> {
                    if (channel.equals("stdout") && out.size() + bytes.length < 8192) {
                        out.writeBytes(bytes);
                    }
                });
        try {
            var proof = json.readTree(out.toString(StandardCharsets.UTF_8));
            if (proof == null
                    || !proof.path("ended").isBoolean()
                    || !proof.path("ended").asBoolean()) {
                return new End(false, null, "原前台进程组仍存活或缺少证据");
            }
            Integer exit = null;
            try {
                var inspect = client.inspectExecCmd(call.execId()).exec();
                if (Boolean.TRUE.equals(inspect.isRunning())) {
                    return new End(false, null, "Docker 仍观察到原执行存活");
                }
                if (proof.path("started").asBoolean()
                        && Boolean.FALSE.equals(inspect.isRunning())
                        && inspect.getExitCodeLong() != null) {
                    exit = inspect.getExitCodeLong().intValue();
                }
            } catch (NotFoundException ignored) {
                // 已封住迟到的启动并确认组已结束；Docker 可能已回收退出码。
            }
            return new End(true, exit, proof.path("detail").asText());
        } catch (IOException e) {
            throw new IllegalStateException("无法核对前台执行", e);
        }
    }

    @Override
    public synchronized void close() {
        if (docker != null) {
            try {
                docker.close();
            } catch (IOException e) {
                throw new IllegalStateException("关闭 Docker 连接失败", e);
            }
            docker = null;
        }
    }
}
