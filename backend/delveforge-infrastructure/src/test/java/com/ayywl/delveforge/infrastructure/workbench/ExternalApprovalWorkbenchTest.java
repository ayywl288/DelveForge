package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentContextBudget;
import com.ayywl.delveforge.application.agent.AgentModelPort;
import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.workbench.ConversationAgent;
import com.ayywl.delveforge.application.workbench.ExternalAction;
import com.ayywl.delveforge.application.workbench.RemoteTools;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchModels;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.domain.workbench.RunState;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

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
    private WorkbenchModels models;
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
    private volatile String proposalArguments;
    private volatile AgentModelPort catalogueModel;
    private volatile boolean revisedSchema;
    private volatile McpConfiguration.FileReplacement fileReplacement = McpConfiguration::atomicReplace;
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

        models = mock(WorkbenchModels.class);
        var choice = new WorkbenchModels.Choice("fixture", "local", "off");
        var frozen = new WorkbenchModels.Frozen(choice, "fixture", "", "", "fixture",
                new AgentContextBudget(32_000, 2000, .9), "fixture");
        when(models.initialChoice()).thenReturn(choice);
        when(models.freeze(choice)).thenReturn(frozen);
        AgentModelPort approvalModel = (history, tools) -> {
            if (history.getLast().role().equals("user") && history.getLast().text().equals("merge!")) {
                var available = new java.util.ArrayList<AgentProtocol.ToolSpec>();
                for (var message : history) {
                    if (message.text().startsWith("本任务 MCP 服务")) {
                        try {
                            for (var item : json.readTree(message.text().split("当前定义：", 2)[1])) {
                                available.add(new AgentProtocol.ToolSpec(item.path("id").asText(),
                                        item.path("description").asText(), item.path("schema").toString()));
                            }
                        } catch (java.io.IOException invalid) {
                            throw new AssertionError(invalid);
                        }
                    }
                }
                var definition = available.stream().filter(tool -> tool.name().contains(TOOL)).findFirst();
                if (definition.isPresent()) {
                    String proposed = proposalArguments == null ? arguments().toString() : proposalArguments;
                    return new AgentProtocol.Reply("", List.of(mcpCall("propose",
                            definition.get().name(), proposed)), 1L);
                }
            }
            return new AgentProtocol.Reply("Fixture recorded the result", List.of(), 1L);
        };
        when(models.bind(frozen)).thenAnswer(invocation -> new WorkbenchModels.Binding(
                catalogueModel == null ? approvalModel : catalogueModel, (messages, tools) -> 120));
        mcp = new McpClientManager(root, false, McpConfiguration.GITHUB_ISSUES,
                name -> "DELVEFORGE_CREDENTIAL_MASTER_KEY".equals(name) ? McpOAuthFixture.MASTER : null,
                json, Duration.ofSeconds(2), database, Clock.systemUTC(),
                (staged, target) -> fileReplacement.replace(staged, target));
        openAgent();
    }

    private void openAgent() throws IOException {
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

    private void configureCatalogue() throws IOException {
        var connection = Map.of("enabled", true, "transport", "streamable-http", "allowLoopbackHttp", true,
                "url", "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp", "discoverTools", true);
        json.writeValue(root.resolve("mcp.json").toFile(), Map.of("mcpServers", Map.of("fixture", connection)));
    }

    private static AgentProtocol.Reply searchTail() {
        var search = new AgentProtocol.ToolCall("find", "search_mcp_tools", "{\"query\":\"tail_item\"}");
        return new AgentProtocol.Reply("", List.of(search), 1L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void catalogueChangeIsNotReportedAsZeroMatches(boolean change) throws Exception {
        configureCatalogue();
        var requests = new CopyOnWriteArrayList<List<AgentProtocol.ToolSpec>>();
        catalogueModel = (history, tools) -> {
            requests.add(tools);
            if (requests.size() == 1) {
                if (change) {
                    revisedSchema = true;
                    mcp.discover();
                }
                var search = new AgentProtocol.ToolCall("empty", "search_mcp_tools", "{\"query\":\"nonexistent\"}");
                return new AgentProtocol.Reply("", List.of(search), 1L);
            }
            return new AgentProtocol.Reply("finished", List.of(), 1L);
        };
        String run = agent.receive(chat, "search", "search catalogue").runId();
        finished(run);
        var jdbc = new JdbcTemplate(database);
        var result = json.readTree(jdbc.queryForObject(
                "SELECT result FROM invocation WHERE provider_id='empty'", String.class));
        assertEquals(change ? "INCOMPLETE" : "NO_MATCH", result.path("catalogueStatus").asText());
        assertEquals(change ? "CHANGED" : "", result.at("/catalogueIssues/fixture").asText());
        assertEquals(0, result.path("value").size());
        assertEquals(requests.getFirst(), requests.getLast());
        assertTrue(store.searchHits(run).ids().isEmpty());
        assertEquals(0, writes.get());
    }

    @Test
    void correctedReplyCannotRediscloseConsumedHitsAndTransportRetryUsesSameDecision() throws Exception {
        configureCatalogue();
        var requests = new CopyOnWriteArrayList<List<AgentProtocol.ToolSpec>>();
        catalogueModel = new AgentModelPort() {
            @Override
            public AgentProtocol.Reply call(List<AgentProtocol.Message> history, List<AgentProtocol.ToolSpec> tools) {
                requests.add(tools);
                if (requests.size() == 1) {
                    return searchTail();
                }
                if (requests.size() == 2) {
                    agent.receive(chat, "correction", "updated request");
                    return new AgentProtocol.Reply("superseded", List.of(), 1L);
                }
                return new AgentProtocol.Reply("finished", List.of(), 1L);
            }

            @Override
            public AgentProtocol.Reply call(List<AgentProtocol.Message> history, List<AgentProtocol.ToolSpec> tools,
                    BooleanSupplier admit) {
                if (requests.size() == 1) {
                    // 同一逻辑决策的首次传输与重试各申请一次额度。
                    assertTrue(admit.getAsBoolean());
                }
                return AgentModelPort.super.call(history, tools, admit);
            }
        };
        var tail = mcp.discover().stream().filter(tool -> tool.name().equals("tail_item"))
                .findFirst().orElseThrow().definition();
        String run = agent.receive(chat, "initial", "search catalogue").runId();
        finished(run);
        assertEquals(3, requests.size());
        assertTrue(requests.stream().allMatch(tools -> tools.equals(requests.getFirst()) && !tools.contains(tail)));
        assertTrue(store.disclosures(run, 0).ids().contains(tail.name()));
        var jdbc = new JdbcTemplate(database);
        assertEquals(4, jdbc.queryForObject("SELECT requests FROM run WHERE id=?", Integer.class, run));
        assertEquals(0, jdbc.queryForObject("SELECT accepted FROM model_turn WHERE run_id=? AND text='superseded'",
                Integer.class, run));
        assertTrue(store.searchHits(run).ids().isEmpty());
    }

    @Test
    void rejectedAdmissionAndSummaryPreserveHitsButAdmittedFailureConsumesAcrossRestart() throws Exception {
        configureCatalogue();
        var requests = new CopyOnWriteArrayList<List<AgentProtocol.ToolSpec>>();
        catalogueModel = (history, tools) -> {
            requests.add(tools);
            return switch (requests.size()) {
                case 1 -> searchTail();
                case 2 -> throw new IllegalStateException("fixture interrupted after admission");
                default -> new AgentProtocol.Reply("finished", List.of(), 1L);
            };
        };
        var tail = mcp.discover().stream().filter(tool -> tool.name().equals("tail_item"))
                .findFirst().orElseThrow().definition();
        String run = agent.receive(chat, "initial", "search catalogue", 1).runId();
        await(() -> store.run(run).state() == RunState.PAUSED);
        var pending = store.searchHits(run);
        assertEquals(List.of(tail.name()), pending.ids());
        assertEquals(run, store.start(chat, 12, 5));
        assertTrue(store.requestModel(run)); // 摘要只扣额度。
        assertEquals(pending, store.searchHits(run));
        store.state(run, RunState.PAUSED, "fixture paused");
        assertEquals(run, agent.start(chat));
        await(() -> requests.size() == 2 && store.run(run).state() == RunState.PAUSED);
        agent.close();
        openAgent();
        assertTrue(store.searchHits(run).ids().isEmpty());
        assertEquals(run, agent.start(chat));
        finished(run);
        assertEquals(3, requests.size());
        assertTrue(requests.stream().allMatch(tools -> tools.equals(requests.getFirst()) && !tools.contains(tail)));
        assertTrue(store.disclosures(run, 0).ids().contains(tail.name()));
        assertEquals(0, writes.get());
    }

    @Test
    void repeatedCallsReuseOneSearchButStillRequireSeparateApprovals() throws Exception {
        configureCatalogue();
        var requests = new CopyOnWriteArrayList<List<AgentProtocol.ToolSpec>>();
        catalogueModel = (history, tools) -> {
            requests.add(tools);
            int turn = requests.size();
            if (turn == 1) {
                return searchTail();
            }
            if (turn <= 3) {
                try {
                    var receipt = history.stream().filter(m -> "search_mcp_tools".equals(m.toolName()))
                            .findFirst().orElseThrow();
                    var definition = json.readTree(receipt.text()).at("/value/0");
                    assertTrue(definition.path("schema").isObject());
                    return new AgentProtocol.Reply("", List.of(mcpCall("step-" + turn,
                            definition.path("id").asText(), "{\"key\":\"sample\"}")), 1L);
                } catch (IOException invalid) {
                    throw new AssertionError(invalid);
                }
            }
            return new AgentProtocol.Reply("done", List.of(), 17L, new AgentProtocol.Usage(11L, 6L, 17L, 4L, 7L));
        };
        String run = agent.receive(chat, "reuse", "search once").runId();
        for (int turn = 2; turn <= 3; turn++) {
            var call = awaiting(run);
            assertEquals("step-" + turn, call.providerId());
            assertEquals(turn - 2, writes.get());
            agent.decideApproval(chat, call.id(), true);
        }
        finished(run);
        assertEquals(2, writes.get());
        assertEquals(4, requests.size());
        assertTrue(requests.stream().allMatch(requests.getFirst()::equals));
        var jdbc = new JdbcTemplate(database);
        assertEquals(1, jdbc.queryForObject("SELECT searches FROM mcp_run_metrics WHERE run_id=?", Integer.class, run));
        assertEquals(2, jdbc.queryForObject("SELECT successes FROM mcp_run_metrics WHERE run_id=?", Integer.class, run));
        assertEquals(4, jdbc.queryForObject("SELECT cache_hit FROM prompt_usage WHERE run_id=?", Integer.class, run));
        var history = store.disclosures(run, Long.MAX_VALUE);
        assertEquals(history.ids(), history.recent());
        assertEquals(history.ids(), history.covered());
        assertEquals(1, history.ids().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void searchDisclosesPageTwoOnlyOnNextDecisionAndApprovalRechecksSchema(boolean change) throws Exception {
        configureCatalogue();
        var requests = new CopyOnWriteArrayList<List<AgentProtocol.ToolSpec>>();
        var replies = new CopyOnWriteArrayList<AgentProtocol.Message>();
        catalogueModel = (history, tools) -> new AgentProtocol.Reply("setup", List.of(), 1L);
        var status = mcp.status().servers().stream().filter(item -> item.id().equals("fixture")).findFirst().orElseThrow();
        assertEquals(37, status.toolCount());
        assertEquals(37, status.discoveredTools().size());
        var expected = mcp.discover().stream().filter(tool -> tool.name().equals("tail_item"))
                .findFirst().orElseThrow().definition();
        assertTrue(expected.schema().contains("9007199254740993"));
        var candidate = mcpCall("guessed", expected.name(), "{\"key\":\"sample\"}");
        catalogueModel = (history, tools) -> {
            requests.add(tools);
            replies.add(history.getLast());
            return switch (requests.size()) {
                case 1 -> new AgentProtocol.Reply("", List.of(new AgentProtocol.ToolCall("search", "search_mcp_tools",
                        "{\"query\":\"rare keyword\",\"server\":\"fixture\"}"), candidate), 1L);
                case 2 -> new AgentProtocol.Reply("", List.of(
                        new AgentProtocol.ToolCall("confirmed", candidate.name(), candidate.arguments())), 1L);
                default -> new AgentProtocol.Reply("finished", List.of(), 1L);
            };
        };
        String run = agent.receive(chat, UUID.randomUUID().toString(), "find fixture").runId();
        var pending = awaiting(run);
        assertEquals("confirmed", pending.providerId());
        assertEquals(0, writes.get());
        assertEquals(2, requests.size());
        assertTrue(requests.getFirst().stream().anyMatch(spec -> spec.name().equals("search_mcp_tools")));
        assertFalse(requests.getFirst().contains(expected));
        assertEquals(requests.getFirst(), requests.get(1));
        var skipped = json.readTree(replies.get(1).text());
        assertTrue(skipped.path("notStarted").asBoolean());
        assertTrue(skipped.path("detail").asText().contains("search_mcp_tools"));
        var jdbc = new JdbcTemplate(database);
        String result = jdbc.queryForObject("SELECT result FROM invocation WHERE provider_id='search'", String.class);
        assertEquals(expected.name(), json.readTree(result).at("/value/0/id").asText());
        assertTrue(json.readTree(result).at("/value/0/schema").isObject());
        assertTrue(result.contains("9007199254740993"));
        assertFalse(store.capabilities(run).tools().contains(expected));
        assertTrue(store.decisionCapabilities(run, pending.id()).remoteTools().stream()
                .anyMatch(route -> route.definition().equals(expected)));

        revisedSchema = change;
        agent.decideApproval(chat, pending.id(), true);
        finished(run);
        assertEquals(3, requests.size());
        assertFalse(requests.getLast().contains(expected));
        assertEquals(change ? 0 : 1, writes.get());
        assertEquals(change ? ExternalAction.State.STALE : ExternalAction.State.SUCCEEDED, state(pending));
        if (!change) {
            assertEquals("sample", dispatched.path("key").asText());
            assertTrue(replies.getLast().text().contains("tail response"));
        }
    }

    private Object cataloguePage(JsonNode request) {
        if (!request.path("params").hasNonNull("cursor")) {
            var tools = IntStream.range(0, 36).mapToObj(index -> Map.of("name", "item_" + index,
                    "inputSchema", Map.of("type", "object", "properties", Map.of()))).toList();
            return Map.of("tools", tools, "nextCursor", "tail");
        }
        assertEquals("tail", request.at("/params/cursor").asText());
        var fields = Map.of("key", STRING, "value", decimalBound(revisedSchema ? "100" : "9007199254740993.0"));
        return Map.of("tools", List.of(Map.of("name", "tail_item", "description", "rare keyword",
                "inputSchema", Map.of("type", "object", "properties", fields, "required", List.of("key")))));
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
        assertThrows(RemoteTools.NotDispatched.class,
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
            assertEquals(WorkbenchRejection.Kind.BUSY, assertThrows(WorkbenchRejection.class,
                    () -> mcp.removeConnection("fixture", mcp.status().configRevision())).kind());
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
            var historical = store.unresolvedApprovals(chat).getFirst();
            assertEquals(first.id(), historical.callId());
            store.resolveUnknownApproval(chat, first.id(), ExternalAction.Outcome.EXECUTED);
            mcp.removeConnection("fixture", mcp.status().configRevision());
            assertEquals(historical, store.approval(first).orElseThrow());
            assertEquals(1, connection.writes.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletionFreezeWinsAgainstBothAdmissionsWhileAnotherConnectionDispatches(boolean session) throws Exception {
        Path file = root.resolve("mcp.json");
        var document = (ObjectNode) json.readTree(file.toFile());
        var servers = (ObjectNode) document.path("mcpServers");
        var target = (ObjectNode) servers.get("fixture");
        servers.set("other", target.deepCopy());
        if (session) {
            ((ObjectNode) target.path("toolPolicies")).put(TOOL, "ASK");
            target.remove("approvals");
        }
        json.writeValue(file.toFile(), document);

        var deleting = approvedCall(chat, "fixture", session ? UUID.randomUUID().toString() : null);
        String otherProject = store.beginProject("other project", null);
        Path otherCopy = Files.createDirectories(root.resolve("projects").resolve(otherProject));
        store.projectResult(otherProject, otherCopy.toString(), null);
        var other = approvedCall(store.conversation(otherProject, "other"), "other", null);
        String revision = mcp.status().configRevision();
        var replacing = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        fileReplacement = (staged, destination) -> {
            replacing.countDown();
            try {
                if (!proceed.await(10, TimeUnit.SECONDS)) {
                    throw new IOException("fixture did not release replacement");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("fixture replacement interrupted", interrupted);
            }
            McpConfiguration.atomicReplace(staged, destination);
        };

        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var removal = tasks.submit(() -> mcp.removeConnection("fixture", revision));
            try {
                assertTrue(replacing.await(5, TimeUnit.SECONDS));
                if (session) {
                    assertTrue(mcp.sessionScopeCurrent("fixture", deleting.scope().version()));
                    assertEquals(WorkbenchRejection.Kind.BUSY, assertThrows(WorkbenchRejection.class,
                            () -> store.admitWithSession(deleting.call(), deleting.action(), deleting.scope())).kind());
                } else {
                    assertEquals(WorkbenchRejection.Kind.BUSY, assertThrows(WorkbenchRejection.class,
                            () -> store.admitApproved(deleting.call(), deleting.action())).kind());
                }
                assertEquals("PROPOSED", store.pending(deleting.call().runId()).getFirst().state());
                assertEquals(0, writes.get());
                assertTrue(store.admitApproved(other.call(), other.action()));
                var result = mcp.executeApproved(other.route(), arguments(), other.action());
                store.hostResult(other.call(), json.writeValueAsString(Map.of("value", result)), null);
                assertEquals(ExternalAction.State.SUCCEEDED, state(other.call()));
                assertEquals(1, writes.get());
            } finally {
                proceed.countDown();
            }
            removal.get(5, TimeUnit.SECONDS);
        }
        assertFalse(json.readTree(file.toFile()).path("mcpServers").has("fixture"));
        assertEquals(1, writes.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void admissionBeforeDispatchBlocksRemovalUntilKnownSkipIsPaired(boolean session) throws Exception {
        String client = session ? UUID.randomUUID().toString() : null;
        if (session) {
            Path file = root.resolve("mcp.json");
            var document = (ObjectNode) json.readTree(file.toFile());
            var target = (ObjectNode) document.at("/mcpServers/fixture");
            ((ObjectNode) target.path("toolPolicies")).put(TOOL, "ASK");
            target.remove("approvals");
            json.writeValue(file.toFile(), document);
        }
        var approved = approvedCall(chat, "fixture", client);
        var call = approved.call();
        RemoteTools.SessionPermit permit;
        if (session) {
            permit = store.admitWithSession(call, approved.action(), approved.scope()).orElseThrow();
        } else {
            assertTrue(store.admitApproved(call, approved.action()));
            permit = null;
        }
        assertEquals(ExternalAction.State.EXECUTING, state(call));
        String revision = mcp.status().configRevision();
        assertEquals(WorkbenchRejection.Kind.BUSY, assertThrows(WorkbenchRejection.class,
                () -> mcp.removeConnection("fixture", revision)).kind());
        if (session) {
            store.revokeSessionApproval(chat, client, "fixture");
            assertThrows(RemoteTools.NotDispatched.class, () -> mcp.executeSessionApproved(
                    approved.route(), arguments(), approved.action(), permit));
        } else {
            assertThrows(RemoteTools.NotDispatched.class, () -> mcp.executeApproved(
                    approved.route(), arguments().put("merge_method", "merge"), approved.action()));
        }
        store.remoteNotDispatched(call, json.writeValueAsString(Map.of("invocation", call.id(),
                "operationStatus", "SKIPPED")));
        assertEquals(ExternalAction.State.STALE, state(call));
        assertTrue(store.unresolvedApprovals(chat).isEmpty());
        assertEquals(0, writes.get());
        mcp.removeConnection("fixture", revision);
        assertEquals(ExternalAction.State.STALE, state(call));
    }

    private record PreparedApproval(Workbench.Call call, RemoteTool route,
            ExternalAction action, RemoteTools.SessionScope scope) {}

    private PreparedApproval approvedCall(String conversation, String serverId, String browserSession) {
        var accepted = store.receive(conversation, UUID.randomUUID().toString(), "fixture", 12, null,
                List.of(), browserSession);
        assertTrue(accepted.newlyStarted());
        String run = accepted.runId();
        store.next(run);
        var frozen = store.capabilities(run);
        RemoteTool route = frozen.remoteTools().stream()
                .filter(tool -> tool.server().equals(serverId) && tool.name().equals(TOOL)).findFirst().orElseThrow();
        assertTrue(store.assistant(run, new AgentProtocol.Reply("", List.of(
                mcpCall("proposal", route.definition().name(), arguments().toString())), 0L)));
        Workbench.Call call = store.pending(run).getFirst();
        ExternalAction action = mcp.approval(route, arguments(), frozen);
        assertTrue(store.requestApproval(call, action));

        RemoteTools.SessionScope scope = null;
        if (browserSession == null) {
            assertEquals(ExternalAction.State.APPROVED, store.decideApproval(conversation, call.id(), true));
        } else {
            scope = mcp.sessionScope(route, frozen);
            assertEquals(ExternalAction.State.APPROVED, store.approveForSession(conversation, call.id(), browserSession));
        }
        assertEquals(run, store.claimNext().orElseThrow());
        return new PreparedApproval(call, route, action, scope);
    }

    @Test
    void manualRestoreOfRemovedConnectionCannotUseARecordedPendingApproval() throws Exception {
        String run = submit();
        Workbench.Call original = awaiting(run);
        Path file = root.resolve("mcp.json");
        byte[] previousConfig = Files.readAllBytes(file);
        mcp.removeConnection("fixture", mcp.status().configRevision());
        Files.write(file, previousConfig);
        assertEquals(McpConnectionState.READY, mcp.status().servers().stream()
                .filter(server -> server.id().equals("fixture")).findFirst().orElseThrow().state());

        assertEquals(ExternalAction.State.STALE, agent.decideApproval(chat, original.id(), true));
        finished(run);
        assertEquals(ExternalAction.State.STALE, state(original));
        String receipt = new JdbcTemplate(database).queryForObject(
                "SELECT result FROM invocation WHERE id=?", String.class, original.id());
        assertEquals("SKIPPED", json.readTree(receipt).path("operationStatus").asText());
        assertEquals(0, writes.get());
        assertTrue(store.unresolvedApprovals(chat).isEmpty());

        String fresh = submit();
        agent.decideApproval(chat, awaiting(fresh).id(), true);
        finished(fresh);
        assertEquals(1, writes.get());
    }

    @Test
    void workbenchReadsOriginalDecimalArgumentsAndDispatchesOnlyAboveTheExclusiveBounds() throws Exception {
        String base = arguments().toString();
        base = base.substring(0, base.length() - 1);
        for (String invalid : List.of(
                ",\"large\":9007199254740993.0", ",\"huge\":1", ",\"huge\":1e400",
                ",\"fraction\":0.99999999999999999", ",\"fixtureDate\":42")) {
            proposalArguments = base + invalid + "}";
            finished(submit());
            assertEquals(0, writes.get(), invalid);
        }

        proposalArguments = base + """
                ,"large":9007199254740993.1,"huge":1.01e400,"fraction":1,"fixtureDate":"annotation"}
                """;
        String run = submit();
        var call = awaiting(run);
        agent.decideApproval(chat, call.id(), true);
        finished(run);
        assertEquals(ExternalAction.State.SUCCEEDED, state(call));
        assertEquals(1, writes.get());
        assertEquals(new BigDecimal("9007199254740993.1"), dispatched.path("large").decimalValue());
        assertEquals(new BigDecimal("1.01e400"), dispatched.path("huge").decimalValue());
        assertEquals("annotation", dispatched.path("fixtureDate").asText());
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
            JsonNode request = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(exchange.getRequestBody());
            if (!request.has("id")) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            String method = request.path("method").asText();
            JsonNode args = request.at("/params/arguments");
            Object result = switch (method) {
                case "initialize" -> Map.of("protocolVersion", request.at("/params/protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of()), "serverInfo", Map.of("name", "fixture", "version", "1"));
                case "tools/list" -> catalogueModel != null ? cataloguePage(request) : Map.of("tools", List.of(
                        Map.of("name", "review_item", "inputSchema", schema("method", STRING)),
                        Map.of("name", TOOL, "inputSchema", schema("expectedHeadSha", STRING, "merge_method", STRING))));
                case "tools/call" -> {
                    if (request.at("/params/name").asText().equals("tail_item")) {
                        writes.incrementAndGet();
                        dispatched = args;
                        yield Map.of("content", List.of(Map.of("type", "text", "text", "tail response")));
                    }
                    yield request.at("/params/name").asText().equals(TOOL) ? write(args) : read(args);
                }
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
            properties.put("large", decimalBound("9007199254740993.0"));
            properties.put("huge", decimalBound("1e400"));
            properties.put("fraction", decimalBound("0.99999999999999999"));
            properties.put("fixtureDate", Map.of("type", "string", "format", "date"));
        }
        return Map.of("type", "object", "properties", properties, "required", TARGET);
    }

    private static Map<String, Object> decimalBound(String bound) {
        return Map.of("type", "number", "exclusiveMinimum", new BigDecimal(bound));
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

    private static AgentProtocol.ToolCall mcpCall(String call, String id, String args) {
        return new AgentProtocol.ToolCall(call, "call_mcp_tool",
                "{\"id\":\"" + id + "\",\"arguments\":" + args + "}");
    }
}
