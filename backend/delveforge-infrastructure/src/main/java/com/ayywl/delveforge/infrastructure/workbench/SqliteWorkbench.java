package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.agent.AgentTokenCounter;
import com.ayywl.delveforge.application.workbench.ExternalAction;
import com.ayywl.delveforge.application.workbench.ExternalAction.Approval;
import com.ayywl.delveforge.application.workbench.ExternalAction.Outcome;
import com.ayywl.delveforge.application.workbench.ExternalAction.Resolution;
import com.ayywl.delveforge.application.workbench.ExternalAction.SessionAccess;
import com.ayywl.delveforge.application.workbench.ExternalAction.State;
import com.ayywl.delveforge.application.workbench.ExecutionEnvironment;
import com.ayywl.delveforge.application.workbench.McpApprovalSessions;
import com.ayywl.delveforge.application.workbench.McpToolSelection;
import com.ayywl.delveforge.application.workbench.SkillSearch;
import com.ayywl.delveforge.application.workbench.RemoteTools;
import com.ayywl.delveforge.application.workbench.RemoteTools.SessionPermit;
import com.ayywl.delveforge.application.workbench.RemoteTools.SessionScope;
import com.ayywl.delveforge.application.workbench.RunCapabilities;
import com.ayywl.delveforge.application.workbench.RunCapabilities.ExecutionPolicy;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Selection;
import com.ayywl.delveforge.application.workbench.RunCapabilities.SkillCatalog;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchChanges;
import com.ayywl.delveforge.application.workbench.WorkbenchChanges.Part;
import com.ayywl.delveforge.application.workbench.WorkbenchModels;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection.Kind;
import com.ayywl.delveforge.domain.workbench.RunState;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

public final class SqliteWorkbench implements Workbench {
    private static final String APPROVAL_PENDING = "等待批准外部操作";
    private static final String APPROVAL_CORRECTED = "新输入已使外部操作审批失效，可以继续任务";
    private static final String OWNS = "state IN ('RUNNING','STOPPING','RECONCILING','BLOCKED')";
    private static final TypeReference<List<AgentProtocol.ToolCall>> CALLS =
            new TypeReference<>() {};
    private final WorkbenchSkills skills;
    private final RemoteTools remote;
    private final McpApprovalSessions sessions = new McpApprovalSessions(Clock.systemUTC());
    private final WorkbenchModels models;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final TransactionTemplate reads;
    private final CommittedChanges changes;
    private final PublicTimeline publicTimeline;
    // 只在当前进程保留已准入但尚未返回的请求。重启后不能推断模型仍在响应。
    private final Set<String> waitingForModel = ConcurrentHashMap.newKeySet();
    private final Object writes = new Object();

    public SqliteWorkbench(DataSource source, ObjectMapper json) {
        this(source, json, 2);
    }

    public SqliteWorkbench(DataSource source, ObjectMapper json, int capacity) {
        this(source, json, capacity, null);
    }

    public SqliteWorkbench(DataSource source, ObjectMapper json, int capacity, WorkbenchModels models) {
        this(source, json, capacity, models, null, RemoteTools.NONE, WorkbenchChanges.NONE);
    }

    public SqliteWorkbench(DataSource source, ObjectMapper json, int capacity, WorkbenchModels models, WorkbenchChanges changes) {
        this(source, json, capacity, models, null, RemoteTools.NONE, changes);
    }

    public SqliteWorkbench(DataSource source, ObjectMapper json, int capacity, WorkbenchModels models,
            WorkbenchSkills skills, RemoteTools remote) {
        this(source, json, capacity, models, skills, remote, WorkbenchChanges.NONE);
    }

    public SqliteWorkbench(DataSource source, ObjectMapper json, int capacity, WorkbenchModels models,
            WorkbenchSkills skills, RemoteTools remote, WorkbenchChanges sink) {
        this.skills = skills;
        this.remote = remote;
        this.models = models;
        changes = new CommittedChanges(sink);
        if (capacity < 1 || capacity > 64) {
            throw new IllegalArgumentException("并发 Run 上限须在 1 到 64 之间");
        }
        jdbc = new JdbcTemplate(source);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        reads = new TransactionTemplate(new DataSourceTransactionManager(source));
        reads.setReadOnly(true);
        publicTimeline = new PublicTimeline(jdbc, json);
        this.json = json;
        jdbc.update("UPDATE workbench_capacity SET slots=? WHERE id=1", capacity);
        if (models != null && count("SELECT count(*) FROM run WHERE model_config IS NULL AND ("
                + OWNS + " OR state IN ('QUEUED','PAUSED'))") > 0) {
            jdbc.update("UPDATE run SET model_config=? WHERE model_config IS NULL AND ("
                    + OWNS + " OR state IN ('QUEUED','PAUSED'))", encode(models.legacyConfiguration()));
        }
    }

    @Override
    public int capacity() {
        return jdbc.queryForObject("SELECT slots FROM workbench_capacity WHERE id=1", Integer.class);
    }

    // 一个控制实例拥有环境；所有输入、执行准入与结束提交在短 SQLite 事务内排序。
    private <T> T tx(Supplier<T> operation) {
        synchronized (writes) {
            return transactions.execute(status -> operation.get());
        }
    }

    private static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    /** 所有公开 SELECT（含同 DataSource 的模型元数据）共享一个 WAL 读快照。 */
    public <T> T readSnapshot(Supplier<T> read) {
        return reads.execute(status -> read.get());
    }

