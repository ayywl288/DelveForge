package com.ayywl.delveforge.infrastructure.workbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ExposedPort;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 仅准许登记网关从宿主只读目录载入快照，并按内容摘要确认本次发布。 */
final class DockerPreviewGateway {
    private final DockerClient docker;
    private final DockerDevelopmentEnvironment.Settings environment;
    private final Path directory;
    private final ObjectMapper json;
    private final String devAddress;

    DockerPreviewGateway(DockerClient docker, DockerDevelopmentEnvironment.Settings environment,
            Path projectDirectory, ObjectMapper json, String devAddress) {
        this.docker = docker;
        this.environment = environment;
        this.directory = projectDirectory.resolve("preview-" + environment.owner());
        this.json = json;
        this.devAddress = devAddress;
    }

    void verify() {
        var gateway = docker.inspectContainerCmd(environment.gatewayId()).exec();
        String owner = environment.owner();
        var labels = gateway.getConfig().getLabels();
        var ports = gateway.getNetworkSettings().getPorts().getBindings();
        var ingress = ports.get(ExposedPort.tcp(8080));
        if (!Boolean.TRUE.equals(gateway.getState().getRunning())
                || !gateway.getId().equals(environment.gatewayId())
                || !gateway.getName().equals("/" + owner + "-gateway")
                || !gateway.getImageId().equals(environment.images().get("gateway"))
                || devAddress == null || devAddress.isBlank()
                || !Arrays.asList(gateway.getConfig().getEnv()).contains("DF_PREVIEW_DEV_IP=" + devAddress)
                || !owner.equals(labels.get("dev.delveforge.workbench"))
                || !environment.project().equals(labels.get("dev.delveforge.project"))
                || !environment.installation().equals(labels.get("dev.delveforge.installation"))
                || !gateway.getNetworkSettings().getNetworks().keySet().equals(Set.of(owner + "-inside", owner + "-edge"))
                || ports.size() != 1 || ingress == null || ingress.length != 1
                || !"127.0.0.1".equals(ingress[0].getHostIp())
                || !Integer.toString(environment.previewPort()).equals(ingress[0].getHostPortSpec())) {
            throw new IllegalStateException("预览网关与活动环境或已登记回环端口不符");
        }
        boolean trustedRoutes = gateway.getMounts().stream().anyMatch(mount ->
                "/routes".equals(mount.getDestination().getPath()) && Boolean.FALSE.equals(mount.getRW())
                        && DockerDevelopmentEnvironment.mountPath(mount.getSource()).equalsIgnoreCase(
                                DockerDevelopmentEnvironment.mountPath(directory.toString())));
        if (!trustedRoutes) {
            throw new IllegalStateException("预览网关缺少已登记的只读路由目录");
        }
    }

    void probe(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("预览端口无效");
        }
        verify();
        String status = command("probe", Integer.toString(port));
        if (!status.matches("[1-5][0-9]{2}")) {
            throw new IllegalStateException("开发服务未返回有效的 HTTP 响应");
        }
    }

    void publish(Map<String, Integer> routes) {
        verify();
        for (var entry : routes.entrySet()) {
            if (!entry.getKey().matches("p-[0-9a-f]{24}\\.localhost")
                    || entry.getValue() < 1 || entry.getValue() > 65535) {
                throw new IllegalStateException("预览路由快照包含无效的主机名或端口");
            }
        }
        try {
            byte[] bytes = json.writeValueAsBytes(new TreeMap<>(routes));
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            Path temporary = Files.createTempFile(directory, "routes-", ".tmp");
            try {
                Files.write(temporary, bytes);
                Files.move(temporary, directory.resolve("routes.json"),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
            if (!digest.equals(command("reload", digest))) {
                throw new IllegalStateException("预览网关未确认当前路由快照");
            }
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法发布预览路由快照", failure);
        }
    }

    private String command(String action, String argument) {
        String exec = docker.execCreateCmd(environment.gatewayId()).withAttachStdout(true)
                .withTty(false).withCmd("/gateway", action, argument).exec().getId();
        var output = new ByteArrayOutputStream();
        DockerDevelopmentEnvironment.attach(docker, exec, 10, (channel, bytes) -> {
            if (output.size() + bytes.length > 128) {
                throw new IllegalStateException("预览网关返回了异常的管理回执");
            }
            output.writeBytes(bytes);
        });
        if (!Long.valueOf(0).equals(docker.inspectExecCmd(exec).exec().getExitCodeLong())) {
            throw new IllegalStateException("probe".equals(action)
                    ? "开发服务未响应 HTTP，请核对端口并监听 0.0.0.0" : "网关未接受路由快照，请核对项目环境");
        }
        return output.toString(StandardCharsets.US_ASCII).strip();
    }
}
