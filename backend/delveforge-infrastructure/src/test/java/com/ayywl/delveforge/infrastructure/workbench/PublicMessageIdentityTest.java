package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchChanges;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.domain.workbench.RunState;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PublicMessageIdentityTest {
    @TempDir Path root;

    private SQLiteDataSource database(String version) {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + root.resolve("control.db"));
        Flyway.configure().dataSource(source).locations("classpath:db/workbench").target(version).load().migrate();
        return source;
    }

    private String project(SqliteWorkbench store) {
        String project = store.beginProject("P", null);
        store.projectResult(project, root.toString(), null);
        return project;
    }

    @ParameterizedTest
    @ValueSource(strings = {"next", "cancel", "stop"})
    void exactSourceAndPublicSelectionsSurviveConsumptionAndReopen(String path) {
        var source = database("latest");
        var jdbc = new JdbcTemplate(source);
        // 可选 V11 公开字段夹具；V12 本身不安装 Skill 或处理选择。
        if (!jdbc.queryForList("SELECT name FROM pragma_table_info('input')", String.class).contains("selected_skills")) {
            jdbc.execute("ALTER TABLE input ADD COLUMN selected_skills TEXT");
        }
        var store = new SqliteWorkbench(source, new ObjectMapper());
        String project = project(store);
        if ("cancel".equals(path)) {
            store.receive(store.conversation(project, "owner"), "other", "T", 4);
        }
        String chat = store.conversation(project, "target");
        var ack = store.receive(chat, "R1", "T", 4);
        jdbc.update("UPDATE input SET selected_skills=? WHERE seq=?",
                "[{\"id\":\"skill-a\",\"name\":\"A\",\"scope\":\"project\",\"privateBody\":\"hidden\"}]", ack.sequence());
        var pending = store.timeline(chat).getFirst();
        assertEquals("R1", ack.requestId());
        assertEquals("input:" + ack.sequence(), ack.messageId());
        assertEquals(ack.messageId(), pending.get("messageId"));
        var skills = List.of(Map.of("id", "skill-a", "name", "A", "scope", "project"));
        assertEquals(skills, pending.get("selectedSkills"));
        switch (path) {
            case "next" -> store.next(ack.runId());
            case "cancel" -> store.cancelQueued(ack.runId());
            case "stop" -> {
                store.state(ack.runId(), RunState.PAUSED, "fixture");
                store.stop(ack.runId());
            }
            default -> throw new AssertionError(path);
        }
        var reopened = new SqliteWorkbench(source, new ObjectMapper());
        var retry = reopened.receive(chat, "R1", "T", 4);
        assertEquals(ack.messageId(), retry.messageId());
        assertEquals(ack.runId(), retry.runId());
        assertFalse(retry.newlyStarted());
        var users = reopened.recordsAfter(chat, 0, 10).stream().filter(row -> "user".equals(row.get("role"))).toList();
        assertEquals(1, users.size());
        var formal = users.getFirst();
        assertEquals(ack.messageId(), formal.get("messageId"));
        assertEquals("R1", formal.get("requestId"));
        assertEquals(skills, formal.get("selectedSkills"));
        assertEquals(formal, reopened.timeline(chat).stream().filter(row -> "user".equals(row.get("role"))).findFirst().orElseThrow());
        assertEquals(((Number) formal.get("seq")).longValue(),
                jdbc.queryForObject("SELECT record_seq FROM input WHERE seq=?", Long.class, ack.sequence()));
        assertTrue(reopened.pendingAfter(chat, 0, 10).isEmpty());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM input WHERE conversation_id=?", Integer.class, chat));
    }

    @Test
    void oldConsumedInputHasNoInferredRecordAndOnlyPendingInputAcquiresLink() {
        var old = new SqliteWorkbench(database("10"), new ObjectMapper());
        String chat = old.conversation(project(old), "legacy");
        var first = old.receive(chat, "old", "T", 4);
        old.next(first.runId());
        old.receive(chat, "pending", "T", 4);
        var upgraded = new SqliteWorkbench(database("latest"), new ObjectMapper());
        assertNull(upgraded.receive(chat, "old", "T", 4).messageId());
        var pending = upgraded.receive(chat, "pending", "T", 4);
        upgraded.next(pending.runId());
        var users = upgraded.recordsAfter(chat, 0, 10);
        assertEquals(2, users.size());
        assertEquals("record:" + users.getFirst().get("seq"), users.getFirst().get("messageId"));
        assertNull(users.getFirst().get("requestId"));
        assertEquals(pending.messageId(), users.getLast().get("messageId"));
    }

    @Test
    void invalidationRequiresCommitAndReceiptKeepsItsFirstRun() {
        var source = database("latest");
        var changes = new ArrayList<WorkbenchChanges.Part>();
        var store = new SqliteWorkbench(source, new ObjectMapper(), 2, null,
                (part, scope, key) -> changes.add(part));
        String chat = store.conversation(project(store), "C");
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        changes.clear();
        tx.executeWithoutResult(status -> {
            store.receive(chat, "R", "T", 4);
            assertTrue(changes.isEmpty());
            status.setRollbackOnly();
        });
        assertTrue(store.timeline(chat).isEmpty());
        assertTrue(changes.isEmpty());
        var ack = store.receive(chat, "R", "T", 4);
        assertTrue(changes.contains(WorkbenchChanges.Part.INPUTS));
        assertTrue(changes.contains(WorkbenchChanges.Part.FOREGROUNDS));
        changes.clear();
        store.receive(chat, "R", "T", 4);
        assertThrows(WorkbenchRejection.class, () -> store.receive(chat, "R", "changed", 4));
        assertTrue(store.claimNext().isEmpty());
        assertTrue(changes.isEmpty());
        store.state(ack.runId(), RunState.FAILED, "fixture");
        String later = store.start(chat, 4);
        assertFalse(later.equals(ack.runId()));
        store.next(later);
        assertEquals(ack.runId(), store.receive(chat, "R", "T", 4).runId());
        assertEquals(later, store.timeline(chat).getFirst().get("run_id"));
    }
}
