package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.workbench.Workbench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkbenchApplicationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path directory;

    @Test
    void supportedApiReopensItsProjectsAndLeavesTheRetiredDatabaseUntouched() throws Exception {
        Path retired = directory.resolve("delveforge.db");
        try (var database = DriverManager.getConnection("jdbc:sqlite:" + retired);
                var sql = database.createStatement()) {
            sql.execute("CREATE TABLE user_data(value TEXT)");
            sql.execute("INSERT INTO user_data VALUES('original')");
        }
        byte[] historical = Files.readAllBytes(retired);
        String conversation;
        Path file;
        try (var client = HttpClient.newHttpClient(); var app = start(retired)) {
            URI base = base(app);
            assertEquals("UP", JSON.readTree(get(client, base, "/api/workbench/health").body()).path("status").asText());
            var catalog = get(client, base, "/api/workbench/models");
            assertEquals(8, JSON.readTree(catalog.body()).path("providers").size());
            assertFalse(catalog.body().contains("synthetic-test-secret"));
            String project = JSON.readTree(post(client, base, "/api/workbench/projects",
                    Map.of("name", "Current project")).body()).path("id").asText();
            conversation = JSON.readTree(post(client, base, "/api/workbench/projects/" + project + "/conversations",
                    Map.of("title", "Current conversation")).body()).path("id").asText();
            var projects = JSON.readTree(get(client, base, "/api/workbench/projects").body());
            file = Path.of(projects.get(0).path("workcopy").asText()).resolve("existing.txt");
            Files.writeString(file, "user file");
            var choice = Map.of("provider", "deepseek", "model", "deepseek-flash", "effort", "off");
            assertEquals(200, post(client, base, "/api/workbench/conversations/" + conversation + "/model", choice).statusCode());
            for (String path : new String[]{"/api/projects", "/api/evolution-plans", "/api/user-profiles"}) {
                assertEquals(404, get(client, base, path).statusCode(), path);
            }
        }
        try (var client = HttpClient.newHttpClient(); var restarted = start(retired)) {
            var feed = JSON.readTree(get(client, base(restarted), "/api/workbench/conversations/" + conversation).body());
            assertEquals("off", feed.at("/model/effort").asText());
            assertEquals("user file", Files.readString(file));
            assertArrayEquals(historical, Files.readAllBytes(retired));
        }
    }

    @Test
    @Timeout(25)
    void streamingThroughLocalMvcRestoresCommittedMessagesWithoutDispatch() throws Exception {
        Path retired = directory.resolve("old.db");
        String chat;
        String messageId;
        try (var client = HttpClient.newHttpClient(); var app = start(retired)) {
            var store = app.getBean(Workbench.class);
            String project = store.beginProject("P", null);
            store.projectResult(project, Files.createDirectories(directory.resolve("workbench/projects").resolve(project)).toString(), null);
            chat = store.conversation(project, "C");
            URI events = base(app).resolve("/api/workbench/conversations/" + chat + "/events");
            assertEquals(404, get(client, base(app), "/api/workbench/conversations/missing").statusCode());
            var missing = HttpRequest.newBuilder(base(app).resolve("/api/workbench/conversations/missing/events"))
                    .header("Accept", "text/event-stream").GET().build();
            assertEquals(404, client.send(missing, HttpResponse.BodyHandlers.discarding()).statusCode());
            var forbidden = HttpRequest.newBuilder(events).header("Origin", "http://p-123.localhost:5173").GET().build();
            assertEquals(403, client.send(forbidden, HttpResponse.BodyHandlers.discarding()).statusCode());
            try (var reader = openStream(client, events)) {
                assertEquals(0, frame(reader, "snapshot").path("messages").size());
                // 只持久化夹具，不经 Agent 分派，不调用提供方。
                var accepted = store.receive(chat, "R1", "T", 4);
                messageId = accepted.messageId();
                assertEquals(messageId, frame(reader, "update").at("/messages/0/messageId").asText());
                store.next(accepted.runId());
                var user = frame(reader, "update").at("/messages/0");
                assertEquals(messageId, user.path("messageId").asText());
                assertEquals("R1", user.path("requestId").asText());
                assertEquals("user", user.path("role").asText());
                store.assistant(accepted.runId(), new AgentProtocol.Reply("done", List.of(), 0L, null, "private-reason"));
                assertEquals("done", frame(reader, "update").at("/messages/0/text").asText());
            }
        }
        try (var client = HttpClient.newHttpClient(); var app = start(retired);
                var reader = openStream(client, base(app).resolve("/api/workbench/conversations/" + chat + "/events"))) {
            var view = frame(reader, "snapshot");
            assertEquals(2, view.path("messages").size());
            assertEquals(messageId, view.at("/messages/0/messageId").asText());
            assertEquals("COMPLETED", view.at("/runs/0/state").asText());
            assertEquals(0, view.at("/runs/0/requests").asInt());
            assertFalse(view.toString().contains("private-reason"));
        }
    }

    @Test
    void crossSiteNavigationReachesOnlyTheOAuthReturnWithoutExposingCallbackMaterial() throws Exception {
        try (var client = HttpClient.newHttpClient(); var app = start(directory.resolve("retired.db"))) {
            URI base = base(app);
            URI callback = base.resolve("/api/workbench/mcp/oauth/callback/fixture/" + "a".repeat(32)
                    + "?code=private-fixture-code");
            var request = HttpRequest.newBuilder(callback).header("Sec-Fetch-Site", "cross-site")
                    .header("Sec-Fetch-Mode", "navigate").GET().build();
            var rejected = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(303, rejected.statusCode());
            assertEquals("/api/workbench/mcp/oauth/result/failed", rejected.headers().firstValue("Location").orElseThrow());
            assertEquals("no-referrer", rejected.headers().firstValue("Referrer-Policy").orElseThrow());
            assertFalse(rejected.body().contains("private-fixture-code"));

            var crossSiteFetch = HttpRequest.newBuilder(callback).header("Sec-Fetch-Site", "cross-site")
                    .header("Sec-Fetch-Mode", "cors").GET().build();
            assertEquals(403, client.send(crossSiteFetch, HttpResponse.BodyHandlers.discarding()).statusCode());
            var crossSiteEdit = HttpRequest.newBuilder(base.resolve("/api/workbench/mcp/connections"))
                    .header("Sec-Fetch-Site", "cross-site").POST(HttpRequest.BodyPublishers.noBody()).build();
            assertEquals(403, client.send(crossSiteEdit, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @Test
    void removesInvalidLocalConfigurationThroughWorkbenchApi() throws Exception {
        Path root = Files.createDirectories(directory.resolve("workbench"));
        Files.writeString(root.resolve("mcp.json"), """
                {"mcpServers":{"broken":42,"disabled":{"enabled":false}}}
                """);
        try (var client = HttpClient.newHttpClient(); var app = start(directory.resolve("retired.db"))) {
            URI base = base(app);
            String revision = JSON.readTree(get(client, base, "/api/workbench/mcp").body()).get("configRevision").asText();
            String path = "/api/workbench/mcp/connections/broken/remove";
            assertEquals(409, post(client, base, path, Map.of("revision", "stale")).statusCode());
            assertEquals(204, post(client, base, path, Map.of("revision", revision)).statusCode());
            JsonNode current = JSON.readTree(root.resolve("mcp.json").toFile()).get("mcpServers");
            assertEquals(1, current.size());
            assertTrue(current.has("disabled"));
            assertEquals(409, post(client, base, path, Map.of("revision", revision)).statusCode());
        }
    }

    private static BufferedReader openStream(HttpClient client, URI events) throws Exception {
        var request = HttpRequest.newBuilder(events).header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(5)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());
        assertEquals("text/event-stream", response.headers().firstValue("Content-Type").orElse("").split(";")[0]);
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    private static JsonNode frame(BufferedReader reader, String event) throws Exception {
        assertEquals("event:" + event, reader.readLine());
        String data = reader.readLine();
        assertNotNull(data);
        assertEquals("", reader.readLine());
        return JSON.readTree(data.substring("data:".length()));
    }

    private ServletWebServerApplicationContext start(Path retired) {
        return (ServletWebServerApplicationContext) SpringApplication.run(WorkbenchApplication.class,
                "--server.port=0", "--delveforge.workbench.workspace=" + directory.resolve("workspace"),
                "--delveforge.workbench.directory=" + directory.resolve("workbench"),
                "--delveforge.persistence.database-file=" + retired, "--delveforge.ai.deepseek.api-key=synthetic-test-secret",
                "--logging.file.name=");
    }

    private static URI base(ServletWebServerApplicationContext app) {
        return URI.create("http://127.0.0.1:" + app.getWebServer().getPort());
    }

    private static HttpResponse<String> get(HttpClient client, URI base, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(base.resolve(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient client, URI base, String path, Map<String, String> body)
            throws Exception {
        return client.send(HttpRequest.newBuilder(base.resolve(path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
