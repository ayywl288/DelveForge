package com.ayywl.delveforge.infrastructure.workbench;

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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class GithubIssuesClientTest {
    final ObjectMapper json = new ObjectMapper();
    final String token = "synthetic-transport-only-fixture";
    final List<String> methods = new CopyOnWriteArrayList<>();
    final List<String> authHeaders = new CopyOnWriteArrayList<>();
    final List<String> bodies = new CopyOnWriteArrayList<>();
    HttpServer server;
    GithubIssuesClient client;
    volatile String mode = "ok";

    @BeforeEach
    void start() throws IOException {
        // 独立适配器测试遵循宿主组合根的日志边界。
        org.springframework.boot.logging.LoggingSystem.get(getClass().getClassLoader()).setLogLevel(
                "io.modelcontextprotocol", org.springframework.boot.logging.LogLevel.OFF);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/test/issues", this::handle);
        server.start();
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/test/issues");
        client = new GithubIssuesClient(uri, true, () -> token, json);
    }

    @AfterEach
    void close() {
        client.close();
        server.stop(0);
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
            exchange.getResponseHeaders().set("Content-Type", "application/json");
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
        assertTrue(client.status().ready());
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
        assertFalse(json.writeValueAsString(client.status()).contains(token));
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
