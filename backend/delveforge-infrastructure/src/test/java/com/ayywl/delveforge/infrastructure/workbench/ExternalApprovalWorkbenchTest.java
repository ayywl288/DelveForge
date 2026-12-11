package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentContextBudget;
import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.workbench.ConversationAgent;
import com.ayywl.delveforge.application.workbench.ExternalAction;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchModels;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.domain.workbench.RunState;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExternalApprovalWorkbenchTest {
    private static final String HEAD = "a".repeat(40);
    private static final String NEW_HEAD = "c".repeat(40);
    private static final String BASE = "b".repeat(40);
    private static final String TOOL = "merge_pull_request";
    private static final List<String> TARGET = List.of("owner", "repo", "pullNumber");
    private static final Map<String, Object> STRING = Map.of("type", "string");

    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger writes = new AtomicInteger();
    private final AtomicInteger staleRejections = new AtomicInteger();
    private HttpServer server;
    private ExecutorService workers;
    private McpClientManager mcp;
    private SQLiteDataSource database;
    private SqliteWorkbench store;
    private ConversationAgent agent;
    private String project;
    private String chat;
    private volatile String head = HEAD;
    private volatile String baseline = BASE;
    private volatile String checkResult = "success";
    private volatile String checkHead;
    private volatile boolean changeHeadDuringChecks;
    private volatile boolean changeHeadAtDispatch;
    private volatile boolean loseWriteReply;
    private volatile boolean unconfirmedWriteReply;
    private volatile boolean merged;
    private volatile JsonNode dispatched;
    private volatile CountDownLatch writeGate = new CountDownLatch(0);

    @BeforeEach
    void setup() throws IOException {
        org.springframework.boot.logging.LoggingSystem.get(getClass().getClassLoader()).setLogLevel(
                "io.modelcontextprotocol", org.springframework.boot.logging.LogLevel.OFF);
        workers = Executors.newVirtualThreadPerTaskExecutor();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/mcp", this::respond);
        server.start();
        configure(true);

        var config = new SQLiteConfig();
        config.setBusyTimeout(5000);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        database = new SQLiteDataSource(config);
        database.setUrl("jdbc:sqlite:" + root.resolve("control.db"));
        // 从上一版实际迁移，再以上一版已配置的项目开始任务。
        Flyway.configure().dataSource(database).locations("classpath:db/workbench").target("12").load().migrate();
        var previous = new SqliteWorkbench(database, json);
        project = previous.beginProject("fixture", null);
        Path copy = Files.createDirectories(root.resolve("projects").resolve(project));
        previous.projectResult(project, copy.toString(), null);
        chat = previous.conversation(project, "approval validation");
        Flyway.configure().dataSource(database).locations("classpath:db/workbench").load().migrate();

        var models = mock(WorkbenchModels.class);
        var choice = new WorkbenchModels.Choice("fixture", "local", "off");
        var frozen = new WorkbenchModels.Frozen(choice, "fixture", "", "", "fixture",
                new AgentContextBudget(32_000, 2000, .9), "fixture");
        when(models.initialChoice()).thenReturn(choice);
        when(models.freeze(choice)).thenReturn(frozen);
        when(models.bind(frozen)).thenReturn(new WorkbenchModels.Binding((history, tools) -> {
            if (history.getLast().role().equals("user") && history.getLast().text().equals("merge!")) {
                var definition = tools.stream().filter(tool -> tool.name().contains(TOOL)).findFirst();
                if (definition.isPresent()) {
                    return new AgentProtocol.Reply("", List.of(new AgentProtocol.ToolCall("propose",
                            definition.get().name(), arguments().toString())), 1L);
                }
            }
            return new AgentProtocol.Reply("Fixture recorded the result", List.of(), 1L);
        }, (messages, tools) -> 120));
        mcp = new McpClientManager(root, false, McpConfiguration.GITHUB_ISSUES,
                name -> "DELVEFORGE_CREDENTIAL_MASTER_KEY".equals(name) ? McpOAuthFixture.MASTER : null,
                json, Duration.ofSeconds(2), database, Clock.systemUTC());
        store = new SqliteWorkbench(database, json, 2, models, new WorkbenchSkills(root), mcp);
        agent = new ConversationAgent(store, new ProjectWorkcopies(root.resolve("projects")),
                new WorkbenchIntegrationTest.Guest(), models, json, 12, mcp);
    }

    @AfterEach
    void cleanup() {
        agent.close();
        mcp.close();
        server.stop(0);
        workers.close();
    }

    private void configure(boolean verified) throws IOException {
        var guard = Map.of(
                "expectedHeadArgument", "expectedHeadSha", "atomicExpectedHeadVerified", verified,
                "revision", readProbe("get"), "diff", readProbe("get_diff"), "checks", readProbe("get_checks"),
                "headPointer", "/head/sha", "baselinePointer", "/base/sha", "successPointer", "/merged",
                "checkFields", Map.of("itemsPointer", "/checks", "countPointer", "/total",
                        "namePointer", "/name", "headPointer", "/head", "resultPointer", "/conclusion",
                        "requiredNames", List.of("tests")));
        var connection = Map.of("enabled", true, "transport", "streamable-http", "allowLoopbackHttp", true,
                "url", "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                "allowedTools", List.of("review_item", TOOL),
                "toolPolicies", Map.of("review_item", "ALLOW", TOOL, "REQUIRE_APPROVAL"),
                "approvals", Map.of(TOOL, Map.of("targetArguments", TARGET, "versionGuard", guard)));
        json.writeValue(root.resolve("mcp.json").toFile(), Map.of("mcpServers", Map.of("fixture", connection)));
    }

    private static Map<String, Object> readProbe(String method) {
        return Map.of("tool", "review_item", "arguments", Map.of("method", method));
    }

    private com.fasterxml.jackson.databind.node.ObjectNode arguments() {
        return json.createObjectNode().put("owner", "fixture").put("repo", "test").put("pullNumber", 7)
                .put("expectedHeadSha", HEAD).put("merge_method", "squash");
    }

    @Test
    void proposalAndOperatorRejectionNeverSendWrite() throws Exception {
        String run = submit();
        Workbench.Call call = awaiting(run);
        assertEquals(0, writes.get());
        assertThrows(WorkbenchRejection.class,
                () -> agent.approveForSession(chat, call.id(), UUID.randomUUID().toString()));
        assertThrows(WorkbenchRejection.class, () -> agent.start(chat));
        String another = store.conversation(project, "different scope");
        assertThrows(WorkbenchRejection.class, () -> agent.decideApproval(another, call.id(), true));
        assertEquals(ExternalAction.State.REJECTED, agent.decideApproval(chat, call.id(), false));
        finished(run);
        assertEquals(0, writes.get());
        assertEquals(ExternalAction.State.REJECTED, state(call));
        assertThrows(WorkbenchRejection.class, () -> agent.decideApproval(chat, call.id(), true));
    }

    @Test
    void simultaneousApprovalCanOnlySendExactOperationOnce() throws Exception {
        String run = submit();
        Workbench.Call call = awaiting(run);
        var approval = store.approval(call).orElseThrow();
        assertEquals(HEAD, approval.action().review().head());
        assertEquals(BASE, approval.action().review().baseline());
        assertEquals(List.of("tests"), approval.action().review().checks());
        var route = store.capabilities(run).remoteTools().stream().filter(tool -> tool.name().equals(TOOL))
                .findFirst().orElseThrow();
        assertThrows(WorkbenchRejection.class, () -> mcp.execute(route, arguments()));
        assertThrows(WorkbenchRejection.class,
                () -> mcp.executeApproved(route, arguments().put("merge_method", "merge"), approval.action()));

        var start = new CountDownLatch(1);
        try (var approvers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<Boolean>> responses = java.util.stream.IntStream.range(0, 2)
                    .mapToObj(attempt -> approvers.submit(() -> {
                        start.await();
                        try {
                            return agent.decideApproval(chat, call.id(), true) == ExternalAction.State.APPROVED;
                        } catch (WorkbenchRejection duplicate) {
                            return false;
                        }
                    })).toList();
            start.countDown();
            int accepted = 0;
            for (var response : responses) {
                if (response.get(5, TimeUnit.SECONDS)) {
                    accepted++;
                }
            }
            assertEquals(1, accepted);
        }
        finished(run);
        assertEquals(ExternalAction.State.SUCCEEDED, state(call));
        assertTrue(merged);
        assertEquals(1, writes.get());
        assertEquals(arguments(), dispatched);
    }

    @Test
    void changedHeadOrBaselineAndCheckStateInvalidateApprovalBeforeNetworkWrite() throws Exception {
        for (String changes : List.of("head-before", "head-during", "base-before", "failed-check")) {
            head = HEAD;
            baseline = BASE;
            checkResult = "success";
            changeHeadDuringChecks = false;
            String run = submit();
            var call = awaiting(run);
            switch (changes) {
                case "head-before" -> head = NEW_HEAD;
                case "head-during" -> changeHeadDuringChecks = true;
                case "base-before" -> baseline = "d".repeat(40);
                case "failed-check" -> checkResult = "failure";
                default -> throw new AssertionError(changes);
            }
            agent.decideApproval(chat, call.id(), true);
            finished(run);
            assertEquals(ExternalAction.State.STALE, state(call), changes);
        }
        assertEquals(0, writes.get());
    }

    @Test
    void staleShaAtTheDeterministicServerCannotMergeDifferentHead() throws Exception {
        String run = submit();
        Workbench.Call call = awaiting(run);
        changeHeadAtDispatch = true;
        agent.decideApproval(chat, call.id(), true);
        finished(run);
        assertEquals(1, writes.get());
        assertEquals(1, staleRejections.get());
        assertEquals(HEAD, dispatched.path("expectedHeadSha").asText());
        assertFalse(merged);
    }

    @Test
    void lostWriteStaysLockedUntilUserRecordsExecutedAndKeepsOriginalReceipt() throws Exception {
        String run = submit();
        Workbench.Call call = awaiting(run);
        loseWriteReply = true;
        agent.decideApproval(chat, call.id(), true);
        finished(run);
        assertEquals(ExternalAction.State.UNKNOWN, state(call));
        assertTrue(merged);
        var restored = new SqliteWorkbench(database, json);
        assertEquals(List.of(store.approval(call).orElseThrow()), restored.unresolvedApprovals(chat));
        String other = store.conversation(project, "another conversation");
        assertTrue(restored.unresolvedApprovals(other).isEmpty());
        assertThrows(WorkbenchRejection.class,
                () -> restored.resolveUnknownApproval(other, call.id(), ExternalAction.Outcome.EXECUTED));
        assertThrows(WorkbenchRejection.class, () -> restored.resolveUnknownApproval(chat, call.id(), null));

        String retry = submit();
        finished(retry);
        assertTrue(store.pendingApproval(chat).isEmpty());
        assertEquals(1, writes.get());

        var jdbc = new JdbcTemplate(database);
        String outcomeBefore = jdbc.queryForObject("SELECT result FROM invocation WHERE id=?", String.class, call.id());
        try (var repeats = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = repeats.submit(() -> store.resolveUnknownApproval(chat, call.id(), ExternalAction.Outcome.EXECUTED));
            var second = repeats.submit(() -> store.resolveUnknownApproval(chat, call.id(), ExternalAction.Outcome.EXECUTED));
            var recorded = first.get(5, TimeUnit.SECONDS);
            assertEquals(ExternalAction.Outcome.EXECUTED, recorded.outcome());
            assertEquals(recorded, second.get(5, TimeUnit.SECONDS));
            assertEquals(recorded, restored.resolveUnknownApproval(chat, call.id(), ExternalAction.Outcome.EXECUTED));
        }
        assertThrows(WorkbenchRejection.class,
                () -> restored.resolveUnknownApproval(chat, call.id(), ExternalAction.Outcome.NOT_EXECUTED));
        assertEquals(outcomeBefore, jdbc.queryForObject("SELECT result FROM invocation WHERE id=?", String.class, call.id()));
        assertEquals(ExternalAction.State.UNKNOWN, state(call));
        assertTrue(restored.unresolvedApprovals(chat).isEmpty());
        assertTrue(store.pendingApproval(chat).isEmpty());
        assertThrows(WorkbenchRejection.class, () -> agent.decideApproval(chat, call.id(), true));
        assertEquals(1, writes.get());
    }

    @Test
    void confirmedNotExecutedRequiresNewCallAndNewApproval() throws Exception {
        String run = submit();
        Workbench.Call call = awaiting(run);
        unconfirmedWriteReply = true;
        agent.decideApproval(chat, call.id(), true);
        finished(run);
        assertEquals(ExternalAction.State.UNKNOWN, state(call));
        assertFalse(merged);
        assertEquals(1, writes.get());

        var resolution = store.resolveUnknownApproval(chat, call.id(), ExternalAction.Outcome.NOT_EXECUTED);
        assertEquals(ExternalAction.Outcome.NOT_EXECUTED, resolution.outcome());
        assertTrue(store.unresolvedApprovals(chat).isEmpty());
        assertEquals(1, writes.get());

        unconfirmedWriteReply = false;
        String next = submit();
        var fresh = awaiting(next);
        assertNotEquals(call.id(), fresh.id());
        assertThrows(WorkbenchRejection.class, () -> agent.decideApproval(chat, call.id(), true));
        assertEquals(1, writes.get());
        agent.decideApproval(chat, fresh.id(), true);
        finished(next);
        assertEquals(ExternalAction.State.UNKNOWN, state(call));
        assertEquals(ExternalAction.State.SUCCEEDED, state(fresh));
        assertTrue(merged);
        assertEquals(2, writes.get());
    }

    @Test
    void inFlightActionCannotBeResolved() throws Exception {
        String run = submit();
        var call = awaiting(run);
        writeGate = new CountDownLatch(1);
        try {
            agent.decideApproval(chat, call.id(), true);
            await(() -> state(call) == ExternalAction.State.EXECUTING && writes.get() == 1);
            assertTrue(store.unresolvedApprovals(chat).isEmpty());
            assertThrows(WorkbenchRejection.class,
                    () -> store.resolveUnknownApproval(chat, call.id(), ExternalAction.Outcome.NOT_EXECUTED));
        } finally {
            writeGate.countDown();
        }
        finished(run);
        assertEquals(ExternalAction.State.SUCCEEDED, state(call));
        assertEquals(1, writes.get());
    }

    @Test
    void inputCorrectionAndStoppingWhileWaitingInvalidateWithoutDispatch() throws Exception {
        String first = submit();
        var corrected = awaiting(first);
        assertEquals(first, agent.receive(chat, "correction", "Do not merge").runId());
        assertEquals(ExternalAction.State.STALE, state(corrected));
        assertThrows(WorkbenchRejection.class, () -> agent.decideApproval(chat, corrected.id(), true));
        agent.start(chat);
        finished(first);
        String second = submit();
        var stopped = awaiting(second);
        agent.stop(second);
        assertEquals(RunState.STOPPED, store.run(second).state());
        assertEquals(ExternalAction.State.STALE, state(stopped));
        assertEquals(0, writes.get());
    }

    @Test
    void missingOrForeignChecksAndUnverifiedAtomicEndpointNeverAskForApproval() throws Exception {
        checkResult = "missing";
        finished(submit());
        checkResult = "success";
        checkHead = NEW_HEAD;
        finished(submit());
        checkHead = null;
        configure(false);
        assertTrue(mcp.discover().stream().noneMatch(tool -> tool.name().equals(TOOL)));
        finished(submit());
        assertTrue(store.pendingApproval(chat).isEmpty());
        assertEquals(0, writes.get());
    }

    @Test
    void oauthReauthorizationInvalidatesPendingApprovalAndPreservesUnknownWithoutReplay() throws Exception {
        try (var oauth = new McpOAuthFixture()) {
            var connection = oauth.tenant("fixture", true);
            json.writeValue(root.resolve("mcp.json").toFile(), Map.of("mcpServers", Map.of("fixture", connection.connection())));
            authorize(connection);
            String pending = submit();
            var obsolete = awaiting(pending);
            String before = store.approval(obsolete).orElseThrow().action().revision();

            authorize(connection);
            agent.decideApproval(chat, obsolete.id(), true);
            finished(pending);
            assertEquals(ExternalAction.State.STALE, state(obsolete));
            assertEquals(0, connection.writes.get());

            String run = submit();
            var write = awaiting(run);
            assertNotEquals(before, store.approval(write).orElseThrow().action().revision());
            connection.lostWrite = true;
            agent.decideApproval(chat, write.id(), true);
            finished(run);
            assertEquals(1, connection.writes.get());
            assertEquals(ExternalAction.State.UNKNOWN, state(write));
            var original = store.approval(write).orElseThrow();
            var jdbc = new JdbcTemplate(database);
            String receipt = jdbc.queryForObject("SELECT result FROM invocation WHERE id=?", String.class, write.id());
            assertFalse(receipt.contains(connection.accessToken));
            assertFalse(receipt.contains(connection.refreshToken));

            mcp.disconnect("fixture", oauthRevision());
            authorize(connection);
            agent.startup();
            finished(submit());
            assertEquals(List.of(original), store.unresolvedApprovals(chat));
            assertEquals(1, connection.writes.get());
            assertEquals(ExternalAction.Outcome.EXECUTED,
                    store.resolveUnknownApproval(chat, write.id(), ExternalAction.Outcome.EXECUTED).outcome());
            assertEquals(original, store.approval(write).orElseThrow());
            assertEquals(receipt, jdbc.queryForObject("SELECT result FROM invocation WHERE id=?", String.class, write.id()));
            assertEquals(1, connection.writes.get());
        }
    }

    @Test
    void sessionApprovalIsConversationAndBrowserSpecificAndRevokeRestoresPrompt() throws Exception {
        try (var oauth = new McpOAuthFixture()) {
            var connection = oauth.tenant("fixture", true);
            var config = new java.util.LinkedHashMap<>(connection.connection());
            config.put("discoverTools", true);
            config.remove("approvals");
            config.put("toolPolicies", Map.of(McpOAuthFixture.READ, "ALLOW"));
            json.writeValue(root.resolve("mcp.json").toFile(), Map.of("mcpServers", Map.of("fixture", config)));
            authorize(connection);
            String client = UUID.randomUUID().toString();
            String other = UUID.randomUUID().toString();
            String run = submit(chat, client);
            var first = awaiting(run);
            assertEquals(0, connection.writes.get());
            assertTrue(store.canApproveForSession(chat, store.approval(first).orElseThrow(), client));
            assertThrows(WorkbenchRejection.class, () -> agent.approveForSession(chat, first.id(), other));
            assertEquals(ExternalAction.State.APPROVED, agent.approveForSession(chat, first.id(), client));
            finished(run);
            assertEquals(ExternalAction.State.SUCCEEDED, state(first));
            assertEquals(1, connection.writes.get());
            assertEquals(2, store.sessionApprovals(chat, client).getFirst().toolCount());
            assertTrue(store.sessionApprovals(chat, other).isEmpty());

            finished(submit(chat, client));
            assertEquals(2, connection.writes.get());
            String separateBrowser = submit(chat, other);
            agent.decideApproval(chat, awaiting(separateBrowser).id(), false);
            finished(separateBrowser);
            String otherConversation = store.conversation(project, "另一个对话");
            String separateConversation = submit(otherConversation, client);
            await(() -> store.pendingApproval(otherConversation).isPresent());
            var outside = store.pendingApproval(otherConversation).orElseThrow();
            agent.decideApproval(otherConversation, outside.callId(), false);
            finished(separateConversation);
            assertEquals(2, connection.writes.get());

            store.revokeSessionApproval(chat, client, "fixture");
            String revoked = submit(chat, client);
            var pending = awaiting(revoked);
            agent.decideApproval(chat, pending.id(), false);
            finished(revoked);
            assertEquals(2, connection.writes.get());
        }
    }

    @Test
    void unknownSessionWriteBlocksAutomaticRepeat() throws Exception {
        try (var oauth = new McpOAuthFixture()) {
            var connection = oauth.tenant("fixture", true);
            var config = new java.util.LinkedHashMap<>(connection.connection());
            config.remove("approvals");
            config.put("toolPolicies", Map.of(McpOAuthFixture.READ, "ALLOW", TOOL, "ASK"));
            json.writeValue(root.resolve("mcp.json").toFile(), Map.of("mcpServers", Map.of("fixture", config)));
            authorize(connection);
            String client = UUID.randomUUID().toString();
            String run = submit(chat, client);
            var first = awaiting(run);
            connection.lostWrite = true;
            agent.approveForSession(chat, first.id(), client);
            finished(run);
            assertEquals(ExternalAction.State.UNKNOWN, state(first));
            String revision = mcp.status().configRevision();
            assertThrows(WorkbenchRejection.class, () -> mcp.removeConnection("fixture", revision));
            finished(submit(chat, client));
            assertEquals(1, connection.writes.get());
            assertEquals(first.id(), store.unresolvedApprovals(chat).getFirst().callId());
        }
    }

    private String submit(String conversation, String client) {
        return agent.receive(conversation, UUID.randomUUID().toString(), "merge!", null, List.of(), client).runId();
    }

    private void authorize(McpOAuthFixture.Tenant tenant) {
        var callback = tenant.consent(mcp.authorize("fixture", oauthRevision(), 43876));
        assertTrue(callback.finish(mcp, "fixture"));
    }

    private String oauthRevision() {
        return mcp.status().servers().stream().filter(server -> "fixture".equals(server.id()))
                .findFirst().orElseThrow().revision();
    }

    private String submit() {
        return agent.receive(chat, UUID.randomUUID().toString(), "merge!").runId();
    }

    private Workbench.Call awaiting(String run) throws InterruptedException {
        await(() -> store.run(run).state() == RunState.PAUSED);
        var call = store.pending(run).getFirst();
        assertEquals(ExternalAction.State.PENDING, state(call));
        assertEquals(call.id(), store.pendingApproval(chat).orElseThrow().callId());
        return call;
    }

    private ExternalAction.State state(Workbench.Call call) {
        return store.approval(call).orElseThrow().state();
    }

    private void finished(String run) throws InterruptedException {
        await(() -> store.run(run).state() == RunState.COMPLETED);
        assertTrue(store.pending(run).isEmpty());
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "fixture Run failed to reach expected state");
            Thread.sleep(15);
        }
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("POST")) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode request = json.readTree(exchange.getRequestBody());
            if (!request.has("id")) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            String method = request.path("method").asText();
            JsonNode args = request.at("/params/arguments");
            Object result = switch (method) {
                case "initialize" -> Map.of("protocolVersion", request.at("/params/protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "fixture", "version", "1"));
                case "tools/list" -> Map.of("tools", List.of(
                        Map.of("name", "review_item", "inputSchema", schema("method", STRING)),
                        Map.of("name", TOOL, "inputSchema", schema("expectedHeadSha", STRING, "merge_method", STRING))));
                case "tools/call" -> request.at("/params/name").asText().equals(TOOL) ? write(args) : read(args);
                default -> throw new AssertionError(method);
            };
            if (result == null) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            assertNotNull(request.get("id"));
            byte[] response = json.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    private static Map<String, Object> schema(String key, Map<String, Object> field) {
        return schema(key, field, null, null);
    }

    private static Map<String, Object> schema(String key, Map<String, Object> field,
            String otherKey, Map<String, Object> other) {
        var properties = new java.util.LinkedHashMap<String, Object>();
        properties.put("owner", STRING);
        properties.put("repo", STRING);
        properties.put("pullNumber", Map.of("type", "integer"));
        properties.put(key, field);
        if (otherKey != null) {
            properties.put(otherKey, other);
        }
        return Map.of("type", "object", "properties", properties, "required", TARGET);
    }

    private Object read(JsonNode args) {
        var data = switch (args.path("method").asText()) {
            case "get" -> Map.of("head", Map.of("sha", head), "base", Map.of("sha", baseline));
            case "get_diff" -> Map.of("diff", "fixture diff");
            case "get_checks" -> checks();
            default -> throw new AssertionError("Unexpected fixture review selector");
        };
        return Map.of("content", List.of(), "structuredContent", data);
    }

    private Map<String, Object> checks() {
        String checkedHead = checkHead == null ? head : checkHead;
        if (changeHeadDuringChecks) {
            head = NEW_HEAD;
        }
        if (checkResult.equals("missing")) {
            return Map.of("total", 0, "checks", List.of());
        }
        return Map.of("total", 1, "checks", List.of(Map.of("name", "tests", "head", checkedHead,
                "conclusion", checkResult)));
    }

    private Object write(JsonNode args) throws IOException {
        writes.incrementAndGet();
        try {
            if (!writeGate.await(5, TimeUnit.SECONDS)) {
                throw new IOException("Fixture did not release the write");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Fixture write was interrupted", interrupted);
        }
        dispatched = args;
        if (changeHeadAtDispatch) {
            head = NEW_HEAD;
        }
        if (!head.equals(args.path("expectedHeadSha").asText())) {
            staleRejections.incrementAndGet();
            return Map.of("isError", true, "content", List.of(Map.of("type", "text", "text", "stale expected SHA")));
        }
        merged = !unconfirmedWriteReply;
        return loseWriteReply ? null : Map.of("content", List.of(), "structuredContent", Map.of("merged", merged));
    }
}
