package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentContextBudget;
import com.ayywl.delveforge.application.agent.AgentModelPort;
import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.agent.AgentTokenCounter;
import com.ayywl.delveforge.application.workbench.ConversationAgent;
import com.ayywl.delveforge.application.workbench.ConversationContext;
import com.ayywl.delveforge.application.workbench.SkillSearch;
import com.ayywl.delveforge.application.workbench.RemoteTools;
import com.ayywl.delveforge.application.workbench.RunCapabilities;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchModels;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.domain.workbench.RunState;
import com.ayywl.delveforge.infrastructure.workbench.model.SpringWorkbenchModels;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkillsWorkbenchTest {
    @TempDir Path root;
    final SQLiteDataSource source = new SQLiteDataSource();
    final ObjectMapper json = new ObjectMapper();
    final WorkbenchModels models = mock(WorkbenchModels.class);
    final AgentContextBudget budget = new AgentContextBudget(50_000, 2000, .9);
    final WorkbenchModels.Choice choice = new WorkbenchModels.Choice("fixture", "local", "off");
    final WorkbenchModels.Frozen frozen = new WorkbenchModels.Frozen(choice, "test", "", "", "fixture", budget, "1");
    final AgentTokenCounter counter = (messages, tools) -> messages.stream().mapToLong(m -> m.text().length() + 5).sum()
            + tools.stream().mapToLong(t -> t.schema().length() + t.description().length()).sum();
    AgentModelPort model = (messages, tools) -> new AgentProtocol.Reply("done", List.of(), 1L);
    WorkbenchSkills skills;
    SqliteWorkbench store;
    JdbcTemplate jdbc;
    String project;
    String chat;
    Path directory;

    @BeforeEach
    void setup() throws IOException {
        source.setUrl("jdbc:sqlite:" + root.resolve("history.db") + "?busy_timeout=5000");
        Flyway.configure().dataSource(source).locations("classpath:db/workbench").load().migrate();
        jdbc = new JdbcTemplate(source);
        skills = new WorkbenchSkills(root);
        when(models.initialChoice()).thenReturn(choice);
        when(models.freeze(choice)).thenReturn(frozen);
        when(models.bind(frozen)).thenAnswer(invocation -> new WorkbenchModels.Binding(model, counter));
        store = open(RemoteTools.NONE);
        project = store.beginProject("project", null);
        directory = Files.createDirectories(root.resolve("projects").resolve(project));
        store.projectResult(project, directory.toString(), null);
        chat = store.conversation(project, "chat");
    }

    private SqliteWorkbench open(RemoteTools remote) {
        return new SqliteWorkbench(source, json, 2, models, skills, remote);
    }

    private Path skill(boolean local, String name, String body) throws IOException {
        Path dir = local ? directory.resolve(".agents/skills") : root.resolve("user/skills");
        Path file = Files.createDirectories(dir.resolve(name)).resolve("SKILL.md");
        Files.writeString(file, "---\nname: " + name + "\ndescription: documentation\n---\n" + body);
        return file;
    }

    @Test
    void brokenSkillKeepsHealthyCatalogAndUnrelatedSubmissionAvailable() throws IOException {
        skill(false, "healthy", "healthy instructions");
        Path broken = skill(true, "broken", "invalid instructions");
        String brokenId = "project:" + project + ":broken";
        Files.writeString(broken, "---\nname: broken\ndescription: [\n---\n");

        assertEquals(List.of("healthy"), store.skillCatalog(chat).stream().map(RunCapabilities.Skill::name).toList());
        var accepted = store.receive(chat, "clean", "Unrelated task", 8, null, List.of("user:healthy"));
        assertTrue(accepted.newlyStarted());
        assertThrows(WorkbenchRejection.class,
                () -> store.receive(chat, "blocked", "Use my broken skill", 8, null, List.of(brokenId)));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM input", Integer.class));
        assertEquals(accepted.runId(),
                store.receive(chat, "clean", "Unrelated task", 8, null, List.of("user:healthy")).runId());
    }

    @Test
    void credentialRotationDuringDiscoveryRepreparesBeforeAcceptingInput() throws Exception {
        var fixtureChoice = new WorkbenchModels.Choice("deepseek", "deepseek-flash", "high");
        var environment = Map.of("DEEPSEEK_API_KEY", "synthetic-before",
                "DELVEFORGE_CREDENTIAL_MASTER_KEY", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var remote = mock(RemoteTools.class);
        when(remote.snapshot()).thenAnswer(ignored -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new RemoteTools.Discovery(List.of(), List.of());
        });
        try (var persisted = new SpringWorkbenchModels(source, json, root, fixtureChoice, budget,
                Duration.ofSeconds(1), 100000, 100000, environment::get);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            store = new SqliteWorkbench(source, json, 2, persisted, skills, remote);
            var previous = persisted.freeze(fixtureChoice);
            var sending = workers.submit(() -> store.receive(chat, "rotation", "T", 5, null, List.of()));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                persisted.save("deepseek", "global", "", "synthetic-after");
            } finally {
                release.countDown();
            }
            var ack = sending.get(5, TimeUnit.SECONDS);
            verify(remote, times(2)).snapshot();
            var rotated = persisted.freeze(fixtureChoice);
            assertNotEquals(previous.credentialRef(), rotated.credentialRef());
            assertEquals(rotated, store.runModel(ack.runId()));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM run", Integer.class));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM input", Integer.class));
            assertEquals(ack.sequence(), store.receive(chat, "rotation", "T", 5, null, List.of()).sequence());
            verifyNoMoreInteractions(remote);
        }
    }

    @Test
    void concurrentRetriesKeepOneAcceptanceOneConsumptionAndOriginalRunAfterChanges() throws Exception {
        Path a = skill(false, "a", "first confidential body");
        skill(false, "b", "another");
        var otherConnection = open(RemoteTools.NONE);
        var ready = new CountDownLatch(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = List.of(store, otherConnection).stream().map(connection -> workers.submit(() -> {
                ready.countDown();
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                return connection.receive(chat, "q1", "T", 8, null, List.of("user:b", "user:a", "user:a"));
            })).toList();
            var first = futures.getFirst().get(8, TimeUnit.SECONDS);
            var second = futures.getLast().get(8, TimeUnit.SECONDS);
            assertEquals(first.sequence(), second.sequence());
            assertEquals(first.runId(), second.runId());
            assertEquals(1, List.of(first, second).stream().filter(Workbench.Ack::newlyStarted).count());
            assertEquals("input:" + first.sequence(), first.messageId());
            assertEquals("q1", first.requestId());
            Files.delete(a);
            store.next(first.runId());
            store.next(first.runId());
            store.assistant(first.runId(), new AgentProtocol.Reply("complete", List.of(), 1L));
            otherConnection.receive(chat, "q2", "T", 8, null, List.of("user:b"));
            var replay = otherConnection.receive(chat, "q1", "T", 8, null, List.of("user:a", "user:b"));
            assertFalse(replay.newlyStarted());
            assertEquals(first.runId(), replay.runId());
            assertEquals(first.messageId(), replay.messageId());
            assertEquals(WorkbenchRejection.Kind.BUSY, assertThrows(WorkbenchRejection.class,
                    () -> store.receive(chat, "q1", "T", 8, null, List.of("user:b"))).kind());
            assertThrows(WorkbenchRejection.class, () -> store.receive(chat, "q1", "T", 8, 8, List.of("user:a", "user:b")));
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM input", Integer.class));
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM run", Integer.class));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM record WHERE role='user' AND text='T'", Integer.class));
            var selected = json.readTree(jdbc.queryForObject("SELECT selected_skills FROM input WHERE request_id='q1'", String.class));
            assertEquals("user:a", selected.get(0).path("id").asText());
            assertEquals("user", selected.get(0).path("scope").asText());
            assertEquals("a", selected.get(0).path("name").asText());
            assertFalse(selected.toString().contains("body"));
        }
    }


    @Test
    void acceptedMetadataUsesTheSameIdentityInPendingConsumptionAndQueueCancellation() throws Exception {
        var view = new PublicTimeline(jdbc, json);
        skill(false, "a", "private-body");
        skill(false, "b", "other");
        var ack = store.receive(chat, "lost", "T", 5, null, List.of("user:a"));
        var pending = view.pending(chat, 0, 20).getFirst();
        assertEquals(ack.messageId(), pending.get("messageId"));
        assertEquals("lost", pending.get("requestId"));
        assertEquals(List.of(Map.of("id", "user:a", "name", "a", "scope", "user")), pending.get("selectedSkills"));
        var retry = store.receive(chat, "lost", "T", 5, null, List.of("user:a"));
        store.next(ack.runId());
        store.next(ack.runId());
        var formal = view.records(chat, 0, 20);
        assertEquals(1, formal.size());
        assertEquals(retry.messageId(), formal.getFirst().get("messageId"));
        assertEquals(pending.get("selectedSkills"), formal.getFirst().get("selectedSkills"));
        assertEquals("lost", formal.getFirst().get("requestId"));
        assertTrue(view.pending(chat, 0, 20).isEmpty());
        assertFalse(formal.toString().contains("private-body"));
        assertCopiedMaterial(ack.sequence(), "private-body");

        String waiting = store.conversation(project, "waiting");
        var queued = store.receive(waiting, "archive", "T", 5, null, List.of("user:b"));
        store.cancelQueued(queued.runId());
        var archived = store.timeline(waiting).stream().filter(row -> "user".equals(row.get("role"))).toList();
        assertEquals(1, archived.size());
        assertEquals(queued.messageId(), archived.getFirst().get("messageId"));
        assertEquals("archive", archived.getFirst().get("requestId"));
        assertEquals(List.of(Map.of("id", "user:b", "name", "b", "scope", "user")), archived.getFirst().get("selectedSkills"));
        assertCopiedMaterial(queued.sequence(), "other");
        store.state(ack.runId(), RunState.PAUSED, "test");
        var paused = store.receive(chat, "stop", "T", 5, null, List.of("user:b"));
        store.stop(ack.runId());
        assertCopiedMaterial(paused.sequence(), "other");
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM input WHERE consumed=1 AND record_seq IS NULL", Integer.class));
    }

    private void assertCopiedMaterial(long sequence, String marker) {
        var row = jdbc.queryForMap("""
                SELECT i.skill_material AS accepted, r.skill_material AS formal
                FROM input i JOIN record r ON r.seq=i.record_seq WHERE i.seq=?
                """, sequence);
        assertTrue(((String) row.get("accepted")).contains(marker));
        assertEquals(row.get("accepted"), row.get("formal"));
    }

    @Test
    void upgradePreservesOldSourceLessReceiptsAndFirstAcknowledgedRun() {
        var db = new SQLiteDataSource();
        db.setUrl("jdbc:sqlite:" + root.resolve("old.db"));
        Flyway.configure().dataSource(db).locations("classpath:db/workbench").target("10").load().migrate();
        var old = new SqliteWorkbench(db, json);
        String p = old.beginProject("old", null);
        old.projectResult(p, directory.toString(), null);
        String c = old.conversation(p, "old");
        var sql = new JdbcTemplate(db);
        sql.update("INSERT INTO run(id,project_id,conversation_id,state,started_at,allowance) VALUES('first',?,?,'STOPPED','1',5)", p, c);
        sql.update("INSERT INTO input(conversation_id,request_id,text,accepted_at,consumed,acknowledged_run) VALUES(?,'old','T','1',1,'first')", c);
        sql.update("INSERT INTO input(conversation_id,request_id,text,accepted_at,acknowledged_run) VALUES(?,'later','T','2','first')", c);
        Flyway.configure().dataSource(db).locations("classpath:db/workbench").load().migrate();
        var upgraded = new SqliteWorkbench(db, json);
        assertNull(upgraded.receive(c, "old", "T", 5, null, null).messageId());
        var first = upgraded.receive(c, "later", "T", 5, null, List.of());
        assertEquals("first", first.runId());
        assertEquals("input:" + first.sequence(), first.messageId());
        assertNotEquals(first.runId(), upgraded.start(c, 5));
        assertEquals(first, upgraded.receive(c, "later", "T", 5, null, null));
        assertEquals(2, sql.queryForObject("SELECT COUNT(*) FROM input", Integer.class));
    }

    @Test
    void instructionsAndCatalogUseBothScopesAndEnforceSeparateBounds() throws Exception {
        assertEquals("", skills.instructions(project, directory.toString()));
        skills.saveUserInstructions("U");
        Files.writeString(directory.resolve("AGENTS.md"), "P");
        skill(false, "shared", "user body");
        Path source = skill(true, "shared", "project body");
        skill(false, "extra", "extra body");
        var catalog = store.skillCatalog(chat);
        assertEquals(List.of("extra", "shared"), catalog.stream().map(RunCapabilities.Skill::name).toList());
        assertEquals("/opt/delveforge/user-skills/extra/SKILL.md", catalog.getFirst().path());
        var winner = catalog.getLast();
        assertEquals("project:" + project + ":shared", winner.id());
        assertEquals("/projects/" + project + "/.agents/skills/shared/SKILL.md", winner.path());
        var ack = store.receive(chat, "q1", "T", 8, null, List.of(winner.id()));
        var caps = store.capabilities(ack.runId());
        assertTrue(caps.instructions().contains("[用户 AGENTS.md]\nU"));
        assertTrue(caps.instructions().contains("[项目 AGENTS.md]\nP"));
        skills.saveUserInstructions("updated");
        Files.delete(source);
        assertFalse(store.skillCatalog(chat).stream().anyMatch(item -> item.id().equals(winner.id())));
        assertEquals(caps, open(RemoteTools.NONE).capabilities(ack.runId()));
        assertThrows(WorkbenchRejection.class, () -> store.receive(chat, "q2", "T", 8, null, List.of(winner.id())));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM input", Integer.class));
        skills.saveUserInstructions("字".repeat(10_000));
        Files.writeString(directory.resolve("AGENTS.md"), "x".repeat(3000));
        assertTrue(assertThrows(WorkbenchRejection.class, () -> skills.instructions(project, directory.toString()))
                .getMessage().contains("合计"));
        assertThrows(WorkbenchRejection.class, () -> skills.saveUserInstructions("字".repeat(11_000)));
        Files.write(directory.resolve("AGENTS.md"), new byte[] {(byte) 0xff});
        assertTrue(assertThrows(WorkbenchRejection.class, () -> skills.instructions(project, directory.toString()))
                .getMessage().contains("项目 AGENTS.md"));
        Path crowded = root.resolve("user/skills");
        for (int i = 0; i < 257; i++) {
            Files.createFile(crowded.resolve("entry" + i));
        }
        assertTrue(skills.catalog(project, directory.toString()).stream().anyMatch(s -> s.name().equals("extra")));
    }

    @Test
    void compactedSelectionRestoresSnapshotAndStillAllowsExplicitReread() throws Exception {
        skill(false, "a", "unique-body-marker");
        Path big = skill(false, "b", "large-body-marker" + "x".repeat(20_000));
        var batch = skills.select(project, directory.toString(), List.of("user:a", "user:b"), store.skillCatalog(chat), counter, 48_000);
        assertTrue(batch.material().contains("user:a"));
        assertTrue(batch.material().contains("user:b"));
        assertTrue(batch.material().contains("通过 Read"));
        assertTrue(batch.material().contains("unique-body-marker"));
        assertFalse(batch.material().contains("large-body-marker"));
        skill(false, "c", "small-after-large");
        var mixed = skills.select(project, directory.toString(), List.of("user:b", "user:c"), store.skillCatalog(chat), counter, 48_000);
        assertTrue(mixed.material().contains("small-after-large"));
        assertFalse(mixed.material().contains("large-body-marker"));
        Files.delete(big);
        var ack = store.receive(chat, "q", "exact user words", 8, null, List.of("user:a"));
        var snap = store.next(ack.runId());
        var context = new ConversationContext(store, model, counter, budget, store.capabilities(ack.runId()));
        assertEquals(1, context.build(snap).stream().filter(m -> m.text().contains("unique-body-marker")).count());
        assertEquals("exact user words", snap.context().records().getFirst().message().text());
        assertEquals(List.of("user:a"), snap.context().skillRefs());
        for (int i = 0; i < 20; i++) {
            var call = new AgentProtocol.ToolCall("work-" + i, "Bash", "{\"command\":\"local fixture\"}");
            store.assistant(ack.runId(), new AgentProtocol.Reply("", List.of(call), 1L));
            store.result(store.pending(ack.runId()).getFirst(), "evidence".repeat(340), 0, false);
        }
        store.receive(chat, "q2", "根据刚才的 Skill 继续", 8, null, null);
        AgentModelPort summaryModel = (messages, tools) -> {
            assertTrue(tools.isEmpty());
            assertFalse(messages.getLast().text().contains("unique-body-marker"));
            return WorkbenchIntegrationTest.checkpoint(messages, "继续完成任务");
        };
        var compact = new ConversationContext(store, summaryModel, counter, budget, store.capabilities(ack.runId()));
        assertTrue(compact.build(store.next(ack.runId())).isEmpty());
        var retained = store.next(ack.runId());
        assertTrue(retained.context().through() > snap.context().records().getFirst().seq());
        var after = context.build(retained);
        assertEquals(1, after.stream().filter(m -> m.text().contains("unique-body-marker")).count());
        assertTrue(store.coveredSkills("different-run", retained.context().through()).isEmpty());
        assertTrue(after.getFirst().text().contains("user:a") && after.getFirst().text().contains("重新 Read"));
        assertTrue(after.stream().anyMatch(m -> "exact user words".equals(m.text())));
        var reread = new AgentProtocol.ToolCall("again", "Read", "{\"path\":\"/opt/delveforge/user-skills/a/SKILL.md\"}");
        var reads = new AtomicInteger();
        model = (messages, tools) -> messages.stream().anyMatch(m -> "tool".equals(m.role()) && m.text().contains("unique-body-marker"))
                ? new AgentProtocol.Reply("dependent step complete", List.of(), 1L)
                : new AgentProtocol.Reply("", List.of(reread), 1L);
        var guest = new WorkbenchIntegrationTest.Guest() {
            @Override
            public void execute(Workbench.Call call, java.util.function.BiConsumer<String, byte[]> output) {
                assertEquals("Read", call.name());
                reads.incrementAndGet();
                try {
                    output.accept("stdout", Files.readAllBytes(root.resolve("user/skills/a/SKILL.md")));
                } catch (IOException failure) {
                    throw new IllegalStateException(failure);
                }
            }
        };
        store.state(ack.runId(), RunState.PAUSED, "fixture");
        try (var agent = new ConversationAgent(store, new ProjectWorkcopies(root.resolve("projects")), guest, models, json, 8)) {
            agent.start(chat);
            await(() -> store.run(ack.runId()).state() == RunState.COMPLETED);
        }
        assertEquals(1, reads.get());
        assertEquals(List.of("user:a"), store.next(ack.runId()).context().skillRefs());
    }


    @Test
    void oversizedFixedInstructionAndSchemaInputPausesWithoutAnyCompactionRequest() {
        skills.saveUserInstructions("任务".repeat(3100));
        var small = new WorkbenchModels.Frozen(choice, "test", "", "", "fixture", new AgentContextBudget(4096, 512, .8), "2");
        when(models.freeze(choice)).thenReturn(small);
        when(models.bind(small)).thenReturn(new WorkbenchModels.Binding(model, counter));
        var ack = store.receive(chat, "q", "\n  exact  \n", 6, null, null);
        var retry = store.receive(chat, "q", "\n  exact  \n", 6, null, List.of());
        assertEquals(ack.sequence(), retry.sequence());
        var context = new ConversationContext(store, model, counter, small.budget(), store.capabilities(ack.runId()));
        assertTrue(context.build(store.next(ack.runId())).isEmpty());
        assertEquals(RunState.PAUSED, store.run(ack.runId()).state());
        assertEquals(0, jdbc.queryForObject("SELECT requests FROM run", Integer.class));
        assertEquals("\n  exact  \n", jdbc.queryForObject("SELECT text FROM record WHERE role='user'", String.class));
    }

    @Test
    void partialImplicitReadRemembersOnlyThisRunsCatalogReference() throws IOException {
        skill(true, "handbook", "several pages");
        var ack = store.receive(chat, "q", "read", 8);
        store.next(ack.runId());
        var call = new AgentProtocol.ToolCall("page1", "Read", "{\"path\":\".agents/skills/handbook/SKILL.md\",\"start\":1,\"count\":1}");
        store.assistant(ack.runId(), new AgentProtocol.Reply("", List.of(call), 1L));
        store.result(store.pending(ack.runId()).getFirst(), "{\"stdout\":\"first page, eof=false\"}", 0, false);
        var current = store.next(ack.runId());
        assertEquals(List.of("project:" + project + ":handbook"), current.context().skillRefs());
        var ctx = new ConversationContext(store, model, counter, budget, store.capabilities(ack.runId()));
        assertTrue(ctx.build(current).getFirst().text().contains("一页并不表示已读完"));
        store.assistant(ack.runId(), new AgentProtocol.Reply("done", List.of(), 1L));
        String nextRun = store.receive(chat, "q2", "different task", 8).runId();
        assertEquals(List.of(), store.next(nextRun).context().skillRefs());
    }

    @Test
    void reopenedStoreUsesRegisteredDirectoryAndNeverRecreatesMissingWorkcopy() throws IOException {
        Path moved = Files.move(directory, root.resolveSibling("副本-" + project));
        try {
            directory = moved;
            jdbc.update("UPDATE project SET workcopy=? WHERE id=?", moved.toString(), project);
            skill(true, "review", "project instructions");
            assertEquals("review", open(RemoteTools.NONE).skillCatalog(chat).getFirst().name());
            Files.move(moved, root.resolve("offline"));
            assertThrows(WorkbenchRejection.class, () -> store.skillCatalog(chat));
            assertFalse(Files.exists(moved));
        } finally {
            if (Files.exists(moved)) {
                Files.move(moved, root.resolve("restored"));
            }
        }
    }

    @Test
    void modelActivityOnlyLivesBetweenAdmissionAndReturn() {
        String run = store.receive(chat, "request", "check", 4).runId();
        assertTrue(store.requestModel(run));
        assertEquals(true, store.publicRun(chat, run).get("waitingForModel"));
        assertEquals(false, open(RemoteTools.NONE).runs(chat).getFirst().get("waitingForModel"));
        store.modelReturned(run);
        assertEquals(false, store.publicRun(chat, run).get("waitingForModel"));
    }

    @Test
    void skillSearchUsesHostAdmissionAndTheFrozenDirectory() throws Exception {
        for (int n = 0; n < 12; n++) {
            skill(false, "design-" + n, "DO-NOT-EXPOSE");
        }
        var ack = store.receive(chat, "search", "search skills", 5, null, null);
        var caps = store.capabilities(ack.runId());
        assertTrue(caps.tools().stream().anyMatch(tool -> tool.name().equals("SearchSkills")));
        skill(false, "latest", "");
        store.state(ack.runId(), RunState.PAUSED, "fixture");
        var calls = new AtomicInteger();
        model = (messages, tools) -> {
            if (calls.incrementAndGet() == 1) {
                return new AgentProtocol.Reply("", List.of(
                        new AgentProtocol.ToolCall("s1", "SearchSkills", "{\"query\":\"documentation\",\"offset\":10}")), 1L);
            }
            var text = messages.getLast().text();
            assertTrue(text.contains("design-9") && text.contains("MATCHED"));
            assertFalse(text.contains("latest") || text.contains("DO-NOT-EXPOSE"));
            return new AgentProtocol.Reply("done", List.of(), 1L);
        };
        try (var agent = new ConversationAgent(store, new ProjectWorkcopies(root.resolve("projects")),
                new WorkbenchIntegrationTest.Guest(), models, json, 5)) {
            agent.start(chat);
            await(() -> store.run(ack.runId()).state() == RunState.COMPLETED);
        }
        assertEquals("HOST", jdbc.queryForObject("SELECT executor FROM invocation WHERE name='SearchSkills'", String.class));
    }

    @Test
    void tooManyDirectoryEntriesDoNotBlockOrdinaryMessages() throws IOException {
        Path dir = Files.createDirectories(root.resolve("user/skills"));
        for (int n = 0; n < 4097; n++) {
            Files.createFile(dir.resolve("entry" + n));
        }
        var run = store.receive(chat, "q", "normal", 4, null, List.of()).runId();
        var caps = store.capabilities(run);
        var page = SkillSearch.find(caps, json.readTree("{}"));
        assertFalse(page.catalogComplete());
        assertEquals("INCOMPLETE", page.status());
        assertThrows(WorkbenchRejection.class, () -> store.receive(chat, "b", "bad", 4, null, List.of("user:missing")));
    }

    @Test
    void largeCatalogBoundsOnlyAutomaticPromptAndKeepsExplicitSelection() throws IOException {
        for (int i = 0; i < 25; i++) {
            skill(false, "skill-" + i, "");
        }
        skill(false, "zzz", "full instructions");
        String run = store.receive(chat, "q", "T", 4, null, null).runId();
        var frozen = store.capabilities(run);
        String preview = frozen.catalogText(counter, budget.usableInputTokens());
        assertTrue(RunCapabilities.materialTokens(counter, preview) <= budget.usableInputTokens() / 50);
        assertFalse(preview.contains("user:zzz"));
        assertTrue(preview.contains("zzz") && preview.contains("SearchSkills"));
        String searchOnly = frozen.catalogText(counter, 5000);
        assertTrue(searchOnly.contains("SearchSkills") && !searchOnly.contains("skill-0"));
        var page = SkillSearch.find(frozen, json.readTree("{\"query\":\"zzz\"}"));
        assertEquals("zzz", page.skills().getFirst().name());
        assertTrue(page.catalogComplete());
        var first = SkillSearch.find(frozen, json.readTree("{}"));
        assertEquals(10, first.next());
        assertTrue(first.hasMore());
        var last = SkillSearch.find(frozen, json.readTree("{\"offset\":20}"));
        assertFalse(last.hasMore());
        assertEquals("zzz", last.skills().getLast().name());
        assertEquals("NO_MATCH", SkillSearch.find(frozen, json.readTree("{\"query\":\"absent\"}")).status());
        for (String invalid : List.of("null", "[]", "{\"offset\":-1}", "{\"unknown\":true}", "{\"query\":3}")) {
            assertThrows(IllegalArgumentException.class, () -> SkillSearch.find(frozen, json.readTree(invalid)));
        }
        skill(false, "new", "later");
        assertEquals(26, store.skillCatalog(chat).size());
        assertEquals(run, store.receive(chat, "q2", "more", 4, null, List.of("user:zzz")).runId());
        var ctx = new ConversationContext(store, model, counter, budget, frozen);
        assertTrue(ctx.build(store.next(run)).stream().anyMatch(m -> m.text().contains("full instructions")));
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM input", Integer.class));
    }

    @Test
    void restartClosesAdmittedRemoteCallWithUnknownOutcomeWithoutDispatchOrDocker() throws Exception {
        var spec = new RunCapabilities.RemoteTool("fixture", "read", new AgentProtocol.ToolSpec("mcp_fixture_read", "read", "{}"));
        var firstHost = mock(RemoteTools.class);
        when(firstHost.snapshot()).thenReturn(new RemoteTools.Discovery(List.of(spec), List.of()));
        store = open(firstHost);
        String run = store.receive(chat, "q", "read", 8).runId();
        store.next(run);
        store.requestModel(run);
        store.assistant(run, new AgentProtocol.Reply("", List.of(
                mcpCall("r", spec.definition().name(), "{}")), 1L));
        var original = store.pending(run).getFirst();
        assertTrue(store.admitHost(original));
        var restartedHost = mock(RemoteTools.class);
        store = open(restartedHost);
        assertTrue(store.capabilities(run).fixedMcp());
        var guest = new WorkbenchIntegrationTest.Guest();
        try (var recovered = new ConversationAgent(store, new ProjectWorkcopies(root.resolve("projects")), guest,
                models, json, 8, restartedHost)) {
            recovered.startup();
            await(() -> store.run(run).state() == RunState.PAUSED);
            assertTrue(store.pending(run).isEmpty());
            var receipt = json.readTree(jdbc.queryForObject("SELECT result FROM invocation WHERE id=?", String.class, original.id()));
            assertEquals(original.id(), receipt.path("invocation").asText());
            assertEquals("FAILED", receipt.path("operationStatus").asText());
            assertTrue(receipt.path("detail").asText().contains("结果未知"));
            assertFalse(receipt.has("notStarted"));
            assertTrue(store.timeline(chat).toString().contains(original.id()));
            assertEquals(0, guest.preparations.get() + guest.reconciliations.get());
            verifyNoInteractions(restartedHost);
        }
    }

    @Test
    void timeoutAfterQueueingWithholdsSmallCatalogueAndExplainsMissingDefinitions() throws Exception {
        var spec = new RunCapabilities.RemoteTool("fixture", "read",
                new AgentProtocol.ToolSpec("mcp_fixture_read", "read", "{}"));
        var remote = mock(RemoteTools.class);
        when(remote.snapshot()).thenReturn(new RemoteTools.Discovery(List.of(spec), List.of()));
        when(remote.catalogue(Set.of("fixture"), false)).thenReturn(new RemoteTools.Catalogue(
                List.of(), Map.of("fixture", RemoteTools.CatalogueIssue.TIMEOUT)));
        store = open(remote);
        model = (history, tools) -> {
            assertFalse(tools.contains(spec.definition()));
            assertTrue(history.getLast().text().contains("TIMEOUT"));
            assertTrue(history.stream().noneMatch(m -> m.text().contains(spec.definition().name())));
            return new AgentProtocol.Reply("目录暂时不可用", List.of(), 1L);
        };
        var guest = new WorkbenchIntegrationTest.Guest();
        try (var agent = new ConversationAgent(store, new ProjectWorkcopies(root.resolve("projects")),
                guest, models, json, 8, remote)) {
            String run = agent.receive(chat, "timeout", "read").runId();
            await(() -> store.run(run).state() == RunState.COMPLETED);
            verify(remote, never()).execute(any(), any());
            assertEquals(0, guest.executions.get());
        }
    }

    @Test
    void stopInterruptsAdmittedHostRequestAndRetainsFailureReceipt() throws Exception {
        var spec = new RunCapabilities.RemoteTool("fixture", "read", new AgentProtocol.ToolSpec("mcp_fixture_read", "read", "{}"));
        var remote = mock(RemoteTools.class);
        when(remote.snapshot()).thenReturn(new RemoteTools.Discovery(List.of(spec), List.of()));
        when(remote.catalogue(Set.of("fixture"), false))
                .thenReturn(new RemoteTools.Catalogue(List.of(spec), Map.of()));
        when(remote.valid(eq(spec), any())).thenReturn(true);
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        when(remote.execute(eq(spec), any())).thenAnswer(call -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await(6, TimeUnit.SECONDS);
            } catch (InterruptedException expected) {
                interrupted.countDown();
            }
            throw new IllegalStateException("transport outcome unknown");
        });
        store = open(remote);
        model = (history, tools) -> new AgentProtocol.Reply("", List.of(mcpCall("call", spec.definition().name(), "{}")), 1L);
        var guest = new WorkbenchIntegrationTest.Guest();
        try (var agent = new ConversationAgent(store, new ProjectWorkcopies(root.resolve("projects")), guest, models, json, 8, remote)) {
            String run = agent.receive(chat, "q", "read").runId();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            agent.stop(run);
            assertTrue(interrupted.await(4, TimeUnit.SECONDS));
            await(() -> store.run(run).state() == RunState.STOPPED);
            var receipt = json.readTree(jdbc.queryForObject("SELECT result FROM invocation", String.class));
            assertEquals("FAILED", receipt.path("operationStatus").asText());
            assertFalse(receipt.has("notStarted"));
            assertEquals(0, guest.reconciliations.get());
            verify(remote, times(1)).execute(eq(spec), any());
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean());
    }

    @Test
    void admittedRemoteResultSurvivesCorrectionAndUndispatchedSecondCallIsSkipped() throws Exception {
        var tool = new RunCapabilities.RemoteTool("fixture", "read", new AgentProtocol.ToolSpec("mcp_fixture_read", "read", "{}"));
        var calls = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var remote = new RemoteTools() {
            public List<RunCapabilities.RemoteTool> discover() { return List.of(tool); }
            public boolean valid(RunCapabilities.RemoteTool target, JsonNode arguments) { return target.equals(tool); }
            public Map<String,Object> execute(RunCapabilities.RemoteTool target, JsonNode arguments) {
                calls.incrementAndGet();
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test wait exceeded");
                    }
                } catch (InterruptedException stopped) {
                    throw new IllegalStateException(stopped);
                }
                return Map.of("text", "issue content" + "x".repeat(26_000));
            }
        };
        store = open(remote);
        var requests = new AtomicInteger();
        model = (messages, tools) -> {
            assertEquals("call_mcp_tool", tools.getLast().name());
            assertTrue(messages.stream().anyMatch(m -> m.text().contains("mcp_fixture_read")));
            if (requests.incrementAndGet() == 1) {
                return new AgentProtocol.Reply("", List.of(mcpCall("one", "mcp_fixture_read", "{}"),
                        mcpCall("two", "mcp_fixture_read", "{}")), 1L);
            }
            return new AgentProtocol.Reply("done", List.of(), 1L);
        };
        var guest = new WorkbenchIntegrationTest.Guest();
        try (var agent = new ConversationAgent(store, new ProjectWorkcopies(root.resolve("projects")), guest, models, json, 8, remote)) {
            var ack = agent.receive(chat, "q", "read");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            agent.receive(chat, "q2", "correction");
            release.countDown();
            await(() -> store.run(ack.runId()).state() == RunState.COMPLETED);
            var receipts = jdbc.queryForList("SELECT result FROM invocation ORDER BY position", String.class);
            assertEquals("SUCCEEDED", json.readTree(receipts.getFirst()).path("operationStatus").asText());
            var result = json.readTree(receipts.getFirst());
            assertTrue(result.at("/value/text").asText().startsWith("issue content"));
            assertTrue(result.at("/value/displayTruncated").asBoolean());
            String invocation = result.path("invocation").asText();
            assertEquals(invocation, result.at("/value/lookup/ref").asText());
            assertTrue((long) store.output(chat, invocation, 0, 4096).get("bytes") > 26_000);
            assertTrue(json.readTree(receipts.getLast()).path("notStarted").asBoolean());
            assertEquals(1, calls.get());
            assertEquals(0, guest.preparations.get() + guest.executions.get() + guest.reconciliations.get());
        } finally {
            release.countDown();
        }
    }

    private static AgentProtocol.ToolCall mcpCall(String call, String id, String args) {
        return new AgentProtocol.ToolCall(call, "call_mcp_tool",
                "{\"id\":\"" + id + "\",\"arguments\":" + args + "}");
    }
}
