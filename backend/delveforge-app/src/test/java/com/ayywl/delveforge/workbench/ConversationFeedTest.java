package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.agent.AgentModelPort;
import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.workbench.ConversationAgent;
import com.ayywl.delveforge.application.workbench.ConversationContext;
import com.ayywl.delveforge.application.workbench.ExecutionEnvironment;
import com.ayywl.delveforge.application.workbench.ProjectFiles;
import com.ayywl.delveforge.application.workbench.WorkbenchChanges.Part;
import com.ayywl.delveforge.application.workbench.WorkbenchModels;
import com.ayywl.delveforge.domain.workbench.RunState;
import com.ayywl.delveforge.infrastructure.workbench.SqliteWorkbench;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Timeout(15)
class ConversationFeedTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger connections = new AtomicInteger();
    private final WorkbenchStreams streams = new WorkbenchStreams(Duration.ofMillis(20));
    private JdbcTemplate jdbc;
    private SqliteWorkbench store;
    private ConversationFeed feed;
    private ConversationFeed.Scope scope;

    @BeforeEach
    void open() {
        var database = new WorkbenchConfiguration().workbenchDatabase(root, null);
        var counted = new DelegatingDataSource(database) {
            @Override
            public Connection getConnection() throws SQLException {
                connections.incrementAndGet();
                return super.getConnection();
            }
        };
        jdbc = new JdbcTemplate(counted);
        var models = mock(WorkbenchModels.class);
        var choice = new WorkbenchModels.Choice("fixture", "fake", "off");
        when(models.initialChoice()).thenReturn(choice);
        when(models.freeze(choice)).thenReturn(new WorkbenchModels.Frozen(choice, "fixture", "", "", "",
                new com.ayywl.delveforge.application.agent.AgentContextBudget(16000, 1024, .9), "test"));
        var agent = mock(ConversationAgent.class);
        when(agent.activePreviewRouteIds(any(), anyBoolean())).thenReturn(Optional.of(List.of()));
        store = spy(new SqliteWorkbench(counted, json, 2, models, streams));
        feed = new ConversationFeed(store, models, agent);
        String project = store.beginProject("project", null);
        store.projectResult(project, root.toString(), null);
        scope = feed.scope(store.conversation(project, "visible"));
    }

    @AfterEach
    void close() {
        streams.close();
    }

    @Test
    void databaseSnapshotIsConsistentWhileAnotherConnectionCommits() throws Exception {
        var firstSelect = new CountDownLatch(1);
        var committed = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var snapshot = executor.submit(() -> store.readSnapshot(() -> {
                assertTrue(store.timeline(scope.conversation()).isEmpty());
                firstSelect.countDown();
                try {
                    assertTrue(committed.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return store.runs(scope.conversation());
            }));
            try {
                assertTrue(firstSelect.await(3, TimeUnit.SECONDS));
                store.receive(scope.conversation(), "accepted", "test", 4);
            } finally {
                committed.countDown();
            }
            assertTrue(snapshot.get(3, TimeUnit.SECONDS).isEmpty());
            assertEquals(1, store.runs(scope.conversation()).size());
        }
    }

    @Test
    void idleReadersDoNoSqlAndOtherConversationPublishesOnlyOwnership() throws Exception {
        String other = store.conversation(scope.project(), "other");
        var events = new LinkedBlockingQueue<String>();
        var initial = new CountDownLatch(1);
        var idle = new CountDownLatch(3);
        streams.register(scope).start(feed, new WorkbenchStreams.Output() {
            @Override
            public void send(String name, Map<String, Object> fields) {
                if ("snapshot".equals(name)) {
                    initial.countDown();
                } else {
                    events.add(fields.toString());
                }
            }

            @Override
            public void heartbeat() {
                idle.countDown();
            }

            @Override
            public void complete() {}
        });
        assertTrue(initial.await(3, TimeUnit.SECONDS));
        int initialReads = connections.get();
        assertTrue(idle.await(3, TimeUnit.SECONDS));
        assertEquals(initialReads, connections.get());
        var ack = store.receive(other, "other", "PRIVATE OTHER CONVERSATION", 4);
        String occupied = events.poll(3, TimeUnit.SECONDS);
        assertNotNull(occupied);
        assertTrue(occupied.contains("foregrounds") && occupied.contains(other));
        assertFalse(occupied.contains("messages") || occupied.contains("PRIVATE") || occupied.contains(ack.runId()));
        store.state(ack.runId(), RunState.STOPPED, "released");
        assertEquals("{foregrounds=[]}", events.poll(3, TimeUnit.SECONDS));
    }

    @Test
    void stalledThenDisconnectedSubscriberDoesNotRepeatOrInterruptAgentAndHostTool() throws Exception {
        var stalled = new CountDownLatch(1);
        var releaseWriter = new CountDownLatch(1);
        var slowOutput = mock(WorkbenchStreams.Output.class);
        doAnswer(call -> {
            stalled.countDown();
            try {
                assertTrue(releaseWriter.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException closed) {
                Thread.currentThread().interrupt();
            }
            return null;
        }).when(slowOutput).send(eq("snapshot"), any());
        var slow = streams.register(scope);
        slow.start(feed, slowOutput);
        assertTrue(stalled.await(3, TimeUnit.SECONDS));

        var finished = new CountDownLatch(1);
        var fast = mock(WorkbenchStreams.Output.class);
        doAnswer(call -> {
            var frame = json.valueToTree(call.getArgument(1, Map.class));
            if ("COMPLETED".equals(frame.at("/runs/0/state").asText())) {
                finished.countDown();
            }
            return null;
        }).when(fast).send(any(), any());
        streams.register(scope).start(feed, fast);

        var calls = new AtomicInteger();
        var afterTool = new CountDownLatch(1);
        var reply = new CountDownLatch(1);
        AgentModelPort model = (messages, tools) -> {
            if (calls.incrementAndGet() == 1) {
                var lookup = new AgentProtocol.ToolCall("lookup", "Lookup", "{\"kind\":\"history\"}");
                return new AgentProtocol.Reply("", List.of(lookup), 1L);
            }
            afterTool.countDown();
            try {
                assertTrue(reply.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            return new AgentProtocol.Reply("finished", List.of(), 1L);
        };
        var context = mock(ConversationContext.class);
        when(context.build(any())).thenReturn(List.of(AgentProtocol.Message.text("user", "fixture")));
        try (var agent = new ConversationAgent(store, mock(ProjectFiles.class), mock(ExecutionEnvironment.class),
                model, context, json, 4)) {
            var ack = agent.receive(scope.conversation(), "R1", "T");
            assertTrue(afterTool.await(3, TimeUnit.SECONDS));
            assertEquals(1, store.timeline(scope.conversation()).stream().filter(m -> "tool".equals(m.get("role"))).count());
            slow.close();
            releaseWriter.countDown();
            reply.countDown();
            assertTrue(finished.await(3, TimeUnit.SECONDS));

            var restored = new LinkedBlockingQueue<Map<String, Object>>();
            var reconnect = mock(WorkbenchStreams.Output.class);
            doAnswer(call -> restored.offer(call.getArgument(1))).when(reconnect).send(eq("snapshot"), any());
            streams.register(scope).start(feed, reconnect);
            var snapshot = restored.poll(3, TimeUnit.SECONDS);
            assertNotNull(snapshot);
            var view = json.valueToTree(snapshot);
            assertEquals(ack.messageId(), view.at("/messages/0/messageId").asText());
            assertEquals(4, view.get("messages").size());
            assertEquals(2, view.at("/runs/0/requests").asInt());
            assertEquals(2, calls.get());
        } finally {
            releaseWriter.countDown();
            reply.countDown();
        }
    }

    @Test
    void captureReadsOnlyOneBoundedToolAndHistoryCursorAdvancesByReturnedRows() throws Exception {
        String chat = scope.conversation();
        String run = store.receive(chat, "R1", "T", 4).runId();
        store.next(run);
        for (int i = 0; i < 300; i++) {
            append(chat, run, "old-" + i);
        }
        var proposal = new AgentProtocol.ToolCall("reusable", "Bash", "{}");
        store.assistant(run, new AgentProtocol.Reply("proposed", List.of(proposal), 1L, null, ""));
        var call = store.pending(run).getFirst();
        assertTrue(store.prepare(call, new ExecutionEnvironment.Prepared("guest", "generation", "exec")));
        assertTrue(store.admit(call));
        var first = feed.snapshot(scope, true);
        for (int i = 0; i < 6; i++) {
            store.capture(call.id(), "stdout", Character.toString('a' + i).repeat(2048).getBytes(StandardCharsets.UTF_8));
        }
        clearInvocations(store);
        var delta = feed.update(scope, first.cursor(), Set.of(Part.TOOLS), Set.of(), Set.of(call.id()));
        assertEquals(Set.of("activeTools"), delta.fields().keySet());
        var preview = json.valueToTree(delta.fields()).at("/activeTools/0/frames");
        assertEquals(4, preview.size());
        assertEquals("c".repeat(1024), preview.get(0).path("text").asText());
        assertEquals("f".repeat(1024), preview.get(3).path("text").asText());
        verify(store).activeTools(chat, call.id());
        verify(store, never()).timeline(chat);
        verify(store, never()).runs(chat);
        verify(store, never()).activeTools(chat);
        assertTrue(json.writeValueAsBytes(delta.fields()).length < 5000);
        store.result(call, json.writeValueAsString(Map.of("invocation", call.id(), "exit", 0)), 0, false);
        var end = feed.update(scope, delta.cursor(), Set.of(Part.RECORDS, Part.TOOLS), Set.of(), Set.of(call.id()));
        assertEquals(List.of(call.id()), end.fields().get("removedActiveToolIds"));
        assertEquals("tool", json.valueToTree(end.fields()).at("/messages/0/role").asText());

        var expected = new ArrayList<String>();
        for (int i = 0; i <= ConversationFeed.PAGE_SIZE; i++) {
            expected.add("new-" + i);
            append(chat, run, expected.getLast());
        }
        var page = feed.update(scope, end.cursor(), Set.of(Part.RECORDS), Set.of(), Set.of());
        assertEquals(Set.of(Part.RECORDS), page.more());
        append(chat, run, "concurrent");
        expected.add("concurrent");
        var tail = feed.update(scope, page.cursor(), page.more(), Set.of(), Set.of());
        var actual = new ArrayList<String>();
        for (var batch : List.of(page, tail)) {
            json.valueToTree(batch.fields()).get("messages").forEach(row -> actual.add(row.get("text").asText()));
        }
        assertEquals(expected, actual);
    }

    @Test
    void publicToolRecordsKeepGenericHostReceiptsWithRepeatedProviderIds() throws Exception {
        String run = store.receive(scope.conversation(), "R1", "T", 4).runId();
        store.next(run);
        var cursor = feed.snapshot(scope, false).cursor();
        for (String status : List.of("SUCCEEDED", "FAILED")) {
            var tool = new AgentProtocol.ToolCall("reused", "fixture.mcp.read", "{}");
            store.assistant(run, new AgentProtocol.Reply("", List.of(tool), 1L));
            var invocation = store.pending(run).getFirst();
            var result = Map.of("operationStatus", status, "invocation", invocation.id(), "value", Map.of("fixture", 7));
            // 固定外部回执走通用持久化路径；夹具不启动 MCP 或放宽工具准入。
            store.result(invocation, json.writeValueAsString(result), null, false);
            var update = feed.update(scope, cursor, Set.of(Part.RECORDS), Set.of(), Set.of());
            var messages = json.valueToTree(update.fields()).get("messages");
            assertEquals(2, messages.size());
            assertEquals(messages.at("/0/seq"), messages.at("/1/assistant_seq"));
            assertEquals("reused", messages.at("/1/provider_id").asText());
            assertEquals("fixture.mcp.read", messages.at("/1/tool_name").asText());
            assertEquals(json.valueToTree(result), json.readTree(messages.at("/1/text").asText()));
            cursor = update.cursor();
        }
    }

    private void append(String chat, String run, String text) {
        jdbc.update("INSERT INTO record(conversation_id,run_id,role,text,recorded_at) VALUES(?,?,'assistant',?,'now')",
                chat, run, text);
    }
}
