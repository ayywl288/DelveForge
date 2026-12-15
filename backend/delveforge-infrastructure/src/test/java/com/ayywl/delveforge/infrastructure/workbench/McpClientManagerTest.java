package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.McpToolSelection;
import com.ayywl.delveforge.application.workbench.RemoteTools;
import com.ayywl.delveforge.application.workbench.RunCapabilities;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpClientManagerTest {
    private static final String TOKEN_REF = "DELVEFORGE_MCP_FIXTURE_KEY";
    private static final String TOKEN = "fixture-value-only-in-http";
    private static final String LONG_NAME = "library-reference-documentation-search-with-a-long-original-name";
    private static final Map<String, Object> SEARCH = Map.of("type", "object",
            "properties", Map.of("query", Map.of("type", "string", "x-mcp-header", "query")),
            "required", List.of("query"));
    private static final JsonNode ARGUMENTS = new ObjectMapper().createObjectNode().put("query", "documentation");

    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> credentials = new ConcurrentHashMap<>(Map.of(TOKEN_REF, TOKEN));
    private final Map<String, String> modes = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();
    private HttpServer server;
    private java.util.concurrent.ExecutorService workers;
    private McpClientManager client;

    @BeforeEach
    void start() throws IOException {
        org.springframework.boot.logging.LoggingSystem.get(getClass().getClassLoader()).setLogLevel(
                "io.modelcontextprotocol", org.springframework.boot.logging.LogLevel.OFF);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        workers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(workers);
        for (String id : List.of("left", "right", "replacement")) {
            server.createContext("/" + id, exchange -> respond(exchange, id));
        }
        server.start();
        client = new McpClientManager(root, false, McpConfiguration.GITHUB_ISSUES,
                credentials::get, json, Duration.ofSeconds(2));
        config("left", true);
    }

    @AfterEach
    void stop() {
        client.close();
        server.stop(0);
        workers.close();
    }

    private void config(String firstEndpoint, boolean enabled) throws IOException {
        var tools = List.of("search-docs", "search.docs", LONG_NAME, "Lookup", "broken", "unclassified");
        var policies = Map.of("search-docs", "ALLOW", "search.docs", "ALLOW", LONG_NAME, "ALLOW", "Lookup", "ALLOW",
                "broken", "ALLOW");
        var first = Map.of("enabled", enabled, "transport", "streamable-http", "url", url(firstEndpoint),
                "allowLoopbackHttp", true, "allowedTools", tools, "toolPolicies", policies,
                "credentialHeaders", Map.of("X-Fixture-Key", TOKEN_REF),
                "argumentConstraints", Map.of("search-docs", Map.of("query", List.of("documentation"))));
        var second = Map.of("enabled", true, "transport", "streamable-http", "url", url("right"),
                "allowLoopbackHttp", true, "allowedTools", List.of("search-docs"),
                "toolPolicies", Map.of("search-docs", "ALLOW"));
        json.writeValue(root.resolve("mcp.json").toFile(), Map.of("mcpServers", Map.of("server-a", first, "server_a", second)));
    }

    private String url(String endpoint) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/" + endpoint;
    }

    @Test
    void sameAndNormalizedNamesRouteIndependentlyAndUnsupportedToolsAreIsolated() throws Exception {
        var snapshot = client.snapshot();
        assertEquals(5, snapshot.tools().size());
        assertEquals(5, snapshot.tools().stream().map(tool -> tool.definition().name()).distinct().count());
        assertTrue(snapshot.tools().stream().allMatch(tool -> tool.definition().name().matches("[A-Za-z0-9_-]{1,64}")));
        assertTrue(snapshot.diagnostics().stream().anyMatch(issue -> issue.id().equals("mcp:server-a/broken")));
        assertTrue(snapshot.diagnostics().stream().anyMatch(issue -> issue.id().equals("mcp:server-a/unclassified")));
        assertEquals(snapshot.tools(), client.discover());

        var left = search(snapshot.tools(), "server-a");
        var right = search(snapshot.tools(), "server_a");
        assertNotEquals(left.definition().name(), right.definition().name());
        var firstResult = client.execute(left, ARGUMENTS);
        assertEquals("left/search-docs", firstResult.get("text"));
        assertEquals("[已隐藏]", ((JsonNode) firstResult.get("structuredContent")).path("header").asText());
        assertEquals("right/search-docs", client.execute(right, ARGUMENTS).get("text"));
        assertFalse(json.writeValueAsString(snapshot).contains(TOKEN));
        assertFalse(json.writeValueAsString(client.status()).contains(TOKEN));
        assertFalse(json.writeValueAsString(firstResult).contains(TOKEN));
        assertThrows(WorkbenchRejection.class, () -> client.execute(left, json.createObjectNode().put("query", "other")));
        assertEquals(1, calls.get("left").get());
        assertEquals(1, calls.get("right").get());
    }

    @Test
    void authFailureTimeoutAndInvalidConfigDoNotHideHealthyConnection() throws Exception {
        modes.put("left", "unauthorized");
        var first = client.snapshot();
        assertEquals(Set.of("server_a"), first.tools().stream().map(RemoteTool::server).collect(Collectors.toSet()));
        assertTrue(first.diagnostics().stream().anyMatch(issue -> issue.detail().contains("认证")));
        assertEquals("right/search-docs", client.execute(first.tools().getFirst(), ARGUMENTS).get("text"));

        modes.remove("left");
        modes.put("right", "timeout");
        var second = client.snapshot();
        assertEquals(Set.of("server-a"), second.tools().stream().map(RemoteTool::server).collect(Collectors.toSet()));
        assertTrue(second.diagnostics().stream().anyMatch(issue -> issue.id().equals("mcp:server_a")));
        assertEquals("left/search-docs", client.execute(search(second.tools(), "server-a"), ARGUMENTS).get("text"));

        var document = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(root.resolve("mcp.json").toFile());
        var servers = (com.fasterxml.jackson.databind.node.ObjectNode) document.path("mcpServers");
        servers.putObject("invalid").put("enabled", true).put("transport", "stdio");
        modes.remove("right");
        json.writeValue(root.resolve("mcp.json").toFile(), document);
        assertEquals(5, client.discover().size());
    }

    @Test
    void timedOutCatalogueDoesNotLeakOldDefinitionsOrHideHealthyPeers() {
        var original = client.discover();
        var selection = new McpToolSelection((messages, tools) -> tools.size() * 100L, 12000);
        var frozen = selection.initial(new RunCapabilities("", List.of(), original));
        assertTrue(frozen.fixedMcp());
        assertEquals(original, frozen.remoteTools());
        assertTrue(frozen.searchable());
        modes.put("right", "timeout");
        var timedOut = McpToolSelection.inspect(frozen, client, true);
        assertEquals(Map.of("server_a", RemoteTools.CatalogueIssue.TIMEOUT), timedOut.issues());
        assertEquals(original.stream().filter(tool -> tool.server().equals("server-a")).toList(), timedOut.tools());
        modes.remove("right");
        assertEquals(original, McpToolSelection.current(frozen, client, false));
        credentials.put(TOKEN_REF, "another-fixture-credential");
        var changed = McpToolSelection.inspect(frozen, client, false);
        assertEquals(Map.of("server-a", RemoteTools.CatalogueIssue.CHANGED), changed.issues());
        assertEquals(List.of(search(original, "server_a")), changed.tools());
    }

    @Test
    void repeatedCursorRejectsPartialCatalogueAndOldCredentialsOrEndpointCannotSupplyHits() throws Exception {
        var original = client.discover();
        var selection = new McpToolSelection((messages, tools) -> tools.size() * 100L, 1200);
        var frozen = selection.initial(new RunCapabilities("", List.of(), original));
        var healthy = List.of(search(original, "server_a"));
        modes.put("left", "repeat");
        assertEquals(healthy, McpToolSelection.current(frozen, client, true));
        assertEquals(healthy, McpToolSelection.current(frozen, client, false));
        modes.remove("left");
        assertEquals(original, McpToolSelection.current(frozen, client, false));
        credentials.put(TOKEN_REF, "another-fixture-credential");
        assertEquals(healthy, McpToolSelection.current(frozen, client, false));
        assertThrows(WorkbenchRejection.class, () -> client.execute(search(original, "server-a"), ARGUMENTS));
        credentials.put(TOKEN_REF, TOKEN);
        config("replacement", true);
        assertEquals(healthy, McpToolSelection.current(frozen, client, false));
        assertTrue(calls.isEmpty());
    }

    @Test
    void frozenRouteCannotMoveAndCredentialRemovalStopsNetworkDispatch() throws Exception {
        var frozen = search(client.discover(), "server-a");
        credentials.clear();
        int before = requests.get("left").get();
        assertThrows(WorkbenchRejection.class, () -> client.execute(frozen, ARGUMENTS));
        assertEquals(before, requests.get("left").get());
        credentials.put(TOKEN_REF, TOKEN);

        config("replacement", true);
        assertThrows(WorkbenchRejection.class, () -> client.execute(frozen, ARGUMENTS));
        assertFalse(requests.containsKey("replacement"));
        var newer = search(client.discover(), "server-a");
        assertEquals(frozen.definition().name(), newer.definition().name());
        assertNotEquals(frozen.revision(), newer.revision());
        assertEquals("replacement/search-docs", client.execute(newer, ARGUMENTS).get("text"));
        config("replacement", false);
        assertThrows(WorkbenchRejection.class, () -> client.execute(newer, ARGUMENTS));
        assertEquals(1, calls.get("replacement").get());
    }

    @Test
    void redirectsDoNotForwardSecretsAndUnsupportedContentFailsExplicitly() {
        modes.put("left", "redirect");
        assertEquals(List.of("server_a"), client.discover().stream().map(RemoteTool::server).toList());
        assertFalse(requests.containsKey("replacement"));
        modes.put("left", "binary");
        var tool = search(client.discover(), "server-a");
        assertTrue(assertThrows(WorkbenchRejection.class, () -> client.execute(tool, ARGUMENTS))
                .getMessage().contains("非文本"));
    }

    private static RemoteTool search(List<RemoteTool> tools, String server) {
        return tools.stream().filter(tool -> tool.server().equals(server) && tool.name().equals("search-docs"))
                .findFirst().orElseThrow();
    }

    private void respond(HttpExchange exchange, String id) throws IOException {
        try (exchange) {
            requests.computeIfAbsent(id, ignored -> new AtomicInteger()).incrementAndGet();
            String mode = modes.getOrDefault(id, "");
            if (mode.equals("unauthorized")) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            if (mode.equals("redirect")) {
                exchange.getResponseHeaders().set("Location", url("replacement"));
                exchange.sendResponseHeaders(307, -1);
                return;
            }
            if (!exchange.getRequestMethod().equals("POST")) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode request = json.readTree(exchange.getRequestBody());
            String method = request.path("method").asText();
            if (!request.has("id") || mode.equals("timeout") && method.equals("tools/list")) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            Object result = switch (method) {
                case "initialize" -> Map.of("protocolVersion", request.at("/params/protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", id, "version", "1"));
                case "tools/list" -> mode.equals("repeat")
                        ? Map.of("tools", List.of(tool("search-docs", SEARCH)), "nextCursor", "same")
                        : Map.of("tools", List.of(tool("search-docs", SEARCH), tool("search.docs", SEARCH),
                        tool(LONG_NAME, SEARCH), tool("Lookup", SEARCH), tool("unclassified", SEARCH),
                        tool("broken", Map.of("type", "object", "properties", Map.of("data", Map.of("$ref", "#/data"))))));
                case "tools/call" -> {
                    calls.computeIfAbsent(id, ignored -> new AtomicInteger()).incrementAndGet();
                    var text = id + "/" + request.at("/params/name").asText();
                    var content = mode.equals("binary") ? Map.of("type", "image", "data", "AA==", "mimeType", "image/png")
                            : Map.of("type", "text", "text", text);
                    String header = exchange.getRequestHeaders().getFirst("X-Fixture-Key");
                    yield Map.of("content", List.of(content),
                            "structuredContent", Map.of("header", header == null ? "" : header));
                }
                default -> throw new IllegalStateException("Unexpected fixture method " + method);
            };
            byte[] body = json.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static Map<String, Object> tool(String name, Map<String, Object> schema) {
        return Map.of("name", name, "description", "Fixture description " + TOKEN, "inputSchema", schema);
    }
}
