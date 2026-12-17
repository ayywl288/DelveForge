package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentContextBudget;
import com.ayywl.delveforge.application.agent.AgentModelFailure;
import com.ayywl.delveforge.application.agent.AgentModelPort;
import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.agent.AgentTokenCounter;
import com.ayywl.delveforge.application.workbench.ConversationAgent;
import com.ayywl.delveforge.application.workbench.ConversationContext;
import com.ayywl.delveforge.application.workbench.ExecutionEnvironment;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.domain.workbench.RunState;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkbenchIntegrationTest {
    @TempDir Path temp;
    final ObjectMapper json = new ObjectMapper();
    Workbench store;
    ProjectWorkcopies files;
    String project;
    String conversation;
    ConversationAgent agent;

    @BeforeEach
    void createDatabase() throws Exception {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + temp.resolve("control.db"));
        Flyway.configure().dataSource(source).locations("classpath:db/workbench").load().migrate();
        store = new SqliteWorkbench(source, json);
        files = new ProjectWorkcopies(temp.resolve("projects"));
        project = store.beginProject("样例", null);
        store.projectResult(project, files.prepare(project, null), null);
        conversation = store.conversation(project, "A");
    }

    @AfterEach
    void close() {
        if (agent != null) {
            agent.close();
        }
    }

    static class Guest implements ExecutionEnvironment {
        final AtomicInteger executions = new AtomicInteger();
        final AtomicInteger preparations = new AtomicInteger();
        final AtomicInteger reconciliations = new AtomicInteger();
        Runnable during = () -> {};
        boolean canProve = true;
        Integer exit = 0;

        @Override
        public Prepared prepare(Workbench.Run r, Workbench.Call c) {
            preparations.incrementAndGet();
            return new Prepared("container", "generation", "exec-" + c.id());
        }

        @Override
        public void execute(Workbench.Call c, BiConsumer<String, byte[]> output) {
            executions.incrementAndGet();
            output.accept("stdout", "real-prefix".getBytes(StandardCharsets.UTF_8));
            during.run();
        }

        @Override
        public End reconcile(Workbench.Call c, boolean stop) {
            reconciliations.incrementAndGet();
            return new End(canProve, exit, "test proof");
        }
    }

    private void agent(AgentModelPort model, Guest guest, int allowance) {
        var context =
                new ConversationContext(
                        store, model, (h, t) -> 10, new AgentContextBudget(1000, 50, .9));
        agent = new ConversationAgent(store, files, guest, model, context, json, allowance);
    }

    static class PreviewGuest extends Guest {
        PreviewTarget target = new PreviewTarget("active", 22197);
        final AtomicInteger probes = new AtomicInteger();
        final AtomicInteger submissions = new AtomicInteger();
        Map<String, Integer> routes = Map.of();
        boolean loseAcknowledgement;

        @Override
        public PreviewTarget previewTarget(String project) {
            return target;
        }

        @Override
        public void probePreview(String project, PreviewTarget expected, int port) {
            assertEquals(target, expected);
            probes.incrementAndGet();
        }

        @Override
        public void applyPreview(String project, PreviewTarget expected, Map<String, Integer> snapshot) {
            assertEquals(target, expected);
            routes = Map.copyOf(snapshot);
            submissions.incrementAndGet();
            if (loseAcknowledgement) {
                throw new IllegalStateException("ack lost");
            }
        }
    }

    @Test
    void failedImportRemainsDiagnosableWithoutAppearingInProjects() {
        String failed = store.beginProject("失败的导入", "fixture");
        assertTrue(store.projects().stream().anyMatch(row -> failed.equals(row.get("id"))));
        store.projectResult(failed, null, "嵌套仓库");
        assertFalse(store.projects().stream().anyMatch(row -> failed.equals(row.get("id"))));
        assertTrue(store.projects().stream().anyMatch(row -> project.equals(row.get("id"))));
    }

    @Test
    void v9UpgradePreservesLegacyBashExecutionIdentityAndConversationEvidence() {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + temp.resolve("legacy-v9.db"));
        Flyway.configure().dataSource(source).locations("classpath:db/workbench").target("9").load().migrate();
        var legacy = new SqliteWorkbench(source, json);
        String owner = legacy.beginProject("legacy", null);
        legacy.projectResult(owner, temp.resolve("workcopy").toString(), null);
        String chat = legacy.conversation(owner, "四工具历史");
        String run = "legacy-run", invocation = "legacy-invocation";
        var jdbc = new JdbcTemplate(source);
        // 用 V9 的存储格式构造升级输入，避免让当前版本的写入器操作旧 schema。
        jdbc.update("INSERT INTO run(id,conversation_id,project_id,state,started_at,allowance)"
                + " VALUES(?,?,?,'RUNNING','1',4)", run, chat, owner);
        jdbc.update("INSERT INTO input(conversation_id,request_id,text,accepted_at,acknowledged_run,consumed)"
                + " VALUES(?,'original','原始请求','1',?,1)", chat, run);
        jdbc.update("INSERT INTO record(conversation_id,run_id,role,text,recorded_at) VALUES(?,?,'user','原始请求','1')", chat, run);
        jdbc.update("INSERT INTO record(conversation_id,run_id,role,calls,recorded_at) VALUES(?,?,'assistant',?,'2')",
                chat, run, "[{\"id\":\"original-bash\",\"name\":\"Bash\",\"arguments\":\"{}\"}]");
        jdbc.update("INSERT INTO invocation(id,run_id,assistant_seq,position,provider_id,name,arguments,state,"
                + "generation,container,exec_id,token_hash) VALUES(?,?,2,0,'original-bash','Bash','{}','ADMITTED',"
                + "'boot','saved-container','saved-exec','legacy-hash')", invocation, run);
        legacy.capture(invocation, "stdout", "existing bytes".getBytes(StandardCharsets.UTF_8));
        var before = legacy.timeline(chat);

        Flyway.configure().dataSource(source).locations("classpath:db/workbench").load().migrate();
        var upgraded = new SqliteWorkbench(source, json);
        var active = upgraded.pending(run).getFirst();
        assertEquals(invocation, active.id());
        assertEquals("ADMITTED", active.state());
        assertEquals("saved-container", active.container());
        assertEquals("boot", active.generation());
        assertEquals("saved-exec", active.execId());
        assertEquals("existing bytes", upgraded.excerpt(active.id(), 100).stdout());
        assertEquals(before, upgraded.timeline(chat));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM invocation WHERE token_hash IS NOT NULL", Integer.class));
        assertTrue(upgraded.previewRoutes(owner, "boot").isEmpty());
    }

    static AgentProtocol.Reply finalText(String text) {
        return new AgentProtocol.Reply(text, List.of(), 1L, null, "thinking");
    }

    static AgentProtocol.Reply checkpoint(List<AgentProtocol.Message> request, String requirements) {
        String material = request.getLast().text().split("本次冻结记录\n", 2)[1];
        String source = material.substring(0, material.indexOf(']') + 1);
        return finalText("## 用户要求\n" + requirements + " " + source
                + "\n## 执行证据\n参考已记录的回执。\n## 待办与未知\n核对剩余交付。");
    }

    static AgentProtocol.ToolCall tool(String id) {
        return new AgentProtocol.ToolCall(id, "Bash", "{\"command\": \"echo value\"}");
    }

    private static AgentProtocol.ToolCall lookup(String id, String arguments) {
        return new AgentProtocol.ToolCall(id, "Lookup", arguments);
    }

    @Test
    void resumesOldRunAndPairsGuestAndHostCallsInOrderWithoutReplayingOldTools() throws Exception {
        String run = store.receive(conversation, "old", "历史要求", 6).runId();
        store.next(run);
        var read = new AgentProtocol.ToolCall("original-read", "Read", "{\"path\":\"README.md\"}");
        store.assistant(run,
                new AgentProtocol.Reply("", List.of(read, tool("original-bash")), 1L, null, "private-old"));
        var old = store.pending(run);
        assertFalse(store.prepare(old.getLast(), new ExecutionEnvironment.Prepared("container", "boot", "out-of-order")));
        store.result(old.getFirst(), "{\"exit\":0}", 0, false);
        String invocation = old.getLast().id();
        store.capture(invocation, "stdout", "中文".getBytes(StandardCharsets.UTF_8));
        store.capture(invocation, "stderr", "error".getBytes(StandardCharsets.UTF_8));
        store.result(old.getLast(), "{\"exit\":null,\"outputGap\":true}", null, true);
        store.state(run, RunState.PAUSED, "保留旧记录");
        var original = store.timeline(conversation);
        String seq = original.get(1).get("seq").toString();
        var calls = List.of(
                lookup("record", "{\"kind\":\"history\",\"ref\":\"" + seq + "\"}"),
                tool("new-bash"),
                lookup("output", "{\"kind\":\"output\",\"ref\":\"" + invocation + "\",\"offset\":3,\"limit\":5}"),
                lookup("split", "{\"kind\":\"output\",\"ref\":\"" + invocation + "\",\"offset\":1,\"limit\":1}"),
                lookup("index", "{\"kind\":\"history\",\"offset\":" + seq + ",\"limit\":1}"),
                new AgentProtocol.ToolCall("new-preview", "Preview", "{\"port\":5173}"));
        var guest = new PreviewGuest();
        var turns = new AtomicInteger();
        agent((messages, tools) -> turns.incrementAndGet() == 1
                ? new AgentProtocol.Reply("", calls, 1L, null, "") : finalText("完成"), guest, 6);
        assertEquals(run, agent.start(conversation));
        await(() -> store.run(run).state() == RunState.COMPLETED);

        var timeline = store.timeline(conversation);
        assertEquals(original, timeline.subList(0, original.size()));
        var results = timeline.stream().skip(original.size()).filter(row -> "tool".equals(row.get("role"))).toList();
        assertEquals(calls.stream().map(AgentProtocol.ToolCall::id).toList(),
                results.stream().map(row -> row.get("provider_id")).toList());
        var record = json.readTree(results.get(0).get("text").toString());
        assertEquals("SUCCEEDED", record.path("operationStatus").asText());
        assertFalse(record.has("exit"));
        assertTrue(record.at("/value/eof").asBoolean());
        assertTrue(record.at("/value/text").asText().contains("original-read"));
        assertFalse(record.toString().contains("private-old"));
        var output = json.readTree(results.get(2).get("text").toString()).path("value");
        assertEquals(11, output.path("bytes").asInt());
        assertEquals(8, output.path("next").asInt());
        assertTrue(output.path("gap").asBoolean());
        assertEquals("stdout", output.at("/chunks/0/channel").asText());
        assertEquals("文", output.at("/chunks/0/text").asText());
        assertEquals("stderr", output.at("/chunks/1/channel").asText());
        assertEquals("er", output.at("/chunks/1/text").asText());
        var split = json.readTree(results.get(3).get("text").toString()).at("/value/chunks/0");
        assertFalse(split.has("text"));
        byte[] splitBytes = Base64.getDecoder().decode(split.get("base64").asText());
        assertEquals("中".getBytes(StandardCharsets.UTF_8)[1], splitBytes[0]);
        var index = json.readTree(results.get(4).get("text").toString()).path("value");
        var entries = index.path("entries");
        assertEquals(1, entries.size());
        assertEquals(original.get(2).get("seq").toString(), entries.at("/0/seq").asText());
        assertEquals(entries.at("/0/seq").asLong(), index.get("next").asLong());
        assertTrue(index.get("through").asLong() > index.get("next").asLong());
        assertFalse(index.get("eof").asBoolean());
        var preview = json.readTree(results.get(5).get("text").toString());
        assertEquals("SUCCEEDED", preview.path("operationStatus").asText());
        assertEquals(preview.path("invocation").asText(), preview.at("/value/routeId").asText());
        assertTrue(preview.at("/value/url").asText().matches("http://p-[0-9a-f]{24}\\.localhost:22197"));
        assertFalse(preview.has("exit"));
        assertEquals(1, guest.probes.get());
        assertEquals(1, guest.routes.size());
        assertEquals(1, guest.preparations.get());
        assertEquals(1, guest.executions.get());
        assertEquals(1, guest.reconciliations.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void previewStaysLiveThroughFinalAnswerWithTwoLinksOrBlockedScreenshot(boolean screenshot) throws Exception {
        var guest = new PreviewGuest() {
            @Override
            public void execute(Workbench.Call call, BiConsumer<String, byte[]> output) {
                executions.incrementAndGet();
                boolean visual = call.providerId().equals("visual");
                exit = visual ? 127 : 0;
                String result = visual ? "browser unavailable" : "/docs/start 200 Start Guide\n/demo/ 200 Live Demo";
                output.accept(visual ? "stderr" : "stdout", result.getBytes(StandardCharsets.UTF_8));
            }
        };
        var checks = new AgentProtocol.ToolCall("pages", "Bash",
                "{\"command\":\"curl -fsS http://localhost:5173/docs/start http://localhost:5173/demo/\"}");
        var register = new AgentProtocol.ToolCall("register", "Preview", "{\"port\":5173}");
        var visual = new AgentProtocol.ToolCall("visual", "Bash", "{\"command\":\"chromium --version\"}");
        var turns = new AtomicInteger();
        agent((history, tools) -> {
            String instructions = history.getFirst().text();
            int communication = instructions.indexOf("沟通与回复");
            assertTrue(communication > instructions.indexOf("逐一请求用户指定的页面路径"));
            assertTrue(instructions.substring(communication).contains("用户能感受到的变化"));
            assertTrue(instructions.substring(communication).contains("可点击的 Markdown 链接"));
            assertTrue(instructions.substring(communication).contains("审查时优先"));
            assertTrue(instructions.contains("逐一请求用户指定的页面路径"));
            assertTrue(instructions.contains("可选视觉检查不阻塞交付"));
            assertTrue(instructions.contains("明确要求截图或交互验证"));
            assertTrue(instructions.contains("不反复安装 Chrome"));
            assertTrue(tools.stream().anyMatch(t -> t.name().equals("Preview") && t.description().contains("完整链接")));
            int turn = turns.incrementAndGet();
            if (turn == 1) {
                return new AgentProtocol.Reply("", List.of(checks), 1L);
            }
            if (turn == 2) {
                assertTrue(history.getLast().text().contains("Live Demo"));
                return new AgentProtocol.Reply("", List.of(register), 1L);
            }
            String url = "http://" + guest.routes.keySet().iterator().next() + ":22197";
            if (turn == 3) {
                assertTrue(history.getLast().text().contains(url));
                assertTrue(store.owners().stream().anyMatch(run -> run.state() == RunState.RUNNING));
                if (screenshot) {
                    return new AgentProtocol.Reply("", List.of(visual), 1L);
                }
            }
            if (screenshot) {
                assertTrue(history.getLast().text().contains("browser unavailable"));
            }
            return finalText("[指南](" + url + "/docs/start) [演示](" + url + "/demo/)"
                    + (screenshot ? " 浏览器不可用，未完成截图。" : ""));
        }, guest, 6);
        String run = agent.receive(conversation, "preview", "预览指南和演示" + (screenshot ? "并截图" : "")).runId();
        await(() -> store.run(run).state() == RunState.COMPLETED);
        var rows = store.timeline(conversation);
        var finalReply = rows.getLast().get("text").toString();
        assertEquals(1, rows.stream().filter(row -> "assistant".equals(row.get("role"))
                && String.valueOf(row.get("text")).contains("http://")).count());
        String origin = "http://" + guest.routes.keySet().iterator().next() + ":22197";
        assertTrue(finalReply.contains("](" + origin + "/docs/start)"));
        assertTrue(finalReply.contains("](" + origin + "/demo/)"));
        assertEquals(screenshot, finalReply.contains("未完成截图"));
        assertEquals(screenshot ? 2 : 1, guest.executions.get());
        assertEquals(1, guest.submissions.get());
        assertEquals(guest.routes, store.previewRoutes(project, "active"));
    }

    @Test
    void lostPreviewAcknowledgementReappliesSameSnapshotOnceAndPairsOneReceipt() throws Exception {
        var registrations = new AtomicInteger();
        var guest = new PreviewGuest() {
            @Override
            public PreviewTarget newPreviewTarget(String project) {
                registrations.incrementAndGet();
                return super.newPreviewTarget(project);
            }
        };
        guest.loseAcknowledgement = true;
        var call = new AgentProtocol.ToolCall("register", "Preview", "{\"port\":65535}");
        agent((messages, tools) -> new AgentProtocol.Reply("", List.of(call), 1L, null, ""), guest, 3);
        String run = agent.receive(conversation, "start", "登记服务").runId();
        await(() -> store.run(run).state() == RunState.BLOCKED);
        var pending = store.pending(run).getFirst();
        var original = store.previewChange(pending).orElseThrow();
        assertEquals(pending.id(), original.routeId());
        assertEquals(Map.of(original.hostname(), 65535), guest.routes);
        assertEquals(0, guest.reconciliations.get());
        assertTrue(store.timeline(conversation).stream().noneMatch(row -> "tool".equals(row.get("role"))));
        agent.close();

        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + temp.resolve("control.db"));
        store = new SqliteWorkbench(source, json);
        guest.loseAcknowledgement = false;
        agent((messages, tools) -> { throw new AssertionError("恢复不应请求模型"); }, guest, 3);
        agent.startup();
        await(() -> store.run(run).state() == RunState.PAUSED);
        var results = store.timeline(conversation).stream().filter(row -> "tool".equals(row.get("role"))).toList();
        assertEquals(1, results.size());
        var result = json.readTree(results.getFirst().get("text").toString());
        assertEquals("SUCCEEDED", result.path("operationStatus").asText());
        assertEquals(original.routeId(), result.at("/value/routeId").asText());
        assertEquals("http://" + original.hostname() + ":22197", result.at("/value/url").asText());
        assertEquals(1, guest.probes.get());
        assertEquals(1, registrations.get(), "核对未完成的调用不能再次申请换端口");
        assertEquals(2, guest.submissions.get());
        assertEquals(guest.routes, store.previewRoutes(project, "active"));
        assertTrue(store.previewRoutes(project, "replacement").isEmpty());
        assertTrue(store.previewRoutes("other-project", "active").isEmpty());
    }

    @Test
    void explicitRebuildRecoversUnreclaimablePreviewPortWithoutAcceptingAnotherEffect() throws Exception {
        var guest = new PreviewGuest() {
            boolean replaced;
            volatile boolean retirementProven;
            final AtomicInteger failedRecoveries = new AtomicInteger();

            @Override
            public PreviewTarget previewTarget(String owner) {
                if (submissions.get() > 0 && !replaced) {
                    failedRecoveries.incrementAndGet();
                    throw new IllegalStateException("original loopback port is occupied");
                }
                return target;
            }

            @Override
            public void maintain(String owner, String action) {
                assertEquals("Rebuild", action);
                target = new PreviewTarget("replacement", 43001);
                replaced = true;
            }

            @Override
            public boolean previewRetired(String owner, PreviewTarget previous) {
                return retirementProven;
            }
        };
        guest.loseAcknowledgement = true;
        var calls = List.of(new AgentProtocol.ToolCall("register", "Preview", "{\"port\":5173}"), tool("later"));
        agent((messages, tools) -> new AgentProtocol.Reply("", calls, 1L, null, ""), guest, 5);
        String run = agent.receive(conversation, "request", "登记预览").runId();
        await(() -> store.run(run).state() == RunState.BLOCKED);
        var pending = store.pending(run).getFirst();
        var previous = store.previewChange(pending).orElseThrow();
        agent.recover(run);
        await(() -> guest.failedRecoveries.get() > 0 && store.run(run).state() == RunState.BLOCKED);
        assertEquals(Map.of(previous.hostname(), 5173), store.previewRoutes(project, "active"));

        assertTrue(store.blockedPreviewTarget(project).isEmpty());
        store.lockEnvironment(project, "Rebuild");
        assertEquals(previous.target(), store.blockedPreviewTarget(project).orElseThrow());
        agent.recover(run);
        assertEquals(RunState.BLOCKED, store.run(run).state());
        assertThrows(WorkbenchRejection.class, () -> store.lockEnvironment(project, "Rebuild"));
        store.unlockEnvironment(project);
        agent.maintain(project, "Rebuild");
        await(() -> store.run(run).state() == RunState.BLOCKED);
        assertTrue(store.previewChange(pending).isPresent());
        assertEquals(0, guest.executions.get());
        guest.retirementProven = true;
        agent.stop(run);
        await(() -> store.run(run).state() == RunState.STOPPED);
        assertTrue(store.previewRoutes(project, "active").isEmpty());
        var receipts = store.timeline(conversation).stream().filter(row -> "tool".equals(row.get("role"))).toList();
        assertEquals(2, receipts.size());
        assertEquals("FAILED", json.readTree(receipts.getFirst().get("text").toString()).path("operationStatus").asText());
        assertTrue(json.readTree(receipts.getLast().get("text").toString()).path("notStarted").asBoolean());
        assertTrue(store.pending(run).isEmpty());
        assertEquals(0, guest.reconciliations.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROPOSED", "PREPARED", "ADMITTED"})
    void blockedGuestExecutionCannotAuthorizeReplacement(String state) {
        String run = store.receive(conversation, "start", "执行 Bash", 3).runId();
        store.next(run);
        store.assistant(run, new AgentProtocol.Reply("", List.of(tool("bash")), 1L, null, ""));
        var call = store.pending(run).getFirst();
        if (!state.equals("PROPOSED")) {
            assertTrue(store.prepare(call, new ExecutionEnvironment.Prepared("container", "start", "exec")));
        }
        if (state.equals("ADMITTED")) {
            assertTrue(store.admit(call));
        }
        store.state(run, RunState.BLOCKED, "原执行待核对");
        assertThrows(WorkbenchRejection.class, () -> store.lockEnvironment(project, "Rebuild"));
        assertThrows(WorkbenchRejection.class, () -> store.lockEnvironment(project, "Rollback"));
        assertEquals(state, store.pending(run).getFirst().state());
    }

    @ParameterizedTest
    @ValueSource(strings = {"register", "revoke"})
    void retiredIntentAndItsFailureReceiptCommitTogether(String action) {
        String run = store.receive(conversation, "open", "预览", 4).runId();
        store.next(run);
        var target = new ExecutionEnvironment.PreviewTarget("retired", 20001);
        store.assistant(run, new AgentProtocol.Reply("", List.of(
                new AgentProtocol.ToolCall("register", "Preview", "{\"port\":80}")), 1L, null, ""));
        Workbench.Call registration = store.pending(run).getFirst();
        assertTrue(store.admitHost(registration));
        var route = store.stagePreview(registration, target, 80, null);
        if (action.equals("revoke")) {
            store.result(registration, "{\"operationStatus\":\"SUCCEEDED\"}", null, false);
            var revoke = new AgentProtocol.ToolCall("revoke", "Preview", "{\"revoke\":\"" + registration.id() + "\"}");
            store.assistant(run, new AgentProtocol.Reply("", List.of(revoke), 1L, null, ""));
            var call = store.pending(run).getFirst();
            assertTrue(store.admitHost(call));
            store.stagePreview(call, target, null, registration.id());
        }
        var call = store.pending(run).getFirst();
        var before = store.timeline(conversation);
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + temp.resolve("control.db"));
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
                CREATE TRIGGER fail_tool_receipt BEFORE INSERT ON record WHEN NEW.role='tool'
                BEGIN SELECT RAISE(ABORT,'fixture interrupted receipt'); END
                """);
        String failed = "{\"operationStatus\":\"FAILED\"}";
        assertThrows(DataAccessException.class, () -> store.finishRetiredPreview(call, failed));
        assertEquals(before, store.timeline(conversation));
        assertEquals(call.id(), store.pending(run).getFirst().id());
        var routesAfterFailure = store.previewRoutes(project, target.generation());
        assertEquals(action.equals("register"), routesAfterFailure.containsKey(route.hostname()));
        jdbc.execute("DROP TRIGGER fail_tool_receipt");
        store.finishRetiredPreview(call, failed);
        store.finishRetiredPreview(call, failed);
        assertTrue(store.previewRoutes(project, target.generation()).isEmpty());
        assertTrue(store.pending(run).isEmpty());
        assertEquals(before.size() + 1, store.timeline(conversation).size());
        assertEquals(failed, store.timeline(conversation).getLast().get("text"));
    }

    @Test
    void unsupportedRegistrationRejectsMaintenanceWithoutCreatingOrClearingItsLock() throws Exception {
        Path control = Files.createDirectories(temp.resolve("environments").resolve(project));
        Path registration = control.resolve("environment.json");
        String oldRegistration = "{\"previewRuntime\":2}";
        Files.writeString(registration, oldRegistration);
        json.writeValue(temp.resolve("runtime-catalog.json").toFile(), Map.of("previewRuntime", 3));
        try (var environment = new DockerDevelopmentEnvironment(temp, json, 1)) {
            agent = WorkbenchDockerTest.agent(temp, store, environment, (messages, tools) -> {
                throw new AssertionError("维护拒绝不应调用模型");
            });
            var refusal = assertThrows(WorkbenchRejection.class, () -> agent.maintain(project, "Rebuild"));
            assertEquals(WorkbenchRejection.Kind.INVALID, refusal.kind());
            assertEquals("", store.maintenance(project));
            store.lockEnvironment(project, "Restart");
            assertThrows(WorkbenchRejection.class, () -> agent.maintain(project, "Rebuild"));
            assertEquals("Restart", store.maintenance(project));
            assertEquals(oldRegistration, Files.readString(registration));
        }
    }

    @Test
    void previewShortcutsRespectConversationOriginRevocationAndRegisteredEnvironmentWithoutDocker() throws Exception {
        var target = new ExecutionEnvironment.PreviewTarget(UUID.randomUUID().toString(), 22197);
        String other = store.conversation(project, "同项目的另一段对话");
        String a = savePreview(conversation, target, null);
        String b = savePreview(other, target, null);
        var history = store.timeline(conversation);

        String installation = "df-wb-0123456789ab";
        String namespace = installation + "-p" + project.replace("-", "");
        String owner = namespace + "-g0123456789ab";
        Path registry = Files.createDirectories(temp.resolve("environments").resolve(project)).resolve("environment.json");
        var registration = json.createObjectNode()
                .put("owner", owner).put("installation", installation).put("project", project)
                .put("endpoint", "fixture").put("container", owner + "-dev").put("gatewayId", "a".repeat(64))
                .put("previewRuntime", 3)
                .put("parent", temp.resolve("projects").resolve(project).toRealPath().toString())
                .put("stateVolume", namespace + "-state").put("previewGeneration", target.generation())
                .put("previewPort", target.hostPort());
        json.writeValue(temp.resolve("runtime-catalog.json").toFile(),
                Map.of("owner", installation, "endpoint", "fixture", "previewRuntime", 3));
        try (var environment = new DockerDevelopmentEnvironment(temp, json, 1)) {
            agent = WorkbenchDockerTest.agent(temp, store, environment, (messages, tools) -> {
                throw new AssertionError("查询快捷入口不应调用模型");
            });
            assertTrue(agent.activePreviewRouteIds(conversation).isEmpty());
            assertFalse(Files.exists(registry));
            json.writeValue(registry.toFile(), registration);
            assertEquals(List.of(a), agent.activePreviewRouteIds(conversation).orElseThrow());
            assertEquals(List.of(b), agent.activePreviewRouteIds(other).orElseThrow());
            savePreview(other, target, a);
            assertEquals(List.of(), agent.activePreviewRouteIds(conversation).orElseThrow());
            assertEquals(List.of(b), agent.activePreviewRouteIds(other).orElseThrow());
            json.writeValue(registry.toFile(), registration.put("previewGeneration", UUID.randomUUID().toString()));
            assertEquals(List.of(), agent.activePreviewRouteIds(other).orElseThrow());
            assertEquals(history, store.timeline(conversation));
        }
    }

    private String savePreview(String chat, ExecutionEnvironment.PreviewTarget target, String revoke) throws Exception {
        String run = store.receive(chat, UUID.randomUUID().toString(), "更新预览", 2).runId();
        store.next(run);
        String args = json.writeValueAsString(revoke == null ? Map.of("port", 5173) : Map.of("revoke", revoke));
        var proposed = new AgentProtocol.ToolCall("preview", "Preview", args);
        store.assistant(run, new AgentProtocol.Reply("", List.of(proposed), 1L, null, ""));
        var call = store.pending(run).getFirst();
        assertTrue(store.admitHost(call));
        var change = store.stagePreview(call, target, revoke == null ? 5173 : null, revoke);
        store.result(call, json.writeValueAsString(Map.of("invocation", call.id(), "operationStatus", "SUCCEEDED",
                "value", Map.of("routeId", change.routeId()))), null, false);
        store.state(run, RunState.COMPLETED, "已完成");
        return change.routeId();
    }

    @Test
    void revokeNeedsCurrentProjectAndGenerationAndPreservesOtherRoutes() {
        String run = store.receive(conversation, "preview", "管理预览", 4).runId();
        store.next(run);
        var target = new ExecutionEnvironment.PreviewTarget("active", 22197);
        store.assistant(run, new AgentProtocol.Reply("", List.of(
                new AgentProtocol.ToolCall("first", "Preview", "{\"port\":80}"),
                new AgentProtocol.ToolCall("second", "Preview", "{\"port\":80}")), 1L, null, ""));
        var calls = store.pending(run);
        assertFalse(store.admitHost(calls.getLast()));
        assertFalse(store.prepare(calls.getFirst(), new ExecutionEnvironment.Prepared("container", "boot", "preview")));
        assertTrue(store.admitHost(calls.getFirst()));
        var first = store.stagePreview(calls.getFirst(), target, 80, null);
        assertEquals(first, store.stagePreview(calls.getFirst(), target, 80, null));
        store.result(calls.getFirst(), "ok", null, false);
        assertTrue(store.admitHost(calls.getLast()));
        var second = store.stagePreview(calls.getLast(), target, 80, null);
        assertNotEquals(first.hostname(), second.hostname());
        store.result(calls.getLast(), "ok", null, false);
        String other = store.beginProject("B", null);
        store.projectResult(other, files.prepare(other, null), null);
        String otherConversation = store.conversation(other, "B");
        String foreign = store.receive(otherConversation, "revoke", "撤销", 3).runId();
        store.next(foreign);
        var revoke = new AgentProtocol.ToolCall("revoke", "Preview", "{\"revoke\":\"" + first.routeId() + "\"}");
        store.assistant(foreign, new AgentProtocol.Reply("", List.of(revoke), 1L, null, ""));
        var unauthorized = store.pending(foreign).getFirst();
        assertTrue(store.admitHost(unauthorized));
        assertThrows(WorkbenchRejection.class, () -> store.stagePreview(unauthorized, target, null, first.routeId()));
        store.assistant(run, new AgentProtocol.Reply("", List.of(revoke), 1L, null, ""));
        var authorized = store.pending(run).getFirst();
        assertTrue(store.admitHost(authorized));
        var replacement = new ExecutionEnvironment.PreviewTarget("replacement", 22197);
        assertThrows(WorkbenchRejection.class, () -> store.stagePreview(authorized, replacement, null, first.routeId()));
        assertTrue(store.stagePreview(authorized, target, null, first.routeId()).revoke());
        assertEquals(Map.of(second.hostname(), 80), store.previewRoutes(project, target.generation()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"admission", "changed-generation", "changed-port"})
    void interruptedOrReplacedPreviewNeverPublishesOldRoutesIntoAnotherEnvironment(String point) throws Exception {
        String run = store.receive(conversation, "start", "预览", 4).runId();
        store.next(run);
        store.assistant(run, new AgentProtocol.Reply("", List.of(
                new AgentProtocol.ToolCall("preview", "Preview", "{\"port\":5173}"), tool("later")), 1L, null, ""));
        var original = store.pending(run).getFirst();
        assertTrue(store.admitHost(original));
        var guest = new PreviewGuest() {
            @Override
            public boolean previewRetired(String owner, PreviewTarget previous) {
                return !target.generation().equals(previous.generation());
            }
        };
        if (!point.equals("admission")) {
            store.stagePreview(original, guest.target, 5173, null);
            guest.target = point.equals("changed-generation")
                    ? new ExecutionEnvironment.PreviewTarget("replacement", 22197)
                    : new ExecutionEnvironment.PreviewTarget("active", 31894);
        }
        store.stop(run);
        agent((messages, tools) -> { throw new AssertionError("恢复不应请求模型"); }, guest, 4);
        agent.startup();
        if (point.equals("changed-port")) {
            await(() -> store.run(run).state() == RunState.BLOCKED);
            assertTrue(store.previewChange(original).isPresent());
            guest.target = new ExecutionEnvironment.PreviewTarget("replacement", 31894);
            agent.recover(run);
        }
        await(() -> store.run(run).state() == RunState.STOPPED);
        var receipts = store.timeline(conversation).stream().filter(row -> "tool".equals(row.get("role"))).toList();
        assertEquals(2, receipts.size());
        assertEquals("FAILED", json.readTree(receipts.getFirst().get("text").toString()).path("operationStatus").asText());
        assertTrue(json.readTree(receipts.getLast().get("text").toString()).path("notStarted").asBoolean());
        assertEquals(0, guest.probes.get());
        assertEquals(0, guest.submissions.get());
        assertEquals(0, guest.executions.get());
        assertEquals(0, guest.reconciliations.get());
    }

    @Test
    void rejectedPreviewArgumentsAndNewInputDuringProbeCannotPersistARoute() throws Exception {
        var calls = List.of(
                new AgentProtocol.ToolCall("arbitrary", "Preview", "{\"port\":80,\"host\":\"other\"}"),
                new AgentProtocol.ToolCall("large", "Preview", "{\"port\":65536}"),
                new AgentProtocol.ToolCall("zero", "Preview", "{\"port\":0}"),
                new AgentProtocol.ToolCall("fraction", "Preview", "{\"port\":1.5}"),
                new AgentProtocol.ToolCall("id", "Preview", "{\"revoke\":\"not-an-id\"}"),
                new AgentProtocol.ToolCall("corrected", "Preview", "{\"port\":1}"));
        var guest = new PreviewGuest() {
            @Override
            public void probePreview(String owner, PreviewTarget expected, int port) {
                super.probePreview(owner, expected, port);
                store.receive(conversation, "correction", "不用预览了", 4);
            }
        };
        var turns = new AtomicInteger();
        agent((messages, tools) -> turns.incrementAndGet() == 1
                ? new AgentProtocol.Reply("", calls, 1L, null, "") : finalText("已停止预览"), guest, 4);
        String run = agent.receive(conversation, "start", "启动预览").runId();
        await(() -> store.run(run).state() == RunState.COMPLETED);
        var results = store.timeline(conversation).stream().filter(row -> "tool".equals(row.get("role"))).toList();
        assertEquals(calls.size(), results.size());
        for (var row : results.subList(0, calls.size() - 1)) {
            assertTrue(json.readTree(row.get("text").toString()).path("notStarted").asBoolean());
        }
        assertEquals("FAILED", json.readTree(results.getLast().get("text").toString()).path("operationStatus").asText());
        assertEquals(1, guest.probes.get());
        assertEquals(0, guest.submissions.get());
        assertTrue(store.previewRoutes(project, guest.target.generation()).isEmpty());
    }

    @Test
    void manySmallOutputFramesRemainBoundedAndPageFromTheFirstUnreturnedByte() {
        String run = store.receive(conversation, "capture", "读取输出", 4).runId();
        store.next(run);
        store.assistant(run, new AgentProtocol.Reply("", List.of(tool("capture")), 1L, null, ""));
        var command = store.pending(run).getFirst();
        for (int i = 0; i < 70; i++) {
            store.capture(command.id(), i % 2 == 0 ? "stdout" : "stderr", new byte[] {(byte) (65 + i % 26)});
        }
        store.result(command, "{\"exit\":0}", 0, false);
        store.assistant(run, new AgentProtocol.Reply("", List.of(lookup("read", "{\"kind\":\"output\",\"ref\":\""
                + command.id() + "\"}")), 1L, null, ""));
        var call = store.pending(run).getFirst();
        assertTrue(store.admitHost(call));
        var page = store.lookup(call, "output", command.id(), 0, 8192);
        assertEquals(64, ((List<?>) page.get("chunks")).size());
        assertEquals(64L, page.get("next"));
        assertEquals(70L, page.get("bytes"));
        var rest = json.valueToTree(store.lookup(call, "output", command.id(), 64, 8192));
        assertEquals("M", rest.at("/chunks/0/text").textValue());
        assertEquals(6, rest.get("chunks").size());
        assertEquals(70L, rest.get("next").asLong());
        assertEquals(70, ((List<?>) store.output(conversation, command.id(), 0, 8192).get("chunks")).size());
    }

    @Test
    void hostLookupCannotReadAnotherConversationOrAcceptScopeOrUnboundedPages() throws Exception {
        String other = store.conversation(project, "同项目的另一对话");
        String prior = store.receive(other, "other", "另一对话私有", 4).runId();
        long seq = store.next(prior).context().records().getFirst().seq();
        store.assistant(prior, new AgentProtocol.Reply("", List.of(tool("other-tool")), 1L, null, ""));
        var foreign = store.pending(prior).getFirst();
        store.capture(foreign.id(), "stdout", "不可见".getBytes(StandardCharsets.UTF_8));
        store.result(foreign, "{}", 0, false);
        store.assistant(prior, finalText("完成"));
        var calls = List.of(
                lookup("other-record", "{\"kind\":\"history\",\"ref\":\"" + seq + "\"}"),
                lookup("other-output", "{\"kind\":\"output\",\"ref\":\"" + foreign.id() + "\"}"),
                lookup("other-kind", "{\"kind\":\"preview\"}"),
                lookup("escape", "{\"kind\":\"history\",\"conversation\":\"" + other + "\"}"),
                lookup("oversize", "{\"kind\":\"history\",\"limit\":8193}"),
                lookup("negative", "{\"kind\":\"history\",\"offset\":-1}"),
                lookup("overflow", "{\"kind\":\"history\",\"limit\":4294967297}"),
                lookup("missing-ref", "{\"kind\":\"output\"}"));
        var turns = new AtomicInteger();
        var guest = new Guest();
        agent((messages, tools) -> turns.incrementAndGet() == 1
                ? new AgentProtocol.Reply("", calls, 1L, null, "") : finalText("完成"), guest, 4);
        String run = agent.receive(conversation, "lookup", "查询").runId();
        await(() -> store.run(run).state() == RunState.COMPLETED);
        var receipts = store.timeline(conversation).stream().filter(row -> "tool".equals(row.get("role"))).toList();
        assertEquals(calls.size(), receipts.size());
        for (int i = 0; i < receipts.size(); i++) {
            var receipt = json.readTree(receipts.get(i).get("text").toString());
            assertFalse(receipt.has("exit") || receipt.has("value"));
            if (i < 2) {
                assertEquals("FAILED", receipt.get("operationStatus").asText());
            } else {
                assertTrue(receipt.path("notStarted").asBoolean());
            }
        }
        assertEquals(0, guest.preparations.get());
        assertEquals(0, guest.executions.get());
        assertEquals(0, guest.reconciliations.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void startupResolvesInterruptedHostReadAndPreservesItsPositionWithoutDocker(boolean stop) throws Exception {
        String run = store.receive(conversation, "lookup", "查询", 4).runId();
        store.next(run);
        var calls = List.of(lookup("first", "{\"kind\":\"history\"}"), lookup("second", "{\"kind\":\"history\"}"));
        store.assistant(run, new AgentProtocol.Reply("", calls, 1L, null, ""));
        var pending = store.pending(run);
        assertFalse(store.admitHost(pending.getLast()));
        assertTrue(store.admitHost(pending.getFirst()));
        assertFalse(store.lookup(pending.getFirst(), "history", "", 0, 1).isEmpty());
        var guest = new Guest();
        agent((messages, tools) -> {
            throw new AssertionError("恢复期间不应重新调用模型");
        }, guest, 4);
        if (stop) {
            agent.stop(run);
        }
        agent.startup();
        await(() -> store.run(run).state() == (stop ? RunState.STOPPED : RunState.PAUSED));
        var receipts = store.timeline(conversation).stream().filter(row -> "tool".equals(row.get("role"))).toList();
        assertEquals(List.of("first", "second"), receipts.stream().map(row -> row.get("provider_id")).toList());
        var interrupted = json.readTree(receipts.getFirst().get("text").toString());
        assertEquals("FAILED", interrupted.get("operationStatus").asText());
        assertFalse(interrupted.has("exit") || interrupted.has("notStarted") || interrupted.has("value"));
        assertTrue(json.readTree(receipts.getLast().get("text").toString()).path("notStarted").asBoolean());
        assertTrue(store.pending(run).isEmpty());
        assertThrows(WorkbenchRejection.class, () -> store.lookup(pending.getFirst(), "history", "", 0, 1));
        assertEquals(0, guest.reconciliations.get());
    }

    static void await(BooleanSupplier condition) throws Exception {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean() && System.nanoTime() < limit) {
            Thread.sleep(15);
        }
        assertTrue(condition.getAsBoolean());
    }

    @Test
    void inputCommittedDuringModelInvalidatesFinalAndDoesNotSteerOtherConversation()
            throws Exception {
        var gate = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var turns = new AtomicInteger();
        String other = store.conversation(project, "B");
        agent(
                (messages, tools) -> {
                    if (turns.getAndIncrement() == 0) {
                        started.countDown();
                        try {
                            assertTrue(gate.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                        return finalText("旧答复");
                    }
                    if ("别的对话".equals(messages.getLast().text())) {
                        assertFalse(messages.stream().anyMatch(m -> "纠正".equals(m.text())));
                        return finalText("B 的答复");
                    }
                    assertEquals("纠正", messages.getLast().text());
                    assertFalse(messages.stream().anyMatch(m -> "别的对话".equals(m.text())));
                    return finalText("新答复");
                },
                new Guest(),
                4);
        var first = agent.receive(conversation, "first", "任务");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        var correction = agent.receive(conversation, "fix", "纠正");
        var waiting = agent.receive(other, "other", "别的对话");
        assertEquals(first.runId(), correction.runId());
        assertEquals(RunState.QUEUED, store.run(waiting.runId()).state());
        assertFalse(waiting.newlyStarted());
        assertEquals(waiting.runId(), agent.start(other));
        gate.countDown();
        await(() -> store.run(first.runId()).state() == RunState.COMPLETED);
        assertEquals(
                List.of("任务", "纠正", "新答复"),
                store.timeline(conversation).stream().map(m -> m.get("text")).toList());
        await(() -> store.run(waiting.runId()).state() == RunState.COMPLETED);
        assertEquals(List.of("别的对话", "B 的答复"), store.timeline(other).stream().map(row -> row.get("text")).toList());
        var repeated = agent.receive(conversation, "first", "任务");
        assertEquals(first.sequence(), repeated.sequence());
        assertEquals(first.runId(), repeated.runId());
        assertFalse(repeated.newlyStarted());
    }

    @Test
    void correctionBetweenToolsPreservesOriginalIdArgumentsReasoningAndPairsEveryResult()
            throws Exception {
        var guest = new Guest();
        guest.during = () -> agent.receive(conversation, "fix", "现在只需要解释");
        var turns = new AtomicInteger();
        agent(
                (history, tools) -> {
                    if (turns.getAndIncrement() == 0) {
                        return new AgentProtocol.Reply(
                                "",
                                List.of(tool("provider-A"), tool("provider-B"),
                                        lookup("provider-C", "{\"kind\":\"history\"}")),
                                1L,
                                null,
                                "original reasoning");
                    }
                    var a =
                            history.stream()
                                    .filter(m -> m.role().equals("assistant"))
                                    .findFirst()
                                    .orElseThrow();
                    assertEquals("original reasoning", a.reasoningContent());
                    assertEquals("{\"command\": \"echo value\"}", a.calls().getFirst().arguments());
                    var results = history.stream().filter(m -> m.role().equals("tool")).toList();
                    assertEquals(
                            List.of("provider-A", "provider-B", "provider-C"),
                            results.stream().map(AgentProtocol.Message::callId).toList());
                    assertTrue(results.get(1).text().contains("\"notStarted\":true"));
                    assertTrue(results.get(2).text().contains("\"notStarted\":true"));
                    assertEquals("现在只需要解释", history.getLast().text());
                    return finalText("已解释");
                },
                guest,
                4);
        String id = agent.receive(conversation, "1", "任务").runId();
        await(() -> store.run(id).state() == RunState.COMPLETED);
        assertEquals(1, guest.executions.get());
        assertEquals(1, guest.preparations.get());
    }

    @Test
    void unknownHistoricalEffectReleasesOnlyAfterProofAndCapturedBytesRemainScoped()
            throws Exception {
        var ack = store.receive(conversation, "1", "开始", 4);
        var snap = store.next(ack.runId());
        store.assistant(
                ack.runId(), new AgentProtocol.Reply("", List.of(tool("one")), 1L, null, "r"));
        var call = store.pending(ack.runId()).getFirst();
        var guest = new Guest();
        guest.canProve = false;
        guest.exit = null;
        store.prepare(call, guest.prepare(snap.run(), call));
        store.admit(call);
        store.capture(call.id(), "stderr", "abcdefgh".getBytes(StandardCharsets.UTF_8));
        var active = store.activeTools(conversation).getFirst();
        assertEquals(call.providerId(), active.get("provider_id"));
        assertEquals(ack.runId(), active.get("run_id"));
        assertEquals(store.timeline(conversation).getLast().get("seq"), active.get("assistant_seq"));
        assertEquals("abc", store.excerpt(call.id(), 3).stderr());
        assertTrue(store.excerpt(call.id(), 3).truncated());
        assertThrows(
                WorkbenchRejection.class,
                () -> store.output(store.conversation(project, "B"), call.id(), 0, 8));
        agent(
                (m, t) -> {
                    throw new AssertionError("恢复不会重跑模型");
                },
                guest,
                4);
        agent.startup();
        await(() -> store.run(ack.runId()).state() == RunState.BLOCKED);
        assertEquals(1, store.owners().size());
        guest.canProve = true;
        agent.recover(ack.runId());
        await(() -> store.run(ack.runId()).state() == RunState.PAUSED);
        assertTrue(store.owners().isEmpty());
        assertEquals(0, guest.executions.get());
        var output = store.output(conversation, call.id(), 2, 3);
        assertEquals(true, output.get("gap"));
        assertEquals(5L, output.get("next"));
        assertTrue(
                store.timeline(conversation)
                        .getLast()
                        .get("text")
                        .toString()
                        .contains("\"exit\":null"));
    }

    @Test
    void pauseContinueAndExplicitStopPreserveHistoryWithoutCandidate() throws Exception {
        var turns = new AtomicInteger();
        var guest = new Guest();
        agent(
                (m, t) ->
                        turns.getAndIncrement() == 0
                                ? new AgentProtocol.Reply("", List.of(tool("a")), 1L, null, "r")
                                : finalText("完成"),
                guest,
                1);
        var ack = agent.receive(conversation, "key", "task");
        await(() -> store.run(ack.runId()).state() == RunState.PAUSED);
        assertThrows(WorkbenchRejection.class, () -> agent.start(conversation));
        assertEquals(ack.runId(), agent.start(conversation, 2));
        await(() -> store.run(ack.runId()).state() == RunState.COMPLETED);
        assertEquals(1, guest.executions.get());
        assertTrue(store.owners().isEmpty());
        var next = store.receive(conversation, "next", "stop", 1);
        store.stop(next.runId());
        agent.recover(next.runId());
        await(() -> store.run(next.runId()).state() == RunState.STOPPED);
    }

    @Test
    void protocolFailurePreservesItsClassifiedCauseAndReportedUsageAfterContinuation() throws Exception {
        var turns = new AtomicInteger();
        var model = new AgentModelPort() {
            public AgentProtocol.Reply call(List<AgentProtocol.Message> history, List<AgentProtocol.ToolSpec> tools) {
                if (turns.getAndIncrement() == 0) {
                    throw new AgentModelFailure(AgentModelFailure.Reason.RESPONSE_TRUNCATED,
                            new AgentModelFailure.Response(true, true, true, AgentModelFailure.FinishReason.LENGTH,
                                    0, 4096, 4500L));
                }
                return finalText("完成");
            }
            public List<Map<String, Object>> drainDiagnostics() {
                return List.of(Map.of("attempt", 1, "category", "SUCCESS", "httpStatus", 200, "durationMs", 5L));
            }
        };
        agent(model, new Guest(), 3);
        String id = agent.receive(conversation, "request", "测试输出预算").runId();
        await(() -> store.run(id).state() == RunState.PAUSED);
        var paused = store.runs(conversation).getFirst();
        String detail = paused.get("detail").toString();
        assertTrue(detail.contains("RESPONSE_TRUNCATED") && detail.contains("LENGTH") && detail.contains("4096"));
        assertEquals(4500, paused.get("tokens"));
        assertEquals(id, agent.start(conversation));
        await(() -> store.run(id).state() == RunState.COMPLETED);
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + temp.resolve("control.db"));
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(source);
        assertEquals(detail, jdbc.queryForObject(
                "SELECT failure_detail FROM model_attempt WHERE run_id=? AND failure_detail IS NOT NULL", String.class, id));
        assertEquals(4501, store.runs(conversation).getFirst().get("tokens"));
    }

    @Test
    void wholeTaskLimitSurvivesQueuingAndPassesTwentyFourWithoutContinuation() throws Exception {
        var turns = new AtomicInteger();
        var guest = new Guest();
        agent((messages, tools) -> {
            int turn = turns.incrementAndGet();
            return turn == 27 ? finalText("完成")
                    : new AgentProtocol.Reply("", List.of(tool("call-" + turn)), 1L, null, "r");
        }, guest, 2);
        String occupied = store.receive(conversation, "active", "先占用", 2).runId();
        String queued = store.conversation(project, "排队的任务");
        String run = agent.receive(queued, "key", "处理整个任务", 27).runId();
        assertEquals(RunState.QUEUED, store.run(run).state());
        assertThrows(WorkbenchRejection.class, () -> agent.receive(queued, "key", "处理整个任务", 28));
        store.state(occupied, RunState.COMPLETED, "完成");
        assertEquals(run, agent.start(queued));
        await(() -> store.run(run).state() == RunState.COMPLETED);
        var usage = store.runs(queued).getFirst();
        assertEquals(27, usage.get("requests"));
        assertEquals(27, usage.get("tokens"));
        assertEquals(27, usage.get("allowance"));
        assertEquals(26, guest.executions.get());
    }

    @Test
    void closeWaitsForAnInterruptedWorkerToFinishItsDatabaseWrites() throws Exception {
        var started = new CompletableFuture<Thread>();
        var interrupted = new CountDownLatch(1);
        var finish = new Semaphore(0);
        agent((messages, tools) -> {
            started.complete(Thread.currentThread());
            try {
                finish.acquire();
            } catch (InterruptedException shutdown) {
                interrupted.countDown();
                finish.acquireUninterruptibly();
            }
            return finalText("结束");
        }, new Guest(), 2);

        String run = agent.receive(conversation, "shutdown", "结束后保存结果", 2).runId();
        Thread worker = started.get(5, TimeUnit.SECONDS);
        var closing = CompletableFuture.supplyAsync(() -> {
            agent.close();
            return store.run(run).state();
        });
        try {
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> closing.get(200, TimeUnit.MILLISECONDS));
        } finally {
            finish.release();
            worker.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertEquals(RunState.COMPLETED, closing.get(5, TimeUnit.SECONDS));
        assertFalse(worker.isAlive());
    }

    @Test
    void systemMessageUsesCurrentAdapterMetadataEvenWithPreviousIdentityClaims() {
        var model = new AgentModelPort() {
            public Identity identity() {
                return new Identity("fixture-adapter", "https://model.example", "changeable-id", "MAX");
            }
            public AgentProtocol.Reply call(List<AgentProtocol.Message> messages, List<AgentProtocol.ToolSpec> tools) {
                throw new AssertionError("构造系统消息无需发出请求");
            }
        };
        var run = store.receive(conversation, "id", "此前答复称自己来自其他提供方", 2);
        var context = new ConversationContext(store, model, (m, t) -> 10, new AgentContextBudget(10000, 200, .9));
        String system = context.build(store.next(run.runId())).getFirst().text();
        for (String fact : List.of("fixture-adapter", "https://model.example", "changeable-id", "MAX", "无法在本地独立核实")) {
            assertTrue(system.contains(fact));
        }
    }

    @Test
    void lossySemanticSummaryCannotRemoveUserAcceptanceConditionsOrPromoteTheirRole() {
        String id = store.receive(conversation, "first", "完成 overdue、summary、return 和测试", 30).runId();
        for (int i = 0; i < 4; i++) {
            store.next(id);
            store.receive(conversation, "update-" + i, "修正 " + i, 30);
        }
        store.next(id);
        store.receive(conversation, "json", "summary --format json 的字段为 reader、open、overdue", 30);
        var frozen = store.next(id);
        long through = frozen.context().records().getLast().seq();
        store.summarize(conversation, frozen.context().version(), through, "只做 overdue");
        store.receive(conversation, "tail", "完成所有步骤后报告", 30);
        var snapshot = store.next(id);
        AgentModelPort unused = (m, t) -> { throw new AssertionError("无需调用摘要服务"); };
        var context = new ConversationContext(store, unused, (m, t) -> 10, new AgentContextBudget(10000, 500, .9));
        var messages = context.build(snapshot);
        assertEquals(List.of("完成 overdue、summary、return 和测试", "修正 0", "修正 1", "修正 2", "修正 3",
                        "summary --format json 的字段为 reader、open、overdue", "完成所有步骤后报告"),
                messages.stream().filter(m -> m.role().equals("user")).map(AgentProtocol.Message::text).toList());
        assertFalse(messages.getFirst().text().contains("--format json"));
    }

    @Test
    void compactionPublishesOnlyFrozenPrefixAndRetainsMessagesArrivingDuringSummary() {
        var ack = store.receive(conversation, "begin", "原目标", 50);
        for (int i = 0; i < 13; i++) {
            store.next(ack.runId());
            store.assistant(
                    ack.runId(),
                    new AgentProtocol.Reply("", List.of(tool("c" + i)), 1L, null, "r"));
            var pending = store.pending(ack.runId()).getFirst();
            store.result(pending, "observation ".repeat(8), 0, false);
        }
        var frozen = store.next(ack.runId());
        var originalCount = store.timeline(conversation).size();
        AgentModelPort summarize =
                (messages, tools) -> {
                    store.receive(conversation, "during", "压缩时收到的修正", 50);
                    return checkpoint(messages, "目标、原调用结果与剩余工作");
                };
        AgentTokenCounter counter =
                (messages, tools) ->
                        messages.stream()
                                .mapToLong(m -> m.text() == null ? 15 : m.text().length() + 12)
                                .sum();
        var ctx =
                new ConversationContext(
                        store, summarize, counter, new AgentContextBudget(2400, 100, .60));
        assertTrue(ctx.build(frozen).isEmpty());
        var latest = store.next(ack.runId());
        assertTrue(latest.context().through() > 0);
        assertEquals("压缩时收到的修正", latest.context().records().getLast().message().text());
        assertEquals(originalCount + 1, store.timeline(conversation).size());
        assertNotEquals("tool", latest.context().records().getFirst().message().role());
    }

    @Test
    void failedCompactionUsesFittingContextAndPausesWhenMandatoryInputCannotFit() {
        var ack = store.receive(conversation, "1", "必须保留".repeat(50), 10);
        var snapshot = store.next(ack.runId());
        var model =
                (AgentModelPort)
                        (m, t) -> {
                            throw new IllegalStateException("summary unavailable");
                        };
        var fits =
                new ConversationContext(
                        store, model, (m, t) -> 180, new AgentContextBudget(250, 50, .5));
        assertFalse(fits.build(snapshot).isEmpty());
        var tooSmall =
                new ConversationContext(
                        store, model, (m, t) -> 500, new AgentContextBudget(250, 50, .5));
        assertTrue(tooSmall.build(snapshot).isEmpty());
        assertEquals(RunState.PAUSED, store.run(ack.runId()).state());
        assertEquals(1, store.timeline(conversation).size());
    }

    @Test
    void lossyFallbackKeepsLastCorrectionAndOriginalPairedRecords() {
        var ack = store.receive(conversation, "first", "原用户任务", 12);
        for (int i = 0; i < 12; i++) {
            store.next(ack.runId());
            store.assistant(
                    ack.runId(),
                    new AgentProtocol.Reply("", List.of(tool("original-" + i)), 1L, null, "r"));
            store.result(store.pending(ack.runId()).getFirst(), "留存的完整输出".repeat(28), 0, false);
        }
        store.receive(conversation, "next", "保留刚才的修正", 12);
        var frozen = store.next(ack.runId());
        int size = store.timeline(conversation).size();
        var attempts = new AtomicInteger();
        AgentModelPort model =
                (m, t) -> {
                    attempts.incrementAndGet();
                    throw new com.ayywl.delveforge.application.agent.AgentModelFailure(
                            com.ayywl.delveforge.application.agent.AgentModelFailure.Reason
                                    .RESPONSE_TRUNCATED);
                };
        AgentTokenCounter counter = (messages, tools) -> tools.isEmpty() ? 80 : messages.stream()
                .mapToLong(m -> m.text().length() + 10L).sum();
        var ctx = new ConversationContext(store, model, counter, new AgentContextBudget(1650, 100, .8));
        var view = ctx.build(frozen);
        assertFalse(view.isEmpty());
        assertTrue(view.getFirst().text().contains("历史引用"));
        assertEquals(1, attempts.get());
        var next = store.next(ack.runId());
        assertEquals(0, next.context().through());
        assertEquals("", next.context().summary());
        assertEquals(List.of("原用户任务", "保留刚才的修正"), view.stream()
                .filter(message -> message.role().equals("user")).map(AgentProtocol.Message::text).toList());
        assertEquals(view, ctx.build(next));
        assertEquals(1, attempts.get());
        assertEquals(size, store.timeline(conversation).size());
        assertEquals(
                12,
                store.timeline(conversation).stream()
                        .filter(row -> "tool".equals(row.get("role")))
                        .count());
        assertFalse(ctx.build(next).isEmpty());
    }

    @Test
    void repeatedSummariesAcrossRunsKeepCurrentCorrectionsAndRecentPreviousInputs() {
        String prior = store.receive(conversation, "old-0", "此前要求 0", 40).runId();
        for (int i = 1; i <= 4; i++) {
            store.receive(conversation, "old-" + i, "此前要求 " + i, 40);
        }
        store.next(prior);
        store.assistant(prior, finalText("上次完成"));
        String current = store.receive(conversation, "current", "新任务", 40).runId();
        var expected = new ArrayList<>(List.of("此前要求 0", "此前要求 1", "此前要求 2", "此前要求 3", "此前要求 4", "新任务"));
        var summaries = new AtomicInteger();
        AgentModelPort model = (messages, tools) -> {
            assertTrue(tools.isEmpty());
            summaries.incrementAndGet();
            return checkpoint(messages, "执行摘要 " + summaries.get());
        };
        AgentTokenCounter counter = (messages, tools) -> messages.stream()
                .mapToLong(message -> 10L + (message.text() == null ? 0 : message.text().length())).sum();
        var budget = new AgentContextBudget(7200, 200, .40);
        var context = new ConversationContext(store, model, counter, budget);
        for (int round = 0; round < 3; round++) {
            for (int step = 0; step < 8; step++) {
                String key = round + "-" + step;
                store.receive(conversation, key, "本轮要求 " + key, 40);
                expected.add("本轮要求 " + key);
                store.next(current);
                store.assistant(current, new AgentProtocol.Reply("", List.of(tool(key)), 1L, null, ""));
                store.result(store.pending(current).getFirst(), "结果".repeat(230), 0, false);
            }
            var before = store.next(current);
            assertTrue(context.build(before).isEmpty());
            assertTrue(store.next(current).context().through() > before.context().through());
        }
        var messages = context.build(store.next(current));
        assertEquals(3, summaries.get());
        assertEquals(expected, messages.stream().filter(m -> m.role().equals("user")).map(AgentProtocol.Message::text).toList());
        assertTrue(counter.countPromptTokens(messages, ConversationContext.TOOLS) < budget.triggerTokens());
        assertEquals(24, store.timeline(conversation).stream().filter(row -> "tool".equals(row.get("role"))).count());
        assertEquals(30, store.timeline(conversation).stream().filter(row -> "user".equals(row.get("role"))).count());
    }

    @Test
    void fallbackFitsLongRequirementsOnceAcrossManyCorrections() {
        String run = store.receive(conversation, "initial", "保留原始内容".repeat(70), 40).runId();
        for (int i = 0; i < 5; i++) {
            store.receive(conversation, "request-" + i, "补充条件 " + i + "较长原文".repeat(70), 40);
            store.next(run);
            store.assistant(run, new AgentProtocol.Reply("", List.of(tool("call-" + i)), 1L, null, ""));
            store.result(store.pending(run).getFirst(), "命令输出".repeat(260), 0, false);
        }
        var snapshot = store.next(run);
        var original = store.timeline(conversation);
        AgentTokenCounter counter = (messages, tools) -> messages.stream()
                .mapToLong(message -> 10L + (message.text() == null ? 0 : message.text().length()))
                .sum();
        AgentModelPort unavailable = (messages, tools) -> {
            throw new AgentModelFailure(AgentModelFailure.Reason.PROVIDER_CALL_FAILED);
        };
        var budget = new AgentContextBudget(4100, 120, .95);
        var context = new ConversationContext(store, unavailable, counter, budget);
        var view = context.build(snapshot);
        assertEquals(RunState.RUNNING, store.run(run).state());
        assertEquals(0, store.next(run).context().through());
        assertFalse(view.isEmpty());
        assertTrue(counter.countPromptTokens(view, ConversationContext.TOOLS) <= budget.usableInputTokens());
        var expected = original.stream().filter(r -> "user".equals(r.get("role"))).map(r -> r.get("text")).toList();
        assertEquals(expected, view.stream().filter(m -> m.role().equals("user")).map(AgentProtocol.Message::text).toList());
        assertFalse(view.getFirst().text().contains("补充条件"));
        assertEquals(original, store.timeline(conversation));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PROPOSED", "PREPARED", "ADMITTED", "CAPTURED", "RESULT"})
    void recoveryAtEachPersistedBoundaryKeepsOneReceiptAndAnotherProjectsQueue(String point) throws Exception {
        String run = store.receive(conversation, "start", "检查项目 A", 6).runId();
        var snapshot = store.next(run);
        store.assistant(run, new AgentProtocol.Reply("", List.of(tool("original")), 1L, null, ""));
        var call = store.pending(run).getFirst();
        var guest = new Guest();
        guest.exit = null;
        if (!point.equals("PROPOSED")) {
            assertTrue(store.prepare(call, guest.prepare(snapshot.run(), call)));
        }
        if (List.of("ADMITTED", "CAPTURED", "RESULT").contains(point)) {
            assertTrue(store.admit(call));
        }
        if (point.equals("CAPTURED") || point.equals("RESULT")) {
            store.capture(call.id(), "stdout", "一次效果".getBytes(StandardCharsets.UTF_8));
        }
        if (point.equals("RESULT")) {
            store.result(call, "{\"exit\":0}", 0, false);
        }
        String second = store.beginProject("第二个项目", null);
        store.projectResult(second, files.prepare(second, null), null);
        String other = store.conversation(second, "B");
        String otherRun = store.receive(other, "waiting", "只属于 B 的任务", 6).runId();
        assertEquals(RunState.RUNNING, store.run(otherRun).state());
        agent((messages, tools) -> {
            assertEquals("只属于 B 的任务", messages.getLast().text());
            return finalText("B 独立完成");
        }, guest, 6);
        agent.startup();
        await(() -> store.run(run).state() == RunState.PAUSED);
        var receipts = store.timeline(conversation).stream().filter(r -> "tool".equals(r.get("role"))).toList();
        assertEquals(1, receipts.size());
        var receipt = json.readTree(receipts.getFirst().get("text").toString());
        if (point.equals("PROPOSED") || point.equals("PREPARED")) {
            assertTrue(receipt.path("notStarted").asBoolean());
        } else if (point.equals("RESULT")) {
            assertEquals(0, receipt.get("exit").intValue());
        } else {
            assertTrue(receipt.get("exit").isNull());
            assertTrue(receipt.get("outputGap").asBoolean());
            assertEquals(point.equals("CAPTURED") ? "一次效果" : "", receipt.get("stdout").textValue());
        }
        assertEquals(0, guest.executions.get());
        await(() -> store.run(otherRun).state() == RunState.COMPLETED);
        assertEquals("只属于 B 的任务", store.timeline(other).getFirst().get("text"));
    }

    @Test
    void stopDuringAdmittedCommandPairsRemainingCallsAndReleasesOnlyAfterTermination()
            throws Exception {
        var running = new CountDownLatch(1);
        var terminated = new CountDownLatch(1);
        var guest =
                new Guest() {
                    @Override
                    public End reconcile(Workbench.Call call, boolean stop) {
                        if (stop) {
                            terminated.countDown();
                        }
                        return new End(terminated.getCount() == 0, 143, "已核对停止");
                    }
                };
        guest.during =
                () -> {
                    running.countDown();
                    try {
                        assertTrue(terminated.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                };
        agent(
                (m, t) ->
                        new AgentProtocol.Reply(
                                "", List.of(tool("first"), tool("second")), 1L, null, "r"),
                guest,
                4);
        var ack = agent.receive(conversation, "request", "开始任务");
        assertTrue(running.await(5, TimeUnit.SECONDS));
        assertEquals(1, store.owners().size());
        agent.stop(ack.runId());
        await(() -> store.run(ack.runId()).state() == RunState.STOPPED);
        assertEquals(1, guest.executions.get());
        assertTrue(store.owners().isEmpty());
        var paired =
                store.timeline(conversation).stream()
                        .filter(r -> "tool".equals(r.get("role")))
                        .toList();
        assertEquals(
                List.of("first", "second"),
                paired.stream().map(r -> r.get("provider_id")).toList());
        assertTrue(paired.get(1).get("text").toString().contains("notStarted"));
    }
}
