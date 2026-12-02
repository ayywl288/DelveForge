package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.workbench.ConversationAgent;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchChanges.Part;
import com.ayywl.delveforge.application.workbench.WorkbenchModels;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.SqliteWorkbench;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 首帧与旧 GET 使用相同公开投影，增量只读已失效的范围。每个连接只保存两个游标和活动工具。 */
@Component
final class ConversationFeed {
    static final int PAGE_SIZE = 32;

    record Scope(String conversation, String project) {}

    record Cursor(long record, long input, Map<String, Map<String, Object>> tools) {}

    record Frame(Map<String, Object> fields, Cursor cursor, Set<Part> more) {}

    record Foreground(String projectId, String conversationId, String state) {}

    private record Preview(List<Workbench.ConversationPreview> candidates, boolean maintaining) {}

    private record Read(Frame frame, Preview preview) {}

    private final SqliteWorkbench store;
    private final WorkbenchModels models;
    private final ConversationAgent agent;

    ConversationFeed(SqliteWorkbench store, WorkbenchModels models, ConversationAgent agent) {
        this.store = store;
        this.models = models;
        this.agent = agent;
    }

    Scope scope(String conversation) {
        // project_id 在对话创建后固定。先确定订阅范围，所有可变事实均在登记后读取。
        return new Scope(conversation, store.projectOf(conversation));
    }

    Frame snapshot(Scope scope, boolean navigation) {
        String id = scope.conversation();
        Read read = store.readSnapshot(() -> {
            var fields = new LinkedHashMap<String, Object>();
            var messages = store.timeline(id);
            var tools = store.activeTools(id);
            fields.put("messages", messages);
            fields.put("runs", store.runs(id));
            fields.put("activeTools", tools);
            fields.put("foregrounds", foregrounds());
            model(id, fields);
            if (navigation) {
                fields.put("projects", store.projects());
                fields.put("conversations", store.conversations(scope.project()));
            }
            long record = 0;
            long input = 0;
            for (var message : messages) {
                if ("pending".equals(message.get("role"))) {
                    input = Math.max(input, seq(message));
                } else {
                    record = Math.max(record, seq(message));
                }
            }
            return new Read(new Frame(fields, new Cursor(record, input, index(tools)), Set.of()), preview(scope));
        });
        return finish(read);
    }

    Frame update(Scope scope, Cursor cursor, Set<Part> parts, Set<String> runs, Set<String> invocations) {
        return finish(store.readSnapshot(() -> {
            var fields = new LinkedHashMap<String, Object>();
            var more = EnumSet.noneOf(Part.class);
            var messages = new ArrayList<Map<String, Object>>();
            String id = scope.conversation();
            long record = cursor.record();
            long input = cursor.input();
            if (parts.contains(Part.RECORDS)) {
                var rows = store.recordsAfter(id, record, PAGE_SIZE);
                record = append(rows, record, messages, more, Part.RECORDS);
            }
            if (parts.contains(Part.INPUTS)) {
                var rows = store.pendingAfter(id, input, PAGE_SIZE);
                input = append(rows, input, messages, more, Part.INPUTS);
            }
            if (!messages.isEmpty()) {
                fields.put("messages", messages);
            }
            if (!runs.isEmpty()) {
                fields.put("runs", runs.stream().map(run -> store.publicRun(id, run)).toList());
            }
            var tools = cursor.tools();
            if (!invocations.isEmpty()) {
                tools = new LinkedHashMap<>(tools);
                var changed = new ArrayList<Map<String, Object>>();
                var removed = new ArrayList<String>();
                for (String invocation : invocations) {
                    var active = store.activeTools(id, invocation);
                    if (active.isEmpty()) {
                        if (tools.remove(invocation) != null) {
                            removed.add(invocation);
                        }
                    } else {
                        var row = active.getFirst();
                        if (!row.equals(tools.put(invocation, row))) {
                            changed.add(row);
                        }
                    }
                }
                if (!changed.isEmpty()) {
                    fields.put("activeTools", changed);
                }
                if (!removed.isEmpty()) {
                    fields.put("removedActiveToolIds", removed);
                }
            }
            if (parts.contains(Part.FOREGROUNDS)) {
                fields.put("foregrounds", foregrounds());
            }
            if (parts.contains(Part.MODEL) || parts.contains(Part.CATALOG)) {
                model(id, fields);
            }
            if (parts.contains(Part.CATALOG)) {
                fields.put("catalogChanged", true);
            }
            if (parts.contains(Part.PROJECTS)) {
                fields.put("projects", store.projects());
            }
            if (parts.contains(Part.CONVERSATIONS)) {
                fields.put("conversations", store.conversations(scope.project()));
            }
            boolean environment = parts.contains(Part.ENVIRONMENT);
            if (environment || parts.contains(Part.INVENTORY)) {
                fields.put("environmentChanged", true);
            }
            var frame = new Frame(fields, new Cursor(record, input, tools), more);
            return new Read(frame, environment || parts.contains(Part.PREVIEWS) ? preview(scope) : null);
        }));
    }

    private static long append(List<Map<String, Object>> rows, long cursor, List<Map<String, Object>> messages,
            Set<Part> more, Part part) {
        if (rows.size() == PAGE_SIZE) {
            more.add(part);
        }
        messages.addAll(rows);
        return rows.isEmpty() ? cursor : seq(rows.getLast());
    }

    private static long seq(Map<String, Object> row) {
        return ((Number) row.get("seq")).longValue();
    }

    private static Map<String, Map<String, Object>> index(List<Map<String, Object>> tools) {
        var result = new LinkedHashMap<String, Map<String, Object>>();
        tools.forEach(tool -> result.put((String) tool.get("id"), tool));
        return result;
    }

    private List<Foreground> foregrounds() {
        return store.owners().stream()
                .map(run -> new Foreground(run.projectId(), run.conversationId(), run.state().name())).toList();
    }

    private void model(String id, Map<String, Object> fields) {
        var frozen = store.activeModel(id);
        var choice = frozen == null ? store.modelChoice(id) : frozen.choice();
        WorkbenchModels.View info = null;
        try {
            info = frozen == null ? models.preview(choice) : models.describe(frozen);
        } catch (WorkbenchRejection unknownModel) {
            // 退役的选择仍可展示历史并更换模型。
        }
        fields.put("model", choice);
        fields.put("modelInfo", info);
    }

    private Preview preview(Scope scope) {
        return new Preview(store.conversationPreviews(scope.conversation()), !store.maintenance(scope.project()).isEmpty());
    }

    private Frame finish(Read read) {
        if (read.preview() != null) {
            Preview preview = read.preview();
            // 宿主文件登记独立于 SQLite。变化期间的通知会再次刷新此范围。
            read.frame().fields().put("activePreviewRouteIds",
                    agent.activePreviewRouteIds(preview.candidates(), preview.maintaining()).orElse(null));
        }
        return read.frame();
    }
}
