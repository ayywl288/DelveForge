package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class McpGithubIssuesPresetTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path root;
    final ObjectMapper json = new ObjectMapper();
    final String token = "synthetic-transport-only-fixture";
    final List<String> methods = new CopyOnWriteArrayList<>();
    final List<String> authHeaders = new CopyOnWriteArrayList<>();
    final List<String> bodies = new CopyOnWriteArrayList<>();
    final CountDownLatch cleanCall = new CountDownLatch(1);
    final CountDownLatch releaseClean = new CountDownLatch(1);
    final CountDownLatch unanswered = new CountDownLatch(1);
    final ExecutorService httpWorkers = Executors.newVirtualThreadPerTaskExecutor();
    HttpServer server;
    McpClientManager client;
    URI endpoint;
    volatile String mode = "ok";

    @BeforeEach
    void start() throws IOException {
        // 独立适配器测试遵循宿主组合根的日志边界。
        org.springframework.boot.logging.LoggingSystem.get(getClass().getClassLoader()).setLogLevel(
                "io.modelcontextprotocol", org.springframework.boot.logging.LogLevel.OFF);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test/issues", this::handle);
        server.setExecutor(httpWorkers);
        server.start();
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/test/issues");
        client = client(Duration.ofSeconds(15));
    }

    private McpClientManager client(Duration timeout) {
        return new McpClientManager(root, true, endpoint, ignored -> token, json, timeout);
    }

    @AfterEach
    void close() {
        releaseClean.countDown();
        client.close();
        server.stop(0);
        httpWorkers.close();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            authHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            var body = json.readTree(exchange.getRequestBody());
            bodies.add(body.toString());
            String method = body.path("method").asText();
            methods.add(method);
            if (method.startsWith("notifications/")) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            var response = json.createObjectNode().put("jsonrpc", "2.0");
            response.set("id", body.path("id"));
            if (method.equals("initialize")) {
                response.set("result", json.valueToTree(Map.of("protocolVersion", body.at("/params/protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "fixture", "version", "1"))));
            } else if (method.equals("tools/list")) {
                if (body.at("/params/cursor").isMissingNode()) {
                    response.set("result", json.valueToTree(Map.of("tools", List.of(Map.of("name", "issue_write",
                            "inputSchema", Map.of("type", "object", "properties", Map.of()))), "nextCursor", "second")));
                } else {
                    var schema = Map.of("type", "object", "required", List.of("owner", "repo", "issue_number", "method"),
                            "properties", Map.of("method", Map.of("type", "string", "enum", List.of("get", "get_comments", "get_labels")),
                                    "repo", Map.of("type", "string"), "owner", Map.of("type", "string"),
                                    "issue_number", Map.of("type", "number"), "perPage", Map.of("type", "number")));
                    response.set("result", json.valueToTree(Map.of("tools", List.of(Map.of("name", "issue_read", "inputSchema", schema)))));
                }
            } else if (method.equals("tools/call")) {
                int issue = body.at("/params/arguments/issue_number").asInt();
                if (mode.equals("overlap") && issue == 2) {
                    cleanCall.countDown();
                    try {
                        if (!releaseClean.await(8, TimeUnit.SECONDS)) {
                            throw new IOException("fixture call was not released");
                        }
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (mode.equals("acceptedWithoutResult") || mode.equals("overlap") && issue == 1) {
                    unanswered.countDown();
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                if (mode.equals("disconnect")) {
                    return;
                }
                if (mode.equals("unauthorized")) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                if (mode.equals("protocol")) {
                    response.putObject("error").put("code", -32603).put("message", token);
                } else {
                    response.set("result", json.valueToTree(Map.of("content", List.of(Map.of("type", "text", "text", "issue " + token)),
                            "isError", mode.equals("toolError"))));
                }
            } else {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            byte[] bytes = json.writeValueAsBytes(response);
            if (method.equals("tools/call") && mode.equals("notify")) {
                // 正常的目录变化通知与调用结果同处一个 SDK 响应流。
                bytes = ("event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n"
                        + "event: message\ndata: " + response + "\n\n").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            } else {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
            }
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @Test
    void sdkDiscoversPagesNarrowsActionsAndConfinesBearerToTransport() throws Exception {
        var allowed = client.discover();
        assertEquals(1, allowed.size());
        var tool = allowed.getFirst();
        assertEquals("mcp_github_issues_issue_read", tool.definition().name());
        assertEquals(List.of("get", "get_comments"), json.convertValue(
                json.readTree(tool.definition().schema()).at("/properties/method/enum"), List.class));
        assertTrue(client.githubStatus().ready());
        var args = json.readTree("{\"method\":\"get_comments\",\"owner\":\"sample\",\"repo\":\"test\",\"issue_number\":42,\"perPage\":10}");
        assertTrue(client.valid(tool, args));
        assertEquals("issue [已隐藏]", client.execute(tool, args).get("text"));
        assertEquals(1, methods.stream().filter("tools/call"::equals).count());
        assertEquals(2, methods.stream().filter("tools/list"::equals).count());
        var bad = args.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) bad).put("method", "get_labels");
        assertThrows(WorkbenchRejection.class, () -> client.execute(tool, bad));
        assertFalse(client.valid(tool, json.readTree("{\"method\":\"get\",\"owner\":\"o\",\"repo\":\"r\",\"issue_number\":1,\"extra\":true}")));
        assertEquals(1, methods.stream().filter("tools/call"::equals).count());
        assertTrue(authHeaders.stream().allMatch(("Bearer " + token)::equals));
        assertTrue(bodies.stream().noneMatch(body -> body.contains(token)));
        assertFalse(json.writeValueAsString(allowed).contains(token));
        assertFalse(json.writeValueAsString(client.githubStatus()).contains(token));
    }

    @Test
    void presetRoutesBindHostIdentityAcrossRestartAndDoNotAdoptReplacementCredentials() throws Exception {
        RemoteTool original = client.discover().getFirst();
        var args = json.readTree("{\"method\":\"get\",\"owner\":\"o\",\"repo\":\"r\",\"issue_number\":1}");
        client.close();
        client = client(Duration.ofSeconds(3));
        assertEquals(original, client.discover().getFirst());
        assertEquals("issue [已隐藏]", client.execute(original, args).get("text"));
        client.close();

        String replacement = "rotated-fixture-credential";
        client = new McpClientManager(root, true, endpoint, ignored -> replacement, json, Duration.ofSeconds(3));
        int before = methods.size();
        assertThrows(WorkbenchRejection.class, () -> client.execute(original, args));
        var historical = new RemoteTool(original.server(), original.name(), original.definition());
        assertThrows(WorkbenchRejection.class, () -> client.execute(historical, args));
        assertEquals(before, methods.size());
        RemoteTool current = client.discover().getFirst();
        assertNotEquals(original.revision(), current.revision());
        assertFalse(json.writeValueAsString(current).contains(replacement));
        client.execute(current, args);
        assertEquals("Bearer " + replacement, authHeaders.getLast());
        assertEquals(2, methods.stream().filter("tools/call"::equals).count());
    }

    @Test
    void childEnvironmentsDropAllTokenSpellings() {
        var environment = new HashMap<>(Map.of("DELVEFORGE_GITHUB_MCP_TOKEN", "synthetic-1",
                "DelveForge_GitHub_MCP_Token", "synthetic-2", "delveforge_github_mcp_token", "synthetic-3",
                "DelveForge_Mcp_Context7_Key", "synthetic-4", "DELVEFORGE_MCP_GITHUB_WRITE_TOKEN", "synthetic-5",
                "DelveForge_Credential_Master_Key", "synthetic-6", "Path", "keep"));
        McpConfiguration.removeCredentialsFrom(environment);
        assertEquals(Map.of("Path", "keep"), environment);
    }

    @Test
    void catalogNotificationDoesNotDiscoverAndSuccessfulCallsReuseSession() throws Exception {
        var tool = client.discover().getFirst();
        var args = json.readTree("{\"method\":\"get\",\"owner\":\"o\",\"repo\":\"r\",\"issue_number\":1}");
        mode = "notify";
        assertEquals("issue [已隐藏]", client.execute(tool, args).get("text"));
        mode = "ok";
        assertEquals("issue [已隐藏]", client.execute(tool, args).get("text"));
        assertEquals(1, methods.stream().filter("initialize"::equals).count());
        assertEquals(2, methods.stream().filter("tools/list"::equals).count());
        assertEquals(2, methods.stream().filter("tools/call"::equals).count());
    }

    @Test
    void unansweredCallTimesOutAndNextExplicitOperationGetsFreshSessionWithoutReplay() throws Exception {
        client.close();
        client = client(Duration.ofSeconds(1));
        var tool = client.discover().getFirst();
        var args = json.readTree("{\"method\":\"get\",\"owner\":\"o\",\"repo\":\"r\",\"issue_number\":1}");
        mode = "acceptedWithoutResult";
        assertThrows(WorkbenchRejection.class, () -> client.execute(tool, args));
        assertFalse(client.githubStatus().ready());
        assertEquals(1, methods.stream().filter("tools/call"::equals).count());
        mode = "ok";
        assertEquals("issue [已隐藏]", client.execute(tool, args).get("text"));
        assertEquals(2, methods.stream().filter("initialize"::equals).count());
        assertEquals(2, methods.stream().filter("tools/call"::equals).count());
        assertEquals(2, methods.stream().filter("tools/list"::equals).count());
    }

    @Test
    void cancellingOneCallerRetiresSessionWithoutCancellingConcurrentSuccess() throws Exception {
        var tool = client.discover().getFirst();
        var args = json.createObjectNode().put("method", "get").put("owner", "o").put("repo", "r");
        var first = args.deepCopy().put("issue_number", 1);
        var second = args.deepCopy().put("issue_number", 2);
        mode = "overlap";
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var clean = workers.submit(() -> client.execute(tool, second));
            try {
                assertTrue(cleanCall.await(4, TimeUnit.SECONDS));
                var ended = new CompletableFuture<WorkbenchRejection>();
                var cancelled = Thread.startVirtualThread(() -> {
                    try {
                        ended.complete(assertThrows(WorkbenchRejection.class, () -> client.execute(tool, first)));
                    } catch (Throwable error) {
                        ended.completeExceptionally(error);
                    }
                });
                assertTrue(unanswered.await(4, TimeUnit.SECONDS));
                cancelled.interrupt();
                ended.get(4, TimeUnit.SECONDS);
                mode = "ok";
                assertEquals("issue [已隐藏]", client.execute(tool, first).get("text"));
                assertEquals(2, methods.stream().filter("initialize"::equals).count());
            } finally {
                releaseClean.countDown();
            }
            assertEquals("issue [已隐藏]", clean.get(4, TimeUnit.SECONDS).get("text"));
            assertEquals(3, methods.stream().filter("tools/call"::equals).count());
        }
    }

    @Test
    void httpSuccessToolFailureProtocolErrorAndAuthFailureAreRedacted() throws Exception {
        var tool = client.discover().getFirst();
        JsonNode args = json.readTree("{\"method\":\"get\",\"owner\":\"o\",\"repo\":\"r\",\"issue_number\":1}");
        for (String failure : List.of("toolError", "protocol", "unauthorized", "disconnect")) {
            mode = failure;
            var exception = assertThrows(WorkbenchRejection.class, () -> client.execute(tool, args));
            assertFalse(exception.getMessage().contains(token));
            if (failure.equals("toolError")) {
                assertTrue(exception.getMessage().contains("工具错误"));
            } else if (failure.equals("unauthorized")) {
                assertTrue(exception.getMessage().contains("认证"), exception.getMessage());
            }
        }
        assertEquals(4, methods.stream().filter("tools/call"::equals).count());
    }
}