    private static String now() {
        return Instant.now().toString();
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("协议序列化失败", e);
        }
    }

    private <T> T read(String value, Class<T> type) {
        if (value == null) {
            return null;
        }
        try {
            return json.readValue(value, type);
        } catch (java.io.IOException invalid) {
            throw new IllegalStateException("持久化模型配置或历史无法读取");
        }
    }

    @Override
    public WorkbenchModels.Choice modelChoice(String conversation) {
        projectOf(conversation);
        String saved = jdbc.queryForObject("SELECT model_choice FROM conversation WHERE id=?", String.class, conversation);
        return saved == null ? models.initialChoice() : read(saved, WorkbenchModels.Choice.class);
    }

    @Override
    public void selectModel(String conversation, WorkbenchModels.Choice choice) {
        tx(() -> {
            projectOf(conversation);
            if (count("SELECT count(*) FROM run WHERE conversation_id=? AND (" + OWNS
                    + " OR state IN ('QUEUED','PAUSED'))", conversation) != 0) {
                throw new WorkbenchRejection(Kind.BUSY, "当前任务已锁定模型。请先完成或结束任务。");
            }
            models.freeze(choice);
            String value = encode(choice);
            if (jdbc.update("UPDATE conversation SET model_choice=? WHERE id=? AND model_choice IS NOT ?",
                    value, conversation, value) != 0) {
                changes.mark(Part.MODEL, conversation);
            }
            return null;
        });
    }

    @Override
    public WorkbenchModels.Frozen runModel(String run) {
        return read(jdbc.queryForObject("SELECT model_config FROM run WHERE id=?", String.class, run),
                WorkbenchModels.Frozen.class);
    }

    @Override
    public WorkbenchModels.Frozen activeModel(String conversation) {
        var configs = jdbc.queryForList("SELECT model_config FROM run WHERE conversation_id=? AND ("
                + OWNS + " OR state IN ('PAUSED','QUEUED')) ORDER BY rowid DESC LIMIT 1", String.class, conversation);
        return configs.isEmpty() ? null : read(configs.getFirst(), WorkbenchModels.Frozen.class);
    }

    private List<AgentProtocol.ToolCall> decode(String calls) {
        try {
            return json.readValue(calls, CALLS);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("持久化工具调用不可读", e);
        }
    }

    @Override
    public String beginProject(String name, String source) {
        String project = id();
        tx(
                () ->
                        jdbc.update(
                                "INSERT INTO project(id,name,source,state,created_at)"
                                        + " VALUES(?,?,?,'IMPORTING',?)",
                                project,
                                name,
                                source,
                                now()));
        changes.mark(Part.PROJECTS, null);
        return project;
    }

    @Override
    public void projectResult(String id, String workcopy, String error) {
        if (tx(() -> jdbc.update("UPDATE project SET state=?,workcopy=?,detail=? WHERE id=? AND state='IMPORTING'",
                error == null ? "READY" : "FAILED", workcopy, error, id)) != 0) {
            changes.mark(Part.PROJECTS, null);
        }
    }

    @Override
    public List<Map<String, Object>> projects() {
        return jdbc.queryForList(
                "SELECT id,name,workcopy,state,detail FROM project WHERE state <> 'FAILED' ORDER BY created_at");
    }

    @Override
    public String conversation(String project, String name) {
        return tx(
                () -> {
                    if (count("SELECT count(*) FROM project WHERE id=? AND state='READY'", project)
                            == 0) {
                        throw new WorkbenchRejection(Kind.MISSING, "项目尚未就绪或不存在");
                    }
                    String conversation = id();
                    jdbc.update(
                            "INSERT INTO conversation(id,project_id,title,created_at)"
                                    + " VALUES(?,?,?,?)",
                            conversation,
                            project,
                            name,
                            now());
                    changes.mark(Part.CONVERSATIONS, project);
                    return conversation;
                });
    }

    @Override
    public List<Map<String, Object>> conversations(String project) {
        return jdbc.queryForList(
                "SELECT id,title,project_id FROM conversation WHERE project_id=? ORDER BY"
                        + " created_at",
                project);
    }

    private static Run readRun(ResultSet rs, int row) throws SQLException {
        return new Run(
                rs.getString("id"),
                rs.getString("conversation_id"),
                rs.getString("project_id"),
                RunState.valueOf(rs.getString("state")),
                rs.getLong("observed_input"),
                rs.getBoolean("stop"));
    }

    @Override
    public Run run(String id) {
        return jdbc.query("SELECT * FROM run WHERE id=?", SqliteWorkbench::readRun, id).stream()
                .findFirst()
                .orElseThrow(() -> new WorkbenchRejection(Kind.MISSING, "Run 不存在"));
    }

    @Override
    public List<Run> owners() {
        return jdbc.query("SELECT * FROM run WHERE " + OWNS, SqliteWorkbench::readRun);
    }

    @Override
    public void lockEnvironment(String project, String operation) {
        tx(() -> {
            jdbc.update("UPDATE workbench_capacity SET slots=slots WHERE id=1");
            if (count("SELECT count(*) FROM project WHERE id=? AND state='READY'", project) != 1) {
                throw new WorkbenchRejection(Kind.MISSING, "项目未就绪");
            }
            List<Run> foreground = jdbc.query("SELECT * FROM run WHERE project_id=? AND " + OWNS,
                    SqliteWorkbench::readRun, project);
            for (Run run : foreground) {
                boolean mayMaintain = run.state() == RunState.BLOCKED && (operation.equals("Restart")
                        || operation.equals("Rebuild") && stagedPreviewOnly(run).isPresent());
                if (!mayMaintain) {
                    throw new WorkbenchRejection(Kind.BUSY, "请先停止或核对这个项目正在执行的任务");
                }
            }
            int added = jdbc.update("INSERT INTO project_maintenance(project_id,operation,started_at)"
                    + " VALUES(?,?,?) ON CONFLICT(project_id) DO NOTHING", project, operation, now());
            if (added == 0) {
                throw new WorkbenchRejection(Kind.BUSY, "该项目已有环境操作，请先核对上一次维护");
            }
            changes.mark(Part.ENVIRONMENT, project);
            return null;
        });
    }

    private Optional<PreviewChange> stagedPreviewOnly(Run run) {
        List<Call> started = pending(run.id()).stream().filter(call -> !call.state().equals("PROPOSED")).toList();
        return started.size() == 1 ? previewChange(started.getFirst()) : Optional.empty();
    }

    @Override
    public Optional<ExecutionEnvironment.PreviewTarget> blockedPreviewTarget(String project) {
        return tx(() -> jdbc.query("""
                SELECT r.* FROM project_maintenance m JOIN run r ON r.project_id=m.project_id
                WHERE m.project_id=? AND m.operation='Rebuild' AND r.state='BLOCKED'
                """, SqliteWorkbench::readRun, project).stream().findFirst()
                .flatMap(this::stagedPreviewOnly).map(PreviewChange::target));
    }

    @Override
    public boolean beginRecovery(String id) {
        return tx(() -> {
            Run current = run(id);
            if (!current.state().ownsForeground() || !maintenance(current.projectId()).isEmpty()) {
                return false;
            }
            boolean changed = jdbc.update("UPDATE run SET state='RECONCILING',detail='正在核对原前台执行',ended_at=NULL"
                    + " WHERE id=? AND (state!='RECONCILING' OR detail IS NOT '正在核对原前台执行' OR ended_at IS NOT NULL)",
                    id) == 1;
            if (changed) {
                changedState(current.conversationId(), id, current.state() != RunState.RECONCILING);
            }
            return true;
        });
    }

    @Override
    public void unlockEnvironment(String project) {
        if (tx(() -> jdbc.update("DELETE FROM project_maintenance WHERE project_id=?", project)) != 0) {
            changes.mark(Part.ENVIRONMENT, project);
        }
    }

    @Override
    public String maintenance(String project) {
        return jdbc.queryForList("SELECT operation FROM project_maintenance WHERE project_id=?",
                String.class, project).stream().findFirst().orElse("");
    }

    public String projectOf(String conversation) {
        return jdbc
                .query(
                        "SELECT project_id FROM conversation WHERE id=?",
                        (rs, i) -> rs.getString(1),
                        conversation)
                .stream()
                .findFirst()
                .orElseThrow(() -> new WorkbenchRejection(Kind.MISSING, "对话不存在"));
    }

    private long nextOrder() {
        return count("SELECT coalesce(max(queue_order),0)+1 FROM run");
    }

    private String activeRun(String conversation) {
        return jdbc.queryForList("SELECT id FROM run WHERE conversation_id=? AND (" + OWNS
                        + " OR state IN ('QUEUED','PAUSED')) ORDER BY rowid DESC LIMIT 1", String.class, conversation)
                .stream().findFirst().orElse(null);
    }

    @Override
    public RunCapabilities capabilities(String run) {
        var frozen = read(jdbc.queryForObject("SELECT capabilities FROM run WHERE id=?", String.class, run),
                RunCapabilities.class);
        return frozen == null ? RunCapabilities.LEGACY : frozen;
    }

    @Override
    public String workcopy(String project) {
        return jdbc.queryForList("SELECT workcopy FROM project WHERE id=? AND state='READY' AND workcopy IS NOT NULL",
                        String.class, project).stream().findFirst()
                .orElseThrow(() -> new WorkbenchRejection(Kind.MISSING, "未找到已就绪的项目工作副本"));
    }

    @Override
    public List<RunCapabilities.Skill> skillCatalog(String conversation) {
        return skillStatus(conversation).skills();
    }

    @Override
    public SkillCatalog skillStatus(String conversation) {
        String project = projectOf(conversation);
        String run = activeRun(conversation);
        if (run != null) {
            RunCapabilities frozen = capabilities(run);
            if (skills == null) {
                return new SkillCatalog(List.of(), List.of());
            }
            var live = skills.inspectCatalog(project, workcopy(project));
            var allowed = frozen.catalog().stream().map(RunCapabilities.Skill::id)
                    .collect(java.util.stream.Collectors.toSet());
            return new SkillCatalog(live.skills().stream().filter(s -> allowed.contains(s.id())).toList(),
                    live.diagnostics());
        }
        return skills == null ? new SkillCatalog(List.of(), List.of()) : skills.inspectCatalog(project, workcopy(project));
    }

    private record PreparedRun(String project, WorkbenchModels.Frozen model, RunCapabilities capabilities) {}

    /** 文件与远端发现都在写事务外完成；接受时再次检验对话与 Run 的绑定。 */
    private PreparedRun prepareRun(String conversation, String project, String run) {
        if (run != null) {
            return new PreparedRun(project, runModel(run), capabilities(run));
        }
        var model = currentModel(conversation);
        String directory = workcopy(project);
        SkillCatalog catalog = skills == null ? new SkillCatalog(List.of(), List.of())
                : skills.inspectCatalog(project, directory);
        RemoteTools.Discovery discovery = remote.snapshot();
        var caps = RunCapabilities.freeze(skills == null ? "" : skills.instructions(project, directory),
                catalog, discovery);
        if (model != null && !discovery.tools().isEmpty()) {
            var selection = new McpToolSelection(models.bind(model).counter(), model.budget().usableInputTokens());
            caps = selection.initial(caps);
        }
        return new PreparedRun(project, model, caps);
    }

    private WorkbenchModels.Frozen currentModel(String conversation) {
        return models == null ? null : models.freeze(modelChoice(conversation));
    }

    private String enqueue(String conversation, PreparedRun prepared, int allowance) {
        // 停止后的未消费输入可由下一次 Run 承接，原先选择的来源必须仍可用。
        var pendingSkills = jdbc.queryForList("""
                SELECT DISTINCT skill.value FROM input i, json_each(i.selected_skill_ids) skill
                WHERE i.conversation_id=? AND i.consumed=0
                """, String.class, conversation);
        var enabled = prepared.capabilities().catalog().stream().map(RunCapabilities.Skill::id).toList();
        for (String id : pendingSkills) {
            if (!enabled.contains(id)) {
                throw new WorkbenchRejection(Kind.INVALID, "待处理输入选择的 Skill 在新任务中不可用，请恢复原来源：" + id);
            }
        }
        String run = id();
        jdbc.update("""
                INSERT INTO run(id,conversation_id,project_id,state,started_at,allowance,queue_order,model_config,capabilities)
                VALUES(?,?,?,'QUEUED',?,?,?,?,?)
                """, run, conversation, prepared.project(), now(), allowance, nextOrder(),
                prepared.model() == null ? null : encode(prepared.model()), encode(prepared.capabilities()));
        changedState(conversation, run, false);
        return run;
    }

    private record Intent(String request, String text, Integer limit, List<String> skillIds) {}

    private Ack accepted(String conversation, Intent intent) {
        return jdbc.query("SELECT seq,text,request_limit,selected_skill_ids,acknowledged_run,accepted_message_id,"
                + publicTimeline.ackIdentityColumn() + " FROM input WHERE conversation_id=? AND request_id=?", rs -> {
            if (!rs.next()) {
                return null;
            }
            String ids = rs.getString("selected_skill_ids");
            if (!intent.text().equals(rs.getString("text"))
                    || !Objects.equals(intent.limit(), rs.getObject("request_limit"))
                    || !intent.skillIds().equals(Arrays.asList(read(ids, String[].class)))) {
                throw new WorkbenchRejection(Kind.BUSY, "同一消息 ID 已用于不同内容或 Skill 选择");
            }
            String saved = rs.getString("accepted_message_id");
            return new Ack(rs.getLong("seq"), rs.getString("acknowledged_run"), false, intent.request(),
                    saved == null ? rs.getString("messageId") : saved);
        }, conversation, intent.request());
    }

    private Selection select(PreparedRun prepared, List<String> ids) {
        if (ids.isEmpty()) {
            return Selection.EMPTY;
        }
        if (skills == null) {
            throw new WorkbenchRejection(Kind.INVALID, "当前任务没有启用 Skills");
        }
        for (var diagnostic : prepared.capabilities().diagnostics()) {
            if (ids.contains(diagnostic.id())) {
                throw new WorkbenchRejection(Kind.INVALID, diagnostic.detail());
            }
        }
        return skills.select(prepared.project(), workcopy(prepared.project()), ids, prepared.capabilities().catalog(),
                models.bind(prepared.model()).counter(), prepared.model().budget().usableInputTokens());
    }

    @Override
    public Ack receive(String conversation, String request, String text, int defaultLimit, Integer limit,
            List<String> selectedSkillIds) {
        return receive(conversation, request, text, defaultLimit, limit, selectedSkillIds, null);
    }

    @Override
    public Ack receive(String conversation, String request, String text, int defaultLimit, Integer limit,
            List<String> selectedSkillIds, String browserSession) {
        String project = projectOf(conversation);
        List<String> ids = RunCapabilities.normalize(selectedSkillIds);
        Intent intent = new Intent(request, text, limit, ids);
        for (int attempt = 0; attempt < 4; attempt++) {
            Ack prior = accepted(conversation, intent);
            if (prior != null) {
                return prior;
            }
            String target = activeRun(conversation);
            PreparedRun prepared;
            Selection selection;
            try {
                prepared = prepareRun(conversation, project, target);
                selection = select(prepared, ids);
            } catch (RuntimeException failure) {
                // 文件可能在并发的另一次受理完成后被移除。以数据库已受理的事实优先。
                prior = accepted(conversation, intent);
                if (prior != null) {
                    return prior;
                }
                if (!Objects.equals(target, activeRun(conversation))) {
                    continue;
                }
                throw failure;
            }
            Ack result = tx(() -> {
                jdbc.update("UPDATE workbench_capacity SET slots=slots WHERE id=1");
                Ack duplicate = accepted(conversation, intent);
                if (duplicate != null) {
                    return duplicate;
                }
                if (!Objects.equals(target, activeRun(conversation)) || target == null
                        && !Objects.equals(prepared.model(), currentModel(conversation))) {
                    return null;
                }
                jdbc.update("""
                        INSERT INTO input(conversation_id,request_id,text,accepted_at,request_limit,selected_skill_ids,
                            selected_skills,skill_material) VALUES(?,?,?,?,?,?,?,?)
                        """, conversation, request, text, now(), limit, encode(intent.skillIds()), encode(selection.selected()),
                        selection.material());
                long seq = count("SELECT last_insert_rowid()");
                changes.mark(Part.INPUTS, conversation);
                if (target != null) {
                    invalidateApprovalForCorrection(run(target));
                }
                String run = target == null ? enqueue(conversation, prepared, pendingLimit(conversation, defaultLimit)) : target;
                String messageId = jdbc.queryForObject("SELECT " + publicTimeline.ackIdentityColumn()
                        + " FROM input WHERE seq=?", String.class, seq);
                jdbc.update("UPDATE input SET acknowledged_run=?,accepted_message_id=? WHERE seq=?", run, messageId, seq);
                if (target == null && browserSession != null) {
                    afterCommit(() -> sessions.bind(run, conversation, browserSession));
                }
                return new Ack(seq, run, target == null && claim(run).isPresent(), request, messageId);
            });
            if (result != null) {
                return result;
            }
        }
        throw new WorkbenchRejection(Kind.RETRYABLE, "对话任务正在切换，请重试原请求");
    }

    // 先取得 SQLite 写锁，再按可运行的项目挑选队首。数据库索引与触发器也约束其他连接。
    private Optional<String> claim(String requested) {
        jdbc.update("UPDATE workbench_capacity SET slots=slots WHERE id=1");
        if (count("SELECT count(*) FROM run WHERE " + OWNS) >= capacity()
                || count("SELECT count(*) FROM run WHERE environment_kind='LEGACY' AND " + OWNS) > 0) {
            return Optional.empty();
        }
        var candidates = jdbc.queryForList("SELECT q.id FROM run q WHERE q.state='QUEUED' AND NOT EXISTS "
                        + "(SELECT 1 FROM run WHERE project_id=q.project_id AND " + OWNS + ") "
                        + "AND NOT EXISTS (SELECT 1 FROM project_maintenance m WHERE m.project_id=q.project_id) "
                        + "ORDER BY q.queue_order,q.rowid LIMIT 1", String.class);
        if (candidates.isEmpty() || requested != null && !requested.equals(candidates.getFirst())) {
            return Optional.empty();
        }
        String id = candidates.getFirst();
        jdbc.update("UPDATE run SET state='RUNNING',detail=NULL WHERE id=? AND state='QUEUED'", id);
        changedState(run(id).conversationId(), id, true);
        return Optional.of(id);
    }

    private void changedState(String conversation, String id, boolean ownershipChanged) {
        changes.mark(Part.RUN, conversation, id);
        changes.mark(Part.MODEL, conversation);
        if (ownershipChanged) {
            changes.mark(Part.FOREGROUNDS, null);
        }
    }

    @Override
    public Optional<String> claimNext() {
        return tx(() -> claim(null));
    }

    @Override
    public void restoreQueuedInputs(int defaultLimit) {
        tx(() -> {
            var waiting = jdbc.queryForList("""
                    SELECT i.conversation_id FROM input i WHERE i.consumed=0 AND i.acknowledged_run IS NULL
                    AND NOT EXISTS (SELECT 1 FROM run r WHERE r.conversation_id=i.conversation_id
                        AND r.state IN ('RUNNING','STOPPING','RECONCILING','BLOCKED','PAUSED','QUEUED'))
                    GROUP BY i.conversation_id ORDER BY min(i.seq)
                    """, String.class);
            for (String conversation : waiting) {
                // 仅恢复升级前没有任何受理 Run 的旧输入，沿用原内建工具配置。
                var model = models == null ? null : models.freeze(modelChoice(conversation));
                String id = enqueue(conversation, new PreparedRun(projectOf(conversation), model, RunCapabilities.LEGACY),
                        pendingLimit(conversation, defaultLimit));
                jdbc.update("UPDATE input SET acknowledged_run=? WHERE conversation_id=? AND consumed=0 AND acknowledged_run IS NULL",
                        id, conversation);
            }
            return null;
        });
    }

    @Override
    public boolean unstarted(String id) {
        return count("SELECT count(*) FROM run WHERE id=? AND state='RUNNING' AND stop=0 "
                        + "AND environment_kind='PROJECT' AND requests=0 "
                        + "AND NOT EXISTS(SELECT 1 FROM invocation WHERE run_id=?)", id, id) == 1;
    }

    @Override
    public String start(String conversation, int defaultLimit, Integer newLimit) {
        return start(conversation, defaultLimit, newLimit, null);
    }

    @Override
    public String start(String conversation, int defaultLimit, Integer newLimit, String browserSession) {
        String projectId = projectOf(conversation);
        PreparedRun candidate = activeRun(conversation) == null
                && count("SELECT count(*) FROM input WHERE conversation_id=? AND consumed=0", conversation) != 0
                ? prepareRun(conversation, projectId, null) : null;
        return tx(() -> {
            var waiting = jdbc.queryForList("SELECT id FROM run WHERE conversation_id=? AND state='QUEUED'",
                    String.class, conversation);
            if (!waiting.isEmpty()) {
                return waiting.getFirst();
            }
            var paused = jdbc.queryForList(
                    "SELECT id,requests,allowance,detail FROM run WHERE conversation_id=? AND state='PAUSED'", conversation);
            if (!paused.isEmpty()) {
                var row = paused.getFirst();
                String id = (String) row.get("id");
                if (APPROVAL_PENDING.equals(row.get("detail"))) {
                    throw new WorkbenchRejection(Kind.BUSY, "请在审批面板批准或拒绝此操作");
                }
                int used = ((Number) row.get("requests")).intValue();
                int previous = ((Number) row.get("allowance")).intValue();
                int limit = newLimit == null ? previous : newLimit;
                if (limit < previous || limit <= used) {
                    throw new WorkbenchRejection(Kind.BUSY, "请提高本任务的请求总上限后继续。已使用 " + used + " 次");
                }
                jdbc.update("UPDATE run SET state='QUEUED',environment_kind='PROJECT',detail=NULL,"
                        + "allowance=?,queue_order=? WHERE id=?", limit, nextOrder(), id);
                changedState(conversation, id, false);
                claim(id);
                return id;
            }
            if (count("SELECT count(*) FROM run WHERE conversation_id=? AND " + OWNS, conversation) > 0
                    || count("SELECT count(*) FROM input WHERE conversation_id=? AND consumed=0", conversation) == 0) {
                throw new WorkbenchRejection(Kind.BUSY, "当前对话没有可继续的待处理任务");
            }
            if (candidate == null || !Objects.equals(candidate.model(), currentModel(conversation))) {
                throw new WorkbenchRejection(Kind.BUSY, "对话任务已改变，请重新继续");
            }
            String id = enqueue(conversation, candidate, newLimit == null ? pendingLimit(conversation, defaultLimit) : newLimit);
            if (browserSession != null) {
                afterCommit(() -> sessions.bind(id, conversation, browserSession));
            }
            jdbc.update("UPDATE input SET acknowledged_run=? WHERE conversation_id=? AND consumed=0 AND acknowledged_run IS NULL", id, conversation);
            claim(id);
            return id;
        });
    }

    @Override
    public void cancelQueued(String id) {
        tx(() -> {
            if (jdbc.update("UPDATE run SET state='STOPPED',stop=1,ended_at=?,detail='已取消排队' "
                    + "WHERE id=? AND state='QUEUED'", now(), id) != 1) {
                throw new WorkbenchRejection(Kind.BUSY, "任务已离开队列，请刷新状态");
            }
            Run run = run(id);
            changedState(run.conversationId(), id, false);
            pending(id).stream().filter(call -> call.state().equals("PROPOSED"))
                    .forEach(call -> skipApproval(call, "用户已取消排队，调用未发送"));
            archivePendingInputs(run);
            record(run, "assistant", "用户已取消排队，本轮任务未执行。", "[]", null, null, null);
            return null;
        });
    }

    private void archivePendingInputs(Run run) {
        for (var input : jdbc.queryForList("SELECT seq,text,skill_material,selected_skill_ids FROM input WHERE conversation_id=? AND consumed=0 ORDER BY seq",
                run.conversationId())) {
            consumeInput(run, input);
        }
    }

    private void consumeInput(Run run, Map<String, Object> input) {
        long recordSeq = record(run, "user", (String) input.get("text"), "[]", null, null, null);
        long inputSeq = ((Number) input.get("seq")).longValue();
        // V10 升级时仍在等待的输入在这个时点拥有可靠的公开身份。
        jdbc.update("UPDATE input SET accepted_message_id=(SELECT " + publicTimeline.ackIdentityColumn()
                + " FROM input WHERE seq=?) WHERE seq=? AND accepted_message_id IS NULL", inputSeq, inputSeq);
        publicTimeline.markConsumed(inputSeq, recordSeq);
        String material = (String) input.get("skill_material");
        if (material != null && !material.isEmpty()) {
            jdbc.update("UPDATE record SET skill_material=? WHERE seq=?", material, recordSeq);
            rememberSkills(run.id(), Arrays.asList(read((String) input.get("selected_skill_ids"), String[].class)));
        }
    }

    private int pendingLimit(String conversation, int defaultLimit) {
        return jdbc.queryForObject(
                "SELECT COALESCE(request_limit,?) FROM input WHERE conversation_id=? AND consumed=0 ORDER BY seq LIMIT 1",
                Integer.class, defaultLimit, conversation);
    }

    private long record(
            Run run,
            String role,
            String text,
            String calls,
            String provider,
            String name,
            String reasoning) {
        jdbc.update(
                "INSERT INTO"
                    + " record(conversation_id,run_id,role,text,calls,provider_id,tool_name,reasoning,recorded_at)"
                    + " VALUES(?,?,?,?,?,?,?,?,?)",
                run.conversationId(),
                run.id(),
                role,
                text,
                calls,
                provider,
                name,
                reasoning,
                now());
        changes.mark(Part.RECORDS, run.conversationId());
        return count("SELECT last_insert_rowid()");
    }

    private boolean corrected(Run run) {
        return count(
                        "SELECT count(*) FROM input WHERE conversation_id=? AND seq>? AND"
                                + " consumed=0",
                        run.conversationId(),
                        run.observed())
                != 0;
    }

    private boolean currentDecision(Run run) {
        return run.state() == RunState.RUNNING && !run.stop() && !corrected(run);
    }

    @Override
    public boolean currentDecision(String id) {
        return tx(() -> currentDecision(run(id)));
    }

    @Override
    public Snapshot next(String runId) {
        return tx(
                () -> {
                    Run run = run(runId);
                    if (run.state() == RunState.RUNNING && pending(runId).isEmpty()) {
                        for (var input :
                                jdbc.queryForList(
                                        "SELECT seq,text,skill_material,selected_skill_ids FROM input WHERE conversation_id=? AND"
                                                + " consumed=0 ORDER BY seq",
                                        run.conversationId())) {
                            consumeInput(run, input);
                            jdbc.update(
                                    "UPDATE run SET observed_input=? WHERE id=?",
                                    input.get("seq"),
                                    runId);
                        }
                    }
                    var header =
                            jdbc.queryForMap(
                                    "SELECT summary,through_seq,context_version FROM conversation"
                                            + " WHERE id=?",
                                    run.conversationId());
                    long through = ((Number) header.get("through_seq")).longValue();
                    var entries =
                            jdbc.query(
                                    """
                                    SELECT r.*, source.model_config = target.model_config AS same_config,
                                           i.id AS invocation, i.state AS execution_state, i.exit_code, i.gap, i.executor,
                                           CASE WHEN r.run_id=target.id THEN r.skill_material ELSE '' END AS current_material
                                    FROM record r
                                    JOIN run source ON source.id=r.run_id
                                    JOIN run target ON target.id=?
                                    LEFT JOIN invocation i ON r.role='tool' AND i.provider_id=r.provider_id
                                        AND i.assistant_seq=(SELECT MAX(a.seq) FROM record a
                                            WHERE a.conversation_id=r.conversation_id AND a.seq<r.seq
                                                AND a.role='assistant' AND a.run_id=r.run_id)
                                    WHERE r.conversation_id=? AND r.seq>? ORDER BY r.seq
                                    """,
                                    (rs, n) ->
                                            new Entry(
                                                    rs.getLong("seq"),
                                                    new AgentProtocol.Message(
                                                            rs.getString("role"),
                                                            rs.getString("text"),
                                                            decode(rs.getString("calls")),
                                                            rs.getString("provider_id"),
                                                            rs.getString("tool_name"),
                                                            rs.getString("reasoning"),
                                                            read(rs.getString("model_message"), AgentProtocol.StoredMessage.class)),
                                                    rs.getBoolean("same_config"),
                                                    rs.getString("invocation") == null ? null : new Receipt(
                                                            rs.getString("invocation"), rs.getString("execution_state"),
                                                            (Integer) rs.getObject("exit_code"), rs.getBoolean("gap"), rs.getString("executor")),
                                                    rs.getString("current_material")),
                                    runId, run.conversationId(),
                                    through);
                    return new Snapshot(
                            run(runId),
                            new Context(
                                    (String) header.get("summary"),
                                    through,
                                    ((Number) header.get("context_version")).longValue(),
                                    entries, skillRefs(runId)));
                });
    }

    @Override
    public boolean requestModel(String id, long searchBatch) {
        return tx(
                () -> {
                    // 请求即使没有可采纳的回复也已经消费命中。额度不足、停止或过期视图均不推进游标。
                    if (jdbc.update("""
                            UPDATE run SET requests=requests+1, mcp_search_through=max(mcp_search_through,?)
                            WHERE id=? AND state='RUNNING' AND stop=0 AND requests<allowance
                              AND (?=0 OR mcp_search_through<?)
                            """, searchBatch, id, searchBatch, searchBatch) == 1) {
                        afterCommit(() -> waitingForModel.add(id));
                        changes.mark(Part.RUN, run(id).conversationId(), id);
                        return true;
                    }
                    int paused = jdbc.update(
                            "UPDATE run SET state='PAUSED', detail='已达到本任务的模型请求总上限' WHERE id=? AND"
                                    + " state='RUNNING' AND stop=0 AND requests>=allowance",
                            id);
                    if (paused != 0) {
                        changedState(run(id).conversationId(), id, true);
                    }
                    return false;
                });
    }

    @Override
    public SearchHits searchHits(String run) {
        // 仅读取上一个决策批次中宿主已成功配对的候选标识。摘要、历史文本和远端输出不能引入候选。
        return jdbc.query("""
                SELECT i.assistant_seq, json_extract(hit.value,'$.id')
                FROM invocation i JOIN run r ON r.id=i.run_id, json_each(i.result,'$.value') hit
                WHERE i.run_id=? AND i.assistant_seq>r.mcp_search_through
                  AND i.assistant_seq=(SELECT max(assistant_seq) FROM invocation WHERE run_id=?)
                  AND i.name=? AND i.executor='HOST' AND i.state='FINISHED'
                  AND json_extract(i.result,'$.operationStatus')='SUCCEEDED'
                ORDER BY i.position,hit.key LIMIT 32
                """, rows -> {
                    long batch = 0;
                    var ids = new ArrayList<String>();
                    while (rows.next()) {
                        batch = rows.getLong(1);
                        ids.add(rows.getString(2));
                    }
                    return new SearchHits(batch, ids);
                }, run, run, McpToolSelection.NAME);
    }

    @Override
    public DisclosureHistory disclosures(String run, long through) {
        // 只接受当前 Run 已完成的宿主搜索，不从摘要、模型文本或远端返回值恢复资格。
        var covered = new ArrayList<String>();
        List<String> ids = jdbc.query("""
                SELECT json_extract(hit.value,'$.id') AS tool, MIN(i.assistant_seq) AS first_seen
                FROM invocation i, json_each(i.result,'$.value') hit
                WHERE i.run_id=? AND i.name='search_mcp_tools' AND i.executor='HOST' AND i.state='FINISHED'
                  AND json_extract(i.result,'$.operationStatus')='SUCCEEDED'
                  AND json_type(hit.value,'$.schema')='object'
                GROUP BY tool ORDER BY first_seen DESC,tool
                """, (rs, n) -> {
                    String tool = rs.getString("tool");
                    if (rs.getLong("first_seen") <= through) {
                        covered.add(tool);
                    }
                    return tool;
                }, run);
        List<String> recent = through == 0 ? List.of() : jdbc.queryForList("""
                SELECT name FROM invocation WHERE run_id=? AND executor='MCP' AND state='FINISHED'
                AND assistant_seq<=? AND json_extract(result,'$.operationStatus')='SUCCEEDED'
                GROUP BY name ORDER BY MAX(assistant_seq * 100000 + position) DESC
                """, String.class, run, through);
        return new DisclosureHistory(ids, covered, recent);
    }

    @Override
    public RunCapabilities decisionCapabilities(String run, String invocation) {
        var frozen = capabilities(run);
        if (frozen.mcpCatalogues().isEmpty()) {
            return frozen;
        }
        var routes = jdbc.queryForObject("""
                SELECT r.mcp_routes FROM invocation i JOIN record r ON i.assistant_seq=r.seq AND i.run_id=r.run_id
                WHERE i.run_id=? AND i.id=?
                """, String.class, run, invocation);
        return frozen.withRoutes(List.of(read(routes, RemoteTool[].class)));
    }

    @Override
    public boolean assistant(String id, AgentProtocol.Reply reply, List<RemoteTool> routes) {
        return tx(
                () -> {
                    Run run = run(id);
                    String calls = encode(reply.calls());
                    boolean fresh = currentDecision(run);
                    String stored = reply.stored() == null ? null : encode(reply.stored());
                    jdbc.update(
                            "INSERT INTO model_turn(run_id,text,calls,reasoning,accepted,model_message)"
                                    + " VALUES(?,?,?,?,?,?)",
                            id,
                            reply.text(),
                            calls,
                            reply.reasoningContent(),
                            fresh, stored);
                    if (reply.calls().isEmpty() && !fresh) {
                        return false;
                    }
                    long seq =
                            record(
                                    run,
                                    "assistant",
                                    reply.text(),
                                    calls,
                                    null,
                                    null,
                                    reply.reasoningContent());
                    if (stored != null) {
                        jdbc.update("UPDATE record SET model_message=? WHERE seq=?", stored, seq);
                    }
                    // 与提议同一事务记录实际请求视图。批次中的搜索不能补充本批次的路由。
                    var frozen = capabilities(id);
                    var invoked = new java.util.HashSet<String>();
                    var remoteNames = routes.stream()
                            .map(tool -> tool.definition().name()).collect(java.util.stream.Collectors.toSet());
                    int ordinal = 0;
                    var visible = new ArrayList<AgentProtocol.ToolCall>();
                    for (var proposed : reply.calls()) {
                        // 原始模型消息完整保留。只有本批已披露的固定入口调用才可还原为原生路由。
                        var call = proposed;
                        boolean mcp = remoteNames.contains(call.name()) && !frozen.fixedMcp();
                        if (frozen.fixedMcp() && McpToolSelection.CALL_NAME.equals(call.name())) {
                            var envelope = McpToolSelection.envelope(call.arguments());
                            if (envelope != null && remoteNames.contains(envelope.get("id").textValue())) {
                                call = new AgentProtocol.ToolCall(call.id(), envelope.get("id").textValue(),
                                        encode(envelope.get("arguments")));
                                mcp = true;
                            }
                        }
                        if (mcp) {
                            invoked.add(call.name());
                        }
                        visible.add(call);
                        jdbc.update(
                                "INSERT INTO"
                                    + " invocation(id,run_id,assistant_seq,position,provider_id,name,arguments,state,executor)"
                                    + " VALUES(?,?,?,?,?,?,?,'PROPOSED',?)",
                                id(),
                                id,
                                seq,
                                ordinal++,
                                call.id(),
                                call.name(),
                                call.arguments(),
                                mcp ? "MCP" :
                                        Set.of("Lookup", "Preview", McpToolSelection.NAME, McpToolSelection.CALL_NAME, SkillSearch.NAME).contains(call.name())
                                                ? "HOST" : "CONTAINER");
                    }
                    if (!reply.calls().isEmpty() && !frozen.mcpCatalogues().isEmpty()) {
                        // 会话审批需要同连接已披露的 ASK 范围；本地工具无需复制整个目录。
                        var servers = routes.stream().filter(t -> invoked.contains(t.definition().name()))
                                .map(RemoteTool::server).collect(java.util.stream.Collectors.toSet());
                        var pinned = frozen.fixedMcp() ? routes.stream().filter(t -> servers.contains(t.server())).toList()
                                : routes;
                        jdbc.update("UPDATE record SET mcp_routes=? WHERE seq=?", encode(pinned), seq);
                    }
                    if (!visible.equals(reply.calls())) {
                        jdbc.update("UPDATE record SET display_calls=? WHERE seq=?", encode(visible), seq);
                    }
                    if (reply.calls().isEmpty()) {
                        jdbc.update(
                                "UPDATE run SET state='COMPLETED',ended_at=? WHERE id=?",
                                now(),
                                id);
                        changedState(run.conversationId(), id, true);
                    }
                    return true;
                });
    }

    @Override
    public List<Call> pending(String run) {
        return jdbc.query(
                "SELECT i.*,r.project_id FROM invocation i JOIN run r ON r.id=i.run_id WHERE i.run_id=? AND i.state!='FINISHED' ORDER BY"
                        + " assistant_seq,position",
                (rs, n) ->
                        new Call(
                                rs.getString("id"),
                                run,
                                rs.getString("provider_id"),
                                rs.getString("name"),
                                rs.getString("arguments"),
                                rs.getString("state"),
                                rs.getString("container"),
                                rs.getString("generation"),
                                rs.getString("exec_id"), rs.getString("project_id"), rs.getString("executor")),
                run);
    }

    @Override
    public boolean prepare(Call call, ExecutionEnvironment.Prepared p) {
        return tx(
                () -> {
                    Run run = run(call.runId());
                    if (!currentDecision(run)) {
                        return false;
                    }
                    return jdbc.update(
                                    """
                                    UPDATE invocation SET state='PREPARED',container=?,generation=?,exec_id=?
                                    WHERE id=? AND run_id=? AND state='PROPOSED' AND name IN ('Read','Edit','Write','Bash')
                                      AND id=(SELECT id FROM invocation WHERE run_id=? AND state!='FINISHED'
                                              ORDER BY assistant_seq,position LIMIT 1)
                                    """,
                                    p.container(),
                                    p.generation(),
                                    p.execId(),
                                    call.id(),
                                    run.id(),
                                    run.id())
                            == 1;
                });
    }

    @Override
    public boolean admit(Call call) {
        return tx(
                () -> {
                    Run run = run(call.runId());
                    if (!currentDecision(run)) {
                        return false;
                    }
                    boolean admitted = jdbc.update("UPDATE invocation SET state='ADMITTED'"
                            + " WHERE id=? AND run_id=? AND state='PREPARED'", call.id(), run.id()) == 1;
                    if (admitted) {
                        changes.mark(Part.TOOLS, run.conversationId(), call.id());
                    }
                    return admitted;
                });
    }

    @Override
    public boolean admitHost(Call call) {
        return tx(() -> {
            Run run = run(call.runId());
            return currentDecision(run) && (!call.executor().equals("MCP") || approvalRoute(call).isEmpty())
                    && admitHostInTransaction(call, run);
        });
    }

    private boolean admitHostInTransaction(Call call, Run run) {
        boolean admitted = jdbc.update("""
                UPDATE invocation SET state='ADMITTED'
                WHERE id=? AND run_id=? AND executor IN ('HOST','MCP') AND state='PROPOSED' AND id=(
                    SELECT id FROM invocation WHERE run_id=? AND state!='FINISHED'
                    ORDER BY assistant_seq,position LIMIT 1)
                """, call.id(), run.id(), run.id()) == 1;
        if (admitted) {
            changes.mark(Part.TOOLS, run.conversationId(), call.id());
        }
        return admitted;
    }

    private Optional<RemoteTool> approvalRoute(Call call) {
        return decisionCapabilities(call.runId(), call.id()).remoteTools().stream().filter(route ->
                route.definition().name().equals(call.name()) && route.policy().requiresApproval()).findFirst();
    }

    private Optional<RemoteTool> sessionRoute(Approval approval) {
        return decisionCapabilities(approval.runId(), approval.callId()).remoteTools().stream().filter(route ->
                route.policy() == ExecutionPolicy.ASK && route.server().equals(approval.action().server())
                        && route.name().equals(approval.action().tool())
                        && Objects.equals(route.revision(), approval.action().revision())).findFirst();
    }

    @Override
    public Optional<Approval> approval(Call call) {
        return approvals("SELECT a.* FROM external_approval a WHERE a.invocation_id=? AND a.run_id=?",
                call.id(), call.runId()).stream().findFirst();
    }

    @Override
    public Optional<Approval> pendingApproval(String conversation) {
        projectOf(conversation);
        return approvals("""
                SELECT a.* FROM external_approval a JOIN run r ON r.id=a.run_id
                WHERE r.conversation_id=? AND r.state='PAUSED' AND a.state='PENDING'
                """, conversation).stream().findFirst();
    }

    @Override
    public List<Approval> unresolvedApprovals(String conversation) {
        projectOf(conversation);
        return approvals("""
                SELECT a.* FROM external_approval a JOIN run r ON r.id=a.run_id
                WHERE r.conversation_id=? AND a.state='UNKNOWN'
                AND NOT EXISTS (SELECT 1 FROM external_action_resolution x WHERE x.invocation_id=a.invocation_id)
                ORDER BY a.requested_at DESC, a.invocation_id
                """, conversation);
    }

    @Override
    public Resolution resolveUnknownApproval(String conversation, String invocation, Outcome outcome) {
        if (outcome == null) {
            throw new WorkbenchRejection(Kind.INVALID, "请选择已核实的远端操作结果");
        }
        return tx(() -> {
            projectOf(conversation);
            if (count("""
                    SELECT count(*) FROM external_approval a JOIN run r ON r.id=a.run_id
                    JOIN invocation i ON i.id=a.invocation_id AND i.run_id=r.id
                    WHERE r.conversation_id=? AND a.invocation_id=? AND a.state='UNKNOWN'
                    AND i.state='FINISHED' AND i.result IS NOT NULL
                    """, conversation, invocation) != 1) {
                throw new WorkbenchRejection(Kind.BUSY, "只有当前对话中结果未知且已结束的外部操作可记录核对结果");
            }

            List<Resolution> recorded = jdbc.query("""
                    SELECT outcome,resolved_at FROM external_action_resolution WHERE invocation_id=?
                    """, (rs, row) -> new Resolution(Outcome.valueOf(rs.getString("outcome")),
                    rs.getString("resolved_at")), invocation);
            if (!recorded.isEmpty()) {
                Resolution existing = recorded.getFirst();
                if (existing.outcome() != outcome) {
                    throw new WorkbenchRejection(Kind.BUSY, "此操作已记录另一种核对结果");
                }
                return existing;
            }

            Resolution resolution = new Resolution(outcome, now());
            jdbc.update("INSERT INTO external_action_resolution(invocation_id,outcome,resolved_at) VALUES(?,?,?)",
                    invocation, resolution.outcome().name(), resolution.resolvedAt());
            return resolution;
        });
    }

    private List<Approval> approvals(String sql, Object... parameters) {
        return jdbc.query(sql, (rs, row) -> new Approval(rs.getString("invocation_id"), rs.getString("run_id"),
                new ExternalAction(rs.getString("server"), rs.getString("remote_tool"),
                        rs.getString("connection_revision"), rs.getString("normalized_args"), rs.getString("target"),
                        read(rs.getString("review"), ExternalAction.Review.class)),
                State.valueOf(rs.getString("state"))), parameters);
    }

    private Optional<RemoteTool> currentApprovalRoute(Call call, Run run, ExternalAction action) {
        if (!currentDecision(run) || pending(run.id()).stream().findFirst().filter(call::equals).isEmpty()
                || !call.state().equals("PROPOSED") || !call.executor().equals("MCP")) {
            return Optional.empty();
        }
        return approvalRoute(call).filter(route -> route.server().equals(action.server())
                && route.name().equals(action.tool()) && Objects.equals(route.revision(), action.revision()));
    }

    private boolean insertApproval(Call call, ExternalAction action, State state) {
        String at = now();
        return jdbc.update("""
                INSERT INTO external_approval(invocation_id,run_id,server,remote_tool,connection_revision,
                    normalized_args,target,review,state,requested_at,decided_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(invocation_id) DO NOTHING
                """, call.id(), call.runId(), action.server(), action.tool(), action.revision(), action.arguments(),
                action.target(), action.review() == null ? null : encode(action.review()), state.name(), at,
                state == State.PENDING ? null : at) == 1;
    }

    private static boolean pendingMatch(Approval approval, ExternalAction action) {
        return approval.state() == State.PENDING && approval.action().equals(action);
    }

    @Override
    public boolean requestApproval(Call call, ExternalAction action) {
        return tx(() -> {
            Run run = run(call.runId());
            if (currentApprovalRoute(call, run, action).isEmpty()) {
                return false;
            }
            McpLifecycle.requireInstance(jdbc, action.server(), action.revision());
            checkUnknownAction(action);
            if (!insertApproval(call, action, State.PENDING)
                    && approval(call).filter(existing -> pendingMatch(existing, action)).isEmpty()) {
                return false;
            }
            jdbc.update("UPDATE run SET state='PAUSED',detail=? WHERE id=?", APPROVAL_PENDING, run.id());
            changedState(run.conversationId(), run.id(), true);
            return true;
        });
    }

    @Override
    public State decideApproval(String conversation, String invocation, boolean approve) {
        return tx(() -> {
            Approval approval = requirePendingApproval(conversation, invocation);
            Run run = run(approval.runId());
            var call = pending(run.id()).stream().findFirst()
                    .filter(candidate -> candidate.id().equals(invocation) && candidate.state().equals("PROPOSED"))
                    .orElseThrow(() -> new WorkbenchRejection(Kind.BUSY, "审批对应的原调用已不可执行"));
            boolean stale = corrected(run) || run.stop()
                    || approve && !McpLifecycle.isCurrent(jdbc, approval.action().server(), approval.action().revision());
            State state = stale ? State.STALE : approve ? State.APPROVED : State.REJECTED;
            jdbc.update("UPDATE external_approval SET state=?,decided_at=? WHERE invocation_id=? AND state='PENDING'",
                    state.name(), now(), invocation);
            if (state != State.APPROVED) {
                skipApproval(call, state == State.REJECTED ? "用户拒绝了外部操作" : "审批对应的任务已改变");
            }
            queueAfterApproval(run);
            return state;
        });
    }

    private Approval requirePendingApproval(String conversation, String invocation) {
        return pendingApproval(conversation).filter(candidate -> candidate.callId().equals(invocation))
                .orElseThrow(() -> new WorkbenchRejection(Kind.BUSY, "审批已处理、已失效或不属于当前对话"));
    }

    private void queueAfterApproval(Run run) {
        jdbc.update("UPDATE run SET state='QUEUED',detail=NULL,queue_order=? WHERE id=? AND state='PAUSED'",
                nextOrder(), run.id());
        changedState(run.conversationId(), run.id(), false);
    }

    @Override
    public boolean canApproveForSession(String conversation, Approval approval, String browserSession) {
        return approval != null && sessions.owns(approval.runId(), conversation, browserSession)
                && sessionRoute(approval).isPresent();
    }

    @Override
    public State approveForSession(String conversation, String invocation, String browserSession) {
        Approval approval = requirePendingApproval(conversation, invocation);
        if (!canApproveForSession(conversation, approval, browserSession)) {
            throw new WorkbenchRejection(Kind.INVALID, "此操作仅可单次审批，或原会话已结束");
        }
        RemoteTool route = sessionRoute(approval).orElseThrow();
        SessionScope scope = remote.sessionScope(route, decisionCapabilities(approval.runId(), invocation));
        return tx(() -> {
            Approval current = requirePendingApproval(conversation, invocation);
            Run run = run(approval.runId());
            if (!current.equals(approval) || !sessions.owns(run.id(), conversation, browserSession)
                    || !scope.tools().contains(route) || !remote.sessionScopeCurrent(scope.server(), scope.version())
                    || run.stop() || corrected(run)) {
                throw new WorkbenchRejection(Kind.BUSY, "任务、工具或会话已变更，请重新核对审批");
            }
            McpLifecycle.requireInstance(jdbc, approval.action().server(), approval.action().revision());
            // 排队后重新在执行准入事务中检查会话授权；重启后同一条 PENDING 仍可重新询问。
            afterCommit(() -> sessions.grant(run.id(), conversation, browserSession, scope));
            queueAfterApproval(run);
            return State.APPROVED;
        });
    }

    @Override
    public List<SessionAccess> sessionApprovals(String conversation, String browserSession) {
        projectOf(conversation);
        return sessions.grants(conversation, browserSession, remote);
    }

    @Override
    public void revokeSessionApproval(String conversation, String browserSession, String server) {
        projectOf(conversation);
        sessions.revoke(conversation, browserSession, server);
    }

    @Override
    public void endApprovalSession(String browserSession) {
        sessions.end(browserSession);
    }

    @Override
    public Optional<SessionPermit> admitWithSession(Call call, ExternalAction checked, SessionScope live) {
        return tx(() -> {
            Run run = run(call.runId());
            Optional<RemoteTool> route = currentApprovalRoute(call, run, checked)
                    .filter(candidate -> candidate.policy() == ExecutionPolicy.ASK);
            Optional<Approval> prior = approval(call);
            if (route.isEmpty() || prior.isPresent() && !pendingMatch(prior.get(), checked)) {
                return Optional.empty();
            }
            Optional<SessionPermit> permit = sessions.permit(run.id(), run.conversationId(), route.get(), live);
            if (permit.isEmpty() || !remote.sessionScopeCurrent(live.server(), live.version())) {
                return Optional.empty();
            }
            McpLifecycle.requireInstance(jdbc, checked.server(), checked.revision());
            checkUnknownAction(checked);
            if (!admitHostInTransaction(call, run)) {
                return Optional.empty();
            }
            if (prior.isEmpty()) {
                if (!insertApproval(call, checked, State.EXECUTING)) {
                    throw new WorkbenchRejection(Kind.BUSY, "审批已改变，操作未发送");
                }
            } else {
                jdbc.update("UPDATE external_approval SET state='EXECUTING',decided_at=? WHERE invocation_id=?",
                        now(), call.id());
            }
            return permit;
        });
    }

    @Override
    public void remoteNotDispatched(Call call, String receipt) {
        tx(() -> {
            jdbc.update("UPDATE external_approval SET state='STALE' WHERE invocation_id=? AND state='EXECUTING'",
                    call.id());
            writeResult(call, receipt, null, false);
            return null;
        });
    }

    @Override
    public boolean admitApproved(Call call, ExternalAction checked) {
        return tx(() -> {
            Run run = run(call.runId());
            if (!currentDecision(run) || approval(call).filter(approval -> approval.state() == State.APPROVED
                    && approval.action().equals(checked)).isEmpty()) {
                return false;
            }
            McpLifecycle.requireInstance(jdbc, checked.server(), checked.revision());
            checkUnknownAction(checked);
            if (!admitHostInTransaction(call, run)) {
                return false;
            }
            jdbc.update("UPDATE external_approval SET state='EXECUTING' WHERE invocation_id=?", call.id());
            return true;
        });
    }

    private void checkUnknownAction(ExternalAction action) {
        if (count("""
                SELECT count(*) FROM external_approval a WHERE a.server=? AND a.remote_tool=? AND a.target=?
                AND a.state IN ('EXECUTING','UNKNOWN') AND (a.state='EXECUTING' OR NOT EXISTS (
                    SELECT 1 FROM external_action_resolution x WHERE x.invocation_id=a.invocation_id))
                """, action.server(), action.tool(), action.target()) != 0) {
            throw new WorkbenchRejection(Kind.BUSY, "同一目标已有在途或结果未知的外部操作，请通过只读工具核对远端状态");
        }
    }

    private void invalidateApprovalForCorrection(Run run) {
        var first = pending(run.id()).stream().findFirst();
        if (first.isPresent() && first.get().executor().equals("MCP") && approvalRoute(first.get()).isPresent()
                && approval(first.get()).filter(approval ->
                approval.state() == State.PENDING || approval.state() == State.APPROVED).isPresent()) {
            skipApproval(first.get(), "用户新输入先到，原外部操作审批已失效");
            if (run.state() == RunState.PAUSED) {
                jdbc.update("UPDATE run SET detail=? WHERE id=?", APPROVAL_CORRECTED, run.id());
                changedState(run.conversationId(), run.id(), false);
            }
        }
    }

    private void skipApproval(Call call, String detail) {
        writeResult(call, encode(Map.of("invocation", call.id(), "operationStatus", "SKIPPED", "detail", detail)),
                null, false);
    }

    @Override
    public Map<String, Object> lookup(Call call, String kind, String ref, int offset, int limit) {
        var scopes = jdbc.queryForList("""
                SELECT r.conversation_id FROM invocation i JOIN run r ON r.id=i.run_id
                WHERE i.id=? AND i.run_id=? AND i.name='Lookup' AND i.state='ADMITTED'
                """, String.class, call.id(), call.runId());
        if (scopes.isEmpty()) {
            throw new WorkbenchRejection(Kind.FORBIDDEN, "查询调用未准入");
        }
        return lookupPage(scopes.getFirst(), kind, ref, offset, limit);
    }

    @Override
    public Optional<PreviewChange> previewChange(Call call) {
        return jdbc.query("""
                SELECT p.*,p.revoked_by=i.id AS revoking FROM invocation i
                JOIN run r ON r.id=i.run_id JOIN preview_route p ON p.project_id=r.project_id
                WHERE i.id=? AND i.run_id=? AND i.name='Preview' AND i.state='ADMITTED'
                  AND (p.registration_id=i.id OR p.revoked_by=i.id)
                """, (rs, row) -> new PreviewChange(rs.getString("registration_id"), rs.getString("project_id"),
                        new ExecutionEnvironment.PreviewTarget(rs.getString("generation"), rs.getInt("host_port")),
                        rs.getString("hostname"), rs.getInt("service_port"), rs.getBoolean("revoking")),
                call.id(), call.runId()).stream().findFirst();
    }

    @Override
    public PreviewChange stagePreview(Call call, ExecutionEnvironment.PreviewTarget target, Integer port,
            String revoke) {
        return tx(() -> {
            Optional<PreviewChange> previous = previewChange(call);
            if (previous.isPresent()) {
                return previous.get();
            }
            Run run = run(call.runId());
            if (!currentDecision(run) || count("""
                    SELECT count(*) FROM invocation
                    WHERE id=? AND run_id=? AND state='ADMITTED' AND name='Preview'
                    """, call.id(), run.id()) != 1) {
                throw new WorkbenchRejection(Kind.FORBIDDEN, "预览调用已停止或已收到新的输入");
            }
            if (revoke == null) {
                if (port == null || port < 1 || port > 65535) {
                    throw new WorkbenchRejection(Kind.INVALID, "预览端口无效");
                }
                String hostname = "p-" + id().replace("-", "").substring(0, 24) + ".localhost";
                jdbc.update("""
                        INSERT INTO preview_route(registration_id,project_id,generation,host_port,hostname,service_port)
                        VALUES(?,?,?,?,?,?)
                        """, call.id(), run.projectId(), target.generation(), target.hostPort(), hostname, port);
            } else {
                int changed = jdbc.update("""
                        UPDATE preview_route SET revoked_by=?
                        WHERE registration_id=? AND project_id=? AND generation=? AND revoked_by IS NULL
                        """, call.id(), revoke, run.projectId(), target.generation());
                if (changed != 1) {
                    throw new WorkbenchRejection(Kind.MISSING, "当前项目预览环境没有这条有效路由");
                }
                changes.mark(Part.PREVIEWS, run.projectId());
            }
            return previewChange(call).orElseThrow();
        });
    }

    @Override
    public Map<String, Integer> previewRoutes(String project, String generation) {
        Map<String, Integer> routes = new LinkedHashMap<>();
        jdbc.query("""
                SELECT hostname,service_port FROM preview_route
                WHERE project_id=? AND generation=? AND revoked_by IS NULL ORDER BY hostname
                """, rs -> {
                    routes.put(rs.getString("hostname"), rs.getInt("service_port"));
                }, project, generation);
        return Map.copyOf(routes);
    }

    @Override
    public List<ConversationPreview> conversationPreviews(String conversation) {
        return jdbc.query("""
                SELECT p.registration_id,p.project_id,p.generation,p.host_port FROM preview_route p
                JOIN invocation i ON i.id=p.registration_id JOIN run r ON r.id=i.run_id AND r.project_id=p.project_id
                WHERE r.conversation_id=? AND p.revoked_by IS NULL AND i.state='FINISHED'
                  AND CASE WHEN json_valid(i.result) THEN json_extract(i.result,'$.operationStatus') END='SUCCEEDED'
                ORDER BY p.registration_id
                """, (rs, row) -> new ConversationPreview(rs.getString("registration_id"), rs.getString("project_id"),
                        new ExecutionEnvironment.PreviewTarget(rs.getString("generation"), rs.getInt("host_port"))),
                conversation);
    }

    @Override
    public void capture(String id, String channel, byte[] bytes) {
        tx(() -> {
            jdbc.update("INSERT INTO captured(invocation_id,channel,bytes) VALUES(?,?,?)", id, channel, bytes);
            jdbc.query("SELECT r.conversation_id FROM invocation i JOIN run r ON r.id=i.run_id"
                    + " WHERE i.id=? AND i.state='ADMITTED'", row -> {
                changes.mark(Part.TOOLS, row.getString(1), id);
            }, id);
            return null;
        });
    }

    @Override
    public Output excerpt(String id, int limit) {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        long[] total = {0};
        jdbc.query(
                "SELECT channel,bytes FROM captured WHERE invocation_id=? ORDER BY seq",
                rs -> {
                    byte[] bytes = rs.getBytes(2);
                    total[0] += bytes.length;
                    var target = rs.getString(1).equals("stderr") ? err : out;
                    target.write(
                            bytes, 0, Math.min(bytes.length, Math.max(0, limit - target.size())));
                },
                id);
        return new Output(
                out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8),
                total[0],
                total[0] != out.size() + err.size());
    }

    @Override
    public List<String> coveredSkills(String run, long through) {
        // 同一 Skill 在更新的消息中已被选择时，不再补入旧版本。旧的混合批次整批跳过。
        return jdbc.queryForList("""
                SELECT r.skill_material FROM record r JOIN input i ON i.record_seq=r.seq
                WHERE r.run_id=? AND r.seq<=? AND r.role='user' AND r.skill_material<>''
                AND NOT EXISTS (
                    SELECT 1 FROM record newer JOIN input j ON j.record_seq=newer.seq,
                        json_each(j.selected_skill_ids) b JOIN json_each(i.selected_skill_ids) a ON a.value=b.value
                    WHERE newer.run_id=r.run_id AND newer.seq>r.seq AND newer.skill_material<>'')
                ORDER BY r.seq DESC LIMIT 8
                """, String.class, run, through);
    }

    private List<String> skillRefs(String run) {
        String saved = jdbc.queryForObject("SELECT skill_refs FROM run WHERE id=?", String.class, run);
        return Arrays.asList(read(saved, String[].class));
    }

    private void rememberSkills(String run, List<String> ids) {
        var refs = new TreeSet<>(skillRefs(run));
        if (refs.addAll(ids)) {
            jdbc.update("UPDATE run SET skill_refs=? WHERE id=?", encode(refs), run);
        }
    }

    private void rememberRead(Call call) {
        String path = read(call.arguments(), com.fasterxml.jackson.databind.JsonNode.class).path("path").asText("");
        if (path.isEmpty() || path.contains("\\") || path.indexOf(0) >= 0) {
            return;
        }
        String project = "/projects/" + call.projectId() + "/";
        // 容器始终使用 POSIX 路径，宿主可能是 Windows。
        var segments = new java.util.ArrayDeque<String>();
        for (String segment : (path.startsWith("/") ? path : project + path).split("/")) {
            if (segment.equals("..")) {
                segments.pollLast();
            } else if (!segment.isEmpty() && !segment.equals(".")) {
                segments.addLast(segment);
            }
        }
        String containerPath = "/" + String.join("/", segments);
        capabilities(call.runId()).catalog().stream().filter(skill -> skill.path().equals(containerPath)).findFirst()
                .ifPresent(skill -> rememberSkills(call.runId(), List.of(skill.id())));
    }

    @Override
    public void result(Call call, String text, Integer exit, boolean gap) {
        tx(() -> {
            boolean written = writeResult(call, text, exit, gap);
            if (written && call.name().equals("Read") && Objects.equals(exit, 0) && !gap) {
                rememberRead(call);
            }
            return written;
        });
    }

    @Override
    public void hostResult(Call call, String receipt, byte[] captured) {
        tx(() -> {
            if (writeResult(call, receipt, null, false, true)) {
                if (captured != null) {
                    jdbc.update("INSERT INTO captured(invocation_id,channel,bytes) VALUES(?,'result',?)", call.id(), captured);
                }
            }
            return null;
        });
    }

    @Override
    public void finishRetiredPreview(Call call, String failureReceipt) {
        tx(() -> {
            Optional<PreviewChange> change = previewChange(call);
            if (change.isEmpty()) {
                return false;
            }
            // 登记在自己的执行中因退役而失效，仍保留原地址及调用身份。撤销意图已经关闭对应路由。
            if (!change.get().revoke()) {
                jdbc.update("""
                        UPDATE preview_route SET revoked_by=registration_id
                        WHERE registration_id=? AND revoked_by IS NULL
                        """,
                        call.id());
            }
            return writeResult(call, failureReceipt, null, false);
        });
    }

    private boolean writeResult(Call call, String text, Integer exit, boolean gap) {
        return writeResult(call, text, exit, gap, false);
    }

    private boolean writeResult(Call call, String text, Integer exit, boolean gap, boolean hostSuccess) {
        int changed = jdbc.update("""
                UPDATE invocation SET state='FINISHED',result=?,exit_code=?,gap=?
                WHERE id=? AND run_id=? AND state!='FINISHED'
                """, text, exit, gap, call.id(), call.runId());
        if (changed != 0) {
            if (call.executor().equals("MCP") && approvalRoute(call).isPresent()) {
                jdbc.update("""
                        UPDATE external_approval SET state=CASE WHEN state='EXECUTING' THEN ? ELSE 'STALE' END
                        WHERE invocation_id=? AND state IN ('PENDING','APPROVED','EXECUTING')
                        """, hostSuccess ? State.SUCCEEDED.name() : State.UNKNOWN.name(), call.id());
            }
            Run run = run(call.runId());
            String protocolName = call.executor().equals("MCP") && capabilities(call.runId()).fixedMcp()
                    ? McpToolSelection.CALL_NAME : call.name();
            record(run, "tool", text, "[]", call.providerId(), protocolName, null);
            changes.mark(Part.TOOLS, run.conversationId(), call.id());
            if ("Preview".equals(call.name())) {
                changes.mark(Part.PREVIEWS, run.projectId());
            }
        }
        return changed != 0;
    }

    @Override
    public void stop(String run) {
        tx(
                () -> {
                    Run current = run(run);
                    if (current.state() == RunState.PAUSED) {
                        List<Call> waiting = pending(run);
                        if (!waiting.isEmpty() && count("SELECT count(*) FROM run WHERE id=? AND detail IN (?,?)",
                                run, APPROVAL_PENDING, APPROVAL_CORRECTED) == 1
                                && waiting.stream().allMatch(call -> call.state().equals("PROPOSED"))) {
                            waiting.forEach(call -> skipApproval(call, "用户已结束任务，操作未发送"));
                        } else if (!waiting.isEmpty()) {
                            throw new WorkbenchRejection(Kind.BUSY, "工具回执尚未配对，请先继续并核对任务。");
                        }
                        archivePendingInputs(current);
                        record(current, "assistant", "用户已结束暂停的任务。", "[]", null, null, null);
                    }
                    if (current.state() == RunState.RUNNING || current.state() == RunState.PAUSED) {
                        changedState(current.conversationId(), run, current.state() == RunState.RUNNING);
                    }
                    return jdbc.update(
                            "UPDATE run SET stop=1,ended_at=CASE WHEN state='PAUSED' THEN ? ELSE"
                                + " ended_at END,state=CASE WHEN state='PAUSED' THEN 'STOPPED' WHEN"
                                + " state='RUNNING' THEN 'STOPPING' ELSE state END WHERE id=? AND ("
                                    + OWNS
                                    + " OR state='PAUSED')",
                            now(),
                            run);
                });
    }

    @Override
    public void state(String id, RunState state, String detail) {
        tx(() -> {
            var owners = jdbc.query("SELECT * FROM run WHERE id=? AND " + OWNS, SqliteWorkbench::readRun, id);
            if (owners.isEmpty()) {
                return null;
            }
            Run current = owners.getFirst();
            if (jdbc.update("UPDATE run SET state=?,detail=?,ended_at=? WHERE id=? AND " + OWNS
                    + " AND (state!=? OR detail IS NOT ?)", state.name(), detail,
                    state.ownsForeground() || state == RunState.PAUSED ? null : now(), id, state.name(), detail) != 0) {
                changedState(current.conversationId(), id, current.state() != state);
            }
            return null;
        });
    }

    @Override
    public void cacheUsage(String run, AgentProtocol.Usage usage) {
        tx(() -> jdbc.update("""
                INSERT INTO prompt_usage(run_id,request_no,prompt_tokens,cache_hit,cache_miss)
                SELECT id,requests,?,?,? FROM run WHERE id=?
                """, usage.promptTokens(), usage.cacheHitTokens(), usage.cacheMissTokens(), run));
    }

    @Override
    public void usage(String run, long tokens) {
        if (tokens != 0) {
            tx(() -> {
                if (jdbc.update("UPDATE run SET tokens=tokens+? WHERE id=?", tokens, run) != 0) {
                    changes.mark(Part.RUN, run(run).conversationId(), run);
                }
                return null;
            });
        }
    }

    @Override
    public void modelAttempts(String run, boolean compaction, List<Map<String, Object>> attempts, String failureDetail) {
        if (!attempts.isEmpty()) {
            tx(() -> {
                for (int i = 0; i < attempts.size(); i++) {
                    var attempt = attempts.get(i);
                    jdbc.update("INSERT INTO model_attempt(run_id,purpose,attempt,category,http_status,duration_ms,failure_detail)"
                                    + " VALUES(?,?,?,?,?,?,?)",
                            run, compaction ? "SUMMARY" : "TURN", attempt.get("attempt"), attempt.get("category"),
                            attempt.get("httpStatus"), attempt.get("durationMs"),
                            i == attempts.size() - 1 ? failureDetail : null);
                }
                return null;
            });
        }
    }

    @Override
    public boolean summarize(String conversation, long version, long through, String summary) {
        return tx(
                () ->
                        jdbc.update(
                                        "UPDATE conversation SET summary=?,"
                                            + " through_seq=?,context_version=context_version+1"
                                            + " WHERE id=? AND context_version=? AND through_seq<?",
                                        summary,
                                        through,
                                        conversation,
                                        version,
                                        through)
                                == 1);
    }



    @Override
    public List<Entry> coveredUsers(String conversation, long through, int limit) {
        return jdbc.query("""
                SELECT seq,text FROM record
                WHERE conversation_id=? AND role='user' AND seq<=? ORDER BY seq DESC LIMIT ?
                """, (rs, row) -> new Entry(rs.getLong("seq"), AgentProtocol.Message.text("user", rs.getString("text"))),
                conversation, through, limit);
    }

    @Override
    public boolean hasRecord(String conversation, long seq) {
        return count("SELECT count(*) FROM record WHERE conversation_id=? AND seq=?", conversation, seq) == 1;
    }

    @Override
    public List<Map<String, Object>> timeline(String conversation) {
        return publicTimeline.all(conversation);
    }

    public List<Map<String, Object>> recordsAfter(String conversation, long seq, int limit) {
        return publicTimeline.records(conversation, seq, limit);
    }

    public List<Map<String, Object>> pendingAfter(String conversation, long seq, int limit) {
        return publicTimeline.pending(conversation, seq, limit);
    }

    private static final String PUBLIC_RUN =
            "SELECT id,state,detail,started_at,ended_at,requests,tokens,allowance FROM run WHERE conversation_id=?";

    @Override
    public List<Map<String, Object>> runs(String conversation) {
        var rows = jdbc.queryForList(PUBLIC_RUN + " ORDER BY started_at DESC", conversation);
        rows.forEach(this::addActivity);
        return rows;
    }

    public Map<String, Object> publicRun(String conversation, String runId) {
        var row = jdbc.queryForMap(PUBLIC_RUN + " AND id=?", conversation, runId);
        addActivity(row);
        return row;
    }

    private void addActivity(Map<String, Object> row) {
        row.put("waitingForModel", "RUNNING".equals(row.get("state")) && waitingForModel.contains(row.get("id")));
    }

    @Override
    public void modelReturned(String run) {
        if (waitingForModel.remove(run)) {
            changes.mark(Part.RUN, run(run).conversationId(), run);
        }
    }

    @Override
    public void interruptImports() {
        if (tx(() -> jdbc.update("UPDATE project SET state='FAILED',detail='上次导入被中断，请重新导入'"
                + " WHERE state='IMPORTING'")) != 0) {
            changes.mark(Part.PROJECTS, null);
        }
    }

    @Override
    public List<Map<String, Object>> activeTools(String conversation) {
        return activeTools(conversation, null);
    }

    public List<Map<String, Object>> activeTools(String conversation, String invocation) {
        String query = "SELECT i.id,i.run_id,i.assistant_seq,i.provider_id,i.name,i.state "
                + "FROM invocation i JOIN run r ON i.run_id=r.id WHERE r.conversation_id=? AND i.state='ADMITTED'";
        var rows = invocation == null ? jdbc.queryForList(query, conversation)
                : jdbc.queryForList(query + " AND i.id=?", conversation, invocation);
        for (var row : rows) {
            row.put(
                    "frames",
                    jdbc.queryForList(
                            "SELECT channel,CAST(substr(bytes,-1024) AS TEXT) text FROM (SELECT"
                                + " seq,channel,bytes FROM captured WHERE invocation_id=? ORDER BY"
                                + " seq DESC LIMIT 4) ORDER BY seq",
                            row.get("id")));
        }
        return rows;
    }

    private Map<String, Object> lookupPage(String conversation, String kind, String ref, int offset, int limit) {
        if ("output".equals(kind)) {
            return output(conversation, ref, offset, limit, true);
        }
        if (!"history".equals(kind)) {
            throw new WorkbenchRejection(Kind.INVALID, "未知查询");
        }
        if (!ref.isBlank()) {
            var records =
                    jdbc.queryForList(
                            "SELECT seq,role,text,calls,provider_id,tool_name FROM record WHERE"
                                    + " conversation_id=? AND seq=?",
                            conversation,
                            ref);
            if (records.isEmpty()) {
                throw new WorkbenchRejection(Kind.MISSING, "当前对话中没有这条记录");
            }
            byte[] bytes = encode(records.getFirst()).getBytes(StandardCharsets.UTF_8);
            int start = Math.min(offset, bytes.length);
            int end = (int) Math.min((long) start + limit, bytes.length);
            var page = new LinkedHashMap<>(pageContent(bytes, start, end, true));
            page.put("next", end);
            page.put("bytes", bytes.length);
            page.put("eof", end == bytes.length);
            return page;
        }
        long through = count("SELECT coalesce(max(seq),0) FROM record WHERE conversation_id=?", conversation);
        var entries = jdbc.queryForList("""
                SELECT seq,role,substr(text,1,384) AS text,length(text) AS chars,provider_id,tool_name
                FROM record WHERE conversation_id=? AND seq>? AND seq<=? ORDER BY seq LIMIT ?
                """, conversation, offset, through, Math.min(limit, 24));
        // 每次翻页本身都会新增历史。首页的 through 让模型能读到固定位置后停止。
        long next = entries.isEmpty() ? offset : ((Number) entries.getLast().get("seq")).longValue();
        return Map.of("entries", entries, "next", next, "through", through, "eof", next >= through);
    }

    @Override
    public Map<String, Object> output(String conversation, String id, int offset, int limit) {
        return output(conversation, id, offset, limit, false);
    }

    private Map<String, Object> output(String conversation, String id, int offset, int limit, boolean preferText) {
        if (count(
                        "SELECT count(*) FROM invocation i JOIN run r ON r.id=i.run_id WHERE i.id=?"
                                + " AND r.conversation_id=?",
                        id,
                        conversation)
                == 0) {
            throw new WorkbenchRejection(Kind.MISSING, "当前对话中没有该输出");
        }
        List<Map<String, Object>> chunks = new ArrayList<>();
        long[] total = {0};
        int[] returned = {0};
        jdbc.query(
                """
                WITH frames AS (
                    SELECT seq,channel,length(bytes) AS size,
                           sum(length(bytes)) OVER (ORDER BY seq) AS frame_end
                    FROM captured WHERE invocation_id=?
                ), bounds(page_start,page_end) AS (VALUES(?,?))
                SELECT channel,frame_end,
                    CASE WHEN frame_end>page_start AND frame_end-size<page_end THEN (
                        SELECT substr(bytes,max(0,page_start-(frame_end-size))+1,
                            min(frame_end,page_end)-max(frame_end-size,page_start)) FROM captured WHERE seq=frames.seq
                    ) END AS page
                FROM frames,bounds ORDER BY seq
                """,
                rs -> {
                    total[0] = rs.getLong("frame_end");
                    // 小帧的元数据也占模型窗口；达到本页帧数上限时从首个未返回字节续读。
                    if (preferText && chunks.size() >= 64) {
                        return;
                    }
                    byte[] page = rs.getBytes("page");
                    if (page != null && page.length > 0) {
                        var chunk = new LinkedHashMap<>(pageContent(page, 0, page.length, preferText));
                        chunk.put("channel", rs.getString("channel"));
                        chunks.add(chunk);
                        returned[0] += page.length;
                    }
                },
                id, offset, (long) offset + limit);
        return Map.of(
                "chunks",
                chunks,
                "next",
                Math.min((long) offset + returned[0], total[0]),
                "bytes",
                total[0],
                "gap",
                count("SELECT gap FROM invocation WHERE id=?", id) != 0);
    }

    private static Map<String, Object> pageContent(byte[] bytes, int start, int end, boolean preferText) {
        if (preferText) {
            try {
                var slice = ByteBuffer.wrap(bytes, start, end - start);
                return Map.of("text", StandardCharsets.UTF_8.newDecoder().decode(slice).toString());
            } catch (CharacterCodingException invalidUtf8) {
                // 二进制内容及被页边界切开的多字节字符，均须保留准确的原始字节。
            }
        }
        return Map.of("base64", Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes, start, end)));
    }
}
