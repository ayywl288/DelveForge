package com.ayywl.delveforge.infrastructure.workbench;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 历史 GET、SSE 首帧与游标读取共用公开字段；私有模型部件不离开宿主。 */
final class PublicTimeline {
    private static final String RECORD = """
            SELECT r.seq,r.run_id,r.role,r.text,%s AS calls,r.provider_id,COALESCE(call.name,r.tool_name) AS tool_name,r.recorded_at,
                   COALESCE('input:'||i.seq,'record:'||r.seq) AS messageId,i.request_id AS requestId,
                   call.assistant_seq, %s AS accepted_selection
            FROM record r LEFT JOIN input i ON %s AND i.conversation_id=r.conversation_id
            LEFT JOIN invocation call ON call.id=CASE WHEN r.role='tool' AND json_valid(r.text)
                THEN json_extract(r.text,'$.invocation') END AND call.run_id=r.run_id
            WHERE r.conversation_id=?
            """;
    private static final String PENDING = """
            SELECT i.seq,NULL AS run_id,'pending' AS role,i.text,'[]' AS calls,NULL AS provider_id,
                   NULL AS tool_name,i.accepted_at AS recorded_at,'input:'||i.seq AS messageId,i.request_id AS requestId,
                   NULL AS assistant_seq, %s AS accepted_selection
            FROM input i WHERE i.conversation_id=? AND i.consumed=0
            """;

    private final JdbcTemplate jdbc;
    private final boolean linked;
    private final String records;
    private final String pending;
    private final ObjectMapper json;

    PublicTimeline(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        // 历史升级夹具也通过同一存储接口建立 V7–V10 的原始事实。
        var columns = jdbc.queryForList("SELECT name FROM pragma_table_info('input')", String.class);
        linked = columns.contains("record_seq");
        String selection = columns.contains("selected_skills") ? "i.selected_skills" : "NULL";
        String calls = jdbc.queryForObject("SELECT count(*) FROM pragma_table_info('record') WHERE name='display_calls'",
                Integer.class) == 1 ? "COALESCE(r.display_calls,r.calls)" : "r.calls";
        records = RECORD.formatted(calls, selection, linked ? "i.record_seq=r.seq" : "i.seq IS NULL");
        pending = PENDING.formatted(selection);
    }

    String ackIdentityColumn() {
        String known = linked ? "consumed=0 OR record_seq IS NOT NULL" : "consumed=0";
        return "CASE WHEN " + known + " THEN 'input:'||seq END AS messageId";
    }

    void markConsumed(Object inputSeq, long recordSeq) {
        int changed = linked
                ? jdbc.update("UPDATE input SET consumed=1,record_seq=? WHERE seq=? AND consumed=0", recordSeq, inputSeq)
                : jdbc.update("UPDATE input SET consumed=1 WHERE seq=? AND consumed=0", inputSeq);
        if (changed != 1) {
            throw new IllegalStateException("用户输入未能关联已写入的记录");
        }
    }

    List<Map<String, Object>> all(String conversation) {
        return messages(records + " UNION ALL " + pending + " ORDER BY recorded_at,seq", conversation, conversation);
    }

    List<Map<String, Object>> records(String conversation, long after, int limit) {
        return messages(records + " AND r.seq>? ORDER BY r.seq LIMIT ?", conversation, after, limit);
    }

    List<Map<String, Object>> pending(String conversation, long after, int limit) {
        return messages(pending + " AND i.seq>? ORDER BY i.seq LIMIT ?", conversation, after, limit);
    }

    private List<Map<String, Object>> messages(String sql, Object... arguments) {
        var rows = jdbc.queryForList(sql, arguments);
        for (var row : rows) {
            String selection = (String) row.remove("accepted_selection");
            if ("user".equals(row.get("role")) || "pending".equals(row.get("role"))) {
                row.put("selectedSkills", publicSelection(selection));
            }
        }
        return rows;
    }

    /** 两种用户行均从接受时保存的元数据投影。仅允许显示字段离开宿主。 */
    private List<Map<String, String>> publicSelection(String selection) {
        if (selection == null) {
            return List.of();
        }
        try {
            var values = json.readTree(selection);
            if (values == null || !values.isArray()) {
                throw new IllegalStateException("已保存的 Skill 选择格式无效");
            }
            var result = new ArrayList<Map<String, String>>();
            for (var value : values) {
                if (!value.path("id").isTextual() || !value.path("name").isTextual() || !value.path("scope").isTextual()) {
                    throw new IllegalStateException("已保存的 Skill 缺少公开信息");
                }
                result.add(Map.of("id", value.get("id").textValue(), "name", value.get("name").textValue(),
                        "scope", value.get("scope").textValue()));
            }
            return result;
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("已保存的 Skill 选择无法读取");
        }
    }
}
