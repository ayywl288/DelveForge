package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.workbench.ExecutionEnvironment;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.domain.workbench.RunState;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.nio.file.ExtendedOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 使用本轮夹具的随机项目，真实占住原回环端口，验证旧网关退役后才结案。 */
@EnabledIfEnvironmentVariable(named = "DF_WORKBENCH_TEST_FIXTURE", matches = ".+")
class PreviewBlockedDockerTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path temp;

    @Test
    void portOwnerCanKeepOriginalPortWhileRebuildRetiresPendingPreviewAndRunCanContinue() throws Exception {
        Path root = Path.of(System.getenv("DF_WORKBENCH_TEST_FIXTURE"));
        Workbench store = WorkbenchDockerTest.store(temp.resolve("control.db"));
        String project = store.beginProject("预览端口恢复夹具", null);
        Path copy = Files.createDirectories(root.resolve("projects").resolve(project));
        store.projectResult(project, copy.toString(), null);
        String chat = store.conversation(project, "恢复");
        String run = store.receive(chat, "request", "登记并核对预览", 4).runId();
        store.next(run);

        try (var environment = new DockerDevelopmentEnvironment(root, JSON, 90, 2, 3072, 768, store);
                var agent = WorkbenchDockerTest.agent(root, store, environment,
                        (messages, schemas) -> WorkbenchIntegrationTest.finalText("已核对回执"))) {
            var command = WorkbenchDockerTest.execute(environment, store.run(run), "Bash", Map.of("command", """
                    set -eu
                    echo preview-ready > marker
                    setsid -f python3 -m http.server 5173 --bind 0.0.0.0 </dev/null >/tmp/blocked-preview.log 2>&1
                    for i in {1..60}; do
                        if curl --noproxy '*' -fsS http://127.0.0.1:5173/marker; then exit 0; fi
                        sleep 0.2
                    done
                    exit 1
                    """));
            assertEquals(0, command.exit(), command.err());
            store.assistant(run, new AgentProtocol.Reply("", List.of(
                    new AgentProtocol.ToolCall("preview", "Preview", "{\"port\":5173}")), 1L, null, ""));
            var call = store.pending(run).getFirst();
            assertTrue(store.admitHost(call));
            ExecutionEnvironment.PreviewTarget prior = environment.previewTarget(project);
            environment.probePreview(project, prior, 5173);
            var intent = store.stagePreview(call, prior, 5173, null);
            environment.applyPreview(project, prior, store.previewRoutes(project, prior.generation()));
            assertEquals("preview-ready", command("curl.exe", "--silent", "--show-error", "--fail", "--noproxy", "*",
                    "--resolve", intent.hostname() + ":" + prior.hostPort() + ":127.0.0.1",
                    "http://" + intent.hostname() + ":" + prior.hostPort() + "/marker"));
            var original = environment.registered(project);
            assertFalse(environment.previewRetired(project, prior));
            var labels = JSON.readTree(command("docker", "inspect", "--format", "{{json .Config.Labels}}",
                    original.gatewayId()));
            assertEquals(project, labels.path("dev.delveforge.project").asText());
            assertEquals(original.installation(), labels.path("dev.delveforge.installation").asText());
            command("docker", "stop", original.gatewayId());

            // 模拟网关执行后、控制端写回执前中断，其原端口已被另一 Windows 进程占用。
            try (var conflict = new ServerSocket()) {
                conflict.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), prior.hostPort()));
                agent.startup();
                WorkbenchDockerTest.awaitRuntime(() -> store.run(run).state() == RunState.BLOCKED);
                assertTrue(store.previewChange(call).isPresent());
                Path control = root.resolve("environments").resolve(project);
                // Windows 允许读取原登记，暂时阻止 File.Replace 提交候选代次，迫使脚本回滚。
                try (var held = FileChannel.open(control.resolve("environment.json"), StandardOpenOption.READ,
                        ExtendedOpenOption.NOSHARE_DELETE)) {
                    assertThrows(RuntimeException.class, () -> agent.maintain(project, "Rebuild"));
                    assertEquals(prior.generation(), environment.registered(project).previewGeneration());
                    assertFalse(Files.exists(control.resolve("provisioning.json")));
                    assertFalse(Files.exists(control.resolve("handover.json")));
                    assertEquals("", store.maintenance(project));
                    assertEquals(RunState.BLOCKED, store.run(run).state());
                    assertTrue(store.previewChange(call).isPresent());
                    assertTrue(store.timeline(chat).stream().noneMatch(row -> "tool".equals(row.get("role"))));
                }
                agent.maintain(project, "Rebuild");
                WorkbenchDockerTest.awaitRuntime(() -> store.run(run).state() == RunState.PAUSED);
                assertNotEquals(prior.generation(), environment.registered(project).previewGeneration());
                assertNotEquals(prior.hostPort(), environment.registered(project).previewPort());
                assertTrue(environment.previewRetired(project, prior));
                assertTrue(store.previewRoutes(project, prior.generation()).isEmpty());
                assertEquals("false", command("docker", "inspect", "--format", "{{.State.Running}}", original.gatewayId()));
                var results = store.timeline(chat).stream().filter(row -> "tool".equals(row.get("role"))).toList();
                assertEquals(1, results.size());
                var receipt = JSON.readTree(results.getFirst().get("text").toString());
                assertEquals(call.id(), receipt.path("invocation").asText());
                assertEquals("FAILED", receipt.path("operationStatus").asText());
                assertEquals(run, agent.start(chat));
                WorkbenchDockerTest.awaitRuntime(() -> store.run(run).state() == RunState.COMPLETED);
            }
        }
    }

    private static String command(String... arguments) throws Exception {
        Process process = new ProcessBuilder(arguments).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, process.exitValue(), output);
        return output;
    }
}
