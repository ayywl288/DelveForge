package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.workbench.ConversationAgent;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.domain.workbench.RunState;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 合成模型只提出工具调用，浏览器使用真实 SQLite 回执和独立安装中的生产容器。 */
@EnabledIfEnvironmentVariable(named = "DF_PREVIEW_BROWSER_TEST_ROOT", matches = ".+")
class PreviewBrowserDockerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path root = Path.of(System.getenv("DF_PREVIEW_BROWSER_TEST_ROOT"));
    private final AtomicReference<List<AgentProtocol.ToolCall>> nextCalls = new AtomicReference<>(List.of());

    @TempDir
    Path temp;

    private Workbench store;
    private ConversationAgent agent;

    @Test
    @Timeout(value = 20, unit = TimeUnit.MINUTES)
    void chromeUsesRegisteredRoutesAcrossRevocationAndGatewayRecreation() throws Exception {
        Path repo = Path.of("").toAbsolutePath();
        while (repo != null && !Files.exists(repo.resolve("runtime/workbench/validation/preview/production.mjs"))) {
            repo = repo.getParent();
        }
        if (repo == null) {
            throw new IOException("找不到浏览器验收脚本");
        }
        Path fixture = repo.resolve("runtime/workbench/validation/preview");
        Path source = Files.createDirectory(temp.resolve("source"));
        Files.copy(fixture.resolve("app.mjs"), source.resolve("app.mjs"));
        Files.writeString(source.resolve("package.json"), """
                {"private":true,"type":"module","dependencies":{"vite":"8.3.0"}}
                """);
        String installation = JSON.readTree(root.resolve("runtime-catalog.json").toFile()).get("owner").asText();
        List<String> projects = new ArrayList<>();
        store = WorkbenchDockerTest.store(temp.resolve("control.db"));
        try (var environment = new DockerDevelopmentEnvironment(root, JSON, 210, 2, 3072, 768, store);
                var running = WorkbenchDockerTest.agent(root, store, environment, (messages, tools) ->
                        new AgentProtocol.Reply("验收", nextCalls.getAndSet(List.of()), 1L, null, "fixture"))) {
            agent = running;
            String projectA = agent.project("预览验收 A", source.toString());
            projects.add(projectA);
            String projectB = agent.project("预览验收 B", source.toString());
            projects.add(projectB);
            String a = store.conversation(projectA, "登记与撤销");
            String b = store.conversation(projectB, "另一个项目的同端口服务");
            List<JsonNode> routesA = startServices(a, List.of("A1", "A2"));
            List<JsonNode> routesB = startServices(b, List.of("B1"));
            var first = routesA.getFirst();
            var second = routesA.getLast();
            var other = routesB.getFirst();
            var previous = environment.registered(projectA);
            var otherEnv = environment.registered(projectB);
            for (var settings : List.of(previous, otherEnv)) {
                String names = docker("ps", "--filter", "label=dev.delveforge.project=" + settings.project(),
                        "--filter", "label=dev.delveforge.installation=" + installation, "--format", "{{.Names}}");
                assertEquals(List.of(settings.owner() + "-dev", settings.owner() + "-egress",
                        settings.owner() + "-gateway"), names.lines().sorted().toList());
                var dev = JSON.readTree(docker("inspect", settings.containerId())).get(0);
                assertEquals(List.of(settings.owner() + "-inside"),
                        dev.at("/NetworkSettings/Networks").properties().stream().map(Map.Entry::getKey).toList());
                assertTrue(dev.at("/HostConfig/PortBindings").isEmpty());
            }
            Process browser = new ProcessBuilder("node", fixture.resolve("production.mjs").toString(),
                    temp.resolve("chrome").toString(), first.get("url").asText(), second.get("url").asText(),
                    other.get("url").asText()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try (var output = browser.inputReader(StandardCharsets.UTF_8)) {
                awaitPhase(output, "update");
                execute(a, List.of(tool("Bash", Map.of("command",
                        "printf '%s\\n' 'export const value = \"changed\"' > /tmp/preview-A1/value.js"))));
                advance(browser, "update");
                awaitPhase(output, "revoke");
                var revoked = execute(a, List.of(tool("Preview", Map.of("revoke", second.get("routeId").asText()))));
                assertEquals("revoke", revoked.getFirst().at("/value/action").asText());
                assertEquals(second.get("routeId"), revoked.getFirst().at("/value/routeId"));
                advance(browser, "revoke");
                awaitPhase(output, "recreate");
                // 先核对该随机项目和登记组件的标签，只删除本次测试的网关。
                var gateway = JSON.readTree(docker("inspect", previous.gatewayId())).get(0);
                var labels = gateway.at("/Config/Labels");
                assertEquals(previous.gatewayId(), gateway.get("Id").asText());
                assertEquals(projectA, labels.path("dev.delveforge.project").asText());
                assertEquals(installation, labels.path("dev.delveforge.installation").asText());
                docker("rm", "-f", previous.gatewayId());
                var reopened = WorkbenchDockerTest.store(temp.resolve("control.db"));
                try (var restarted = new DockerDevelopmentEnvironment(root, JSON, 210, 2, 3072, 768, reopened)) {
                    restarted.restoreRunningPreviews();
                }
                var restored = environment.registered(projectA);
                assertNotEquals(previous.gatewayId(), restored.gatewayId());
                assertEquals(previous.previewGeneration(), restored.previewGeneration());
                assertEquals(previous.previewPort(), restored.previewPort());
                assertEquals(previous.containerId(), restored.containerId());
                advance(browser, "recreate");
                for (String line; (line = output.readLine()) != null;) {
                    System.out.println(line);
                }
                assertTrue(browser.waitFor(30, TimeUnit.SECONDS));
                assertEquals(0, browser.exitValue());
            } finally {
                browser.getOutputStream().close();
                if (!browser.waitFor(12, TimeUnit.SECONDS)) {
                    browser.destroyForcibly();
                }
            }
        } finally {
            for (String project : projects) {
                removeTestResources(project, installation);
            }
        }
    }

    private List<JsonNode> startServices(String conversation, List<String> ids) throws Exception {
        String command = """
                set -eu
                npm install --no-audit --no-fund --fetch-timeout=30000 --fetch-retries=1
                setsid node app.mjs %s </dev/null >/tmp/preview-fixture.log 2>&1 &
                for i in $(seq 1 100); do
                    if curl -fsS http://127.0.0.1:%d/identity >/dev/null 2>&1; then exit 0; fi
                    sleep 0.2
                done
                cat /tmp/preview-fixture.log >&2
                exit 1
                """.formatted(String.join(" ", ids), 5172 + ids.size());
        List<AgentProtocol.ToolCall> calls = new ArrayList<>();
        calls.add(tool("Bash", Map.of("command", command)));
        calls.add(tool("Lookup", Map.of("kind", "history")));
        for (int i = 0; i < ids.size(); i++) {
            calls.add(tool("Preview", Map.of("port", 5173 + i)));
        }
        return execute(conversation, calls).subList(2, calls.size()).stream()
                .map(receipt -> receipt.get("value")).toList();
    }

    private List<JsonNode> execute(String conversation, List<AgentProtocol.ToolCall> calls) throws Exception {
        nextCalls.set(calls);
        String run = agent.receive(conversation, UUID.randomUUID().toString(), "验证项目服务").runId();
        WorkbenchDockerTest.awaitRuntime(() -> !store.run(run).state().ownsForeground());
        assertEquals(RunState.COMPLETED, store.run(run).state(), () -> store.timeline(conversation).toString());
        var results = store.timeline(conversation).stream().filter(row ->
                run.equals(row.get("run_id")) && "tool".equals(row.get("role"))).toList();
        assertEquals(calls.stream().map(AgentProtocol.ToolCall::id).toList(),
                results.stream().map(row -> row.get("provider_id")).toList());
        List<JsonNode> receipts = new ArrayList<>();
        for (var row : results) {
            var result = JSON.readTree(row.get("text").toString());
            if ("Bash".equals(row.get("tool_name"))) {
                assertTrue(result.path("exit").isInt() && result.get("exit").asInt() == 0, result::toString);
            } else {
                assertEquals("SUCCEEDED", result.path("operationStatus").asText(), result::toString);
                assertFalse(result.has("exit"));
            }
            receipts.add(result);
        }
        return receipts;
    }

    private static AgentProtocol.ToolCall tool(String name, Map<String, ?> args) throws IOException {
        return new AgentProtocol.ToolCall(UUID.randomUUID().toString(), name, JSON.writeValueAsString(args));
    }

    private static void awaitPhase(BufferedReader output, String phase) throws IOException {
        String line;
        while ((line = output.readLine()) != null) {
            System.out.println(line);
            if (line.equals("READY " + phase)) {
                return;
            }
        }
        throw new IOException("浏览器未到达验收阶段 " + phase);
    }

    private static void advance(Process browser, String phase) throws IOException {
        browser.getOutputStream().write((phase + "\n").getBytes(StandardCharsets.UTF_8));
        browser.getOutputStream().flush();
    }

    private static String docker(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
        return output;
    }

    private static void removeTestResources(String project, String installation) throws Exception {
        for (String type : List.of("container", "network", "volume")) {
            List<String> args = new ArrayList<>(List.of(type, "ls", "-q"));
            if (type.equals("container")) {
                args.add("-a");
            }
            args.addAll(List.of("--filter", "label=dev.delveforge.project=" + project,
                    "--filter", "label=dev.delveforge.installation=" + installation));
            for (String id : docker(args.toArray(String[]::new)).lines().toList()) {
                if (type.equals("container")) {
                    docker(type, "rm", "-f", id);
                } else {
                    docker(type, "rm", id);
                }
            }
        }
    }
}
