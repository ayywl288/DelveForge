package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.domain.workbench.RunState;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 控制端保存事实；展示模型与提供者专用历史分别读取。 */
public interface Workbench {
    record Run(
            String id,
            String conversationId,
            String projectId,
            RunState state,
            long observed,
            boolean stop) {}

    record Ack(long sequence, String runId, boolean newlyStarted, String requestId, String messageId) {
        public Ack(long sequence, String runId, boolean newlyStarted) {
            this(sequence, runId, newlyStarted, null, null);
        }
    }

    record Call(
            String id,
            String runId,
            String providerId,
            String name,
            String arguments,
            String state,
            String container,
            String generation,
            String execId,
            String projectId,
            String executor) {
        public Call(String id, String runId, String providerId, String name, String arguments, String state,
                String container, String generation, String execId) {
            this(id, runId, providerId, name, arguments, state, container, generation, execId, null);
        }

        public Call(String id, String runId, String providerId, String name, String arguments, String state,
                String container, String generation, String execId, String projectId) {
            this(id, runId, providerId, name, arguments, state, container, generation, execId, projectId,
                    name.equals("Lookup") || name.equals("Preview") || name.equals(SkillSearch.NAME) ? "HOST" : "CONTAINER");
        }
    }

    record Receipt(String invocation, String state, Integer exit, boolean gap, String executor) {
        public Receipt(String invocation, String state, Integer exit, boolean gap) {
            this(invocation, state, exit, gap, null);
        }
    }

    /** 登记和撤销都引用最初的 routeId，重新投影同一调用沿用原有地址。 */
    record PreviewChange(String routeId, String project, ExecutionEnvironment.PreviewTarget target,
            String hostname, int port, boolean revoke) {}

    record ConversationPreview(String routeId, String project, ExecutionEnvironment.PreviewTarget target) {}

    /** 来源配置与当前 Run 的比较只用于本次请求；回执归属于同一助手批次。 */
    record Entry(long seq, AgentProtocol.Message message, boolean sameConfig, Receipt receipt, String skillMaterial) {
        public Entry(long seq, AgentProtocol.Message message, boolean sameConfig, Receipt receipt) {
            this(seq, message, sameConfig, receipt, "");
        }

        public Entry(long seq, AgentProtocol.Message message) {
            this(seq, message, false, null);
        }
    }

    record Context(String summary, long through, long version, List<Entry> records, List<String> skillRefs) {
        public Context(String summary, long through, long version, List<Entry> records) {
            this(summary, through, version, records, List.of());
        }
    }

    record Snapshot(Run run, Context context) {}

    record Output(String stdout, String stderr, long bytes, boolean truncated) {}

    String beginProject(String name, String source);

    void projectResult(String id, String workcopy, String error);

    List<Map<String, Object>> projects();

    String workcopy(String project);

    String conversation(String project, String name);

    List<Map<String, Object>> conversations(String project);

    default Ack receive(String conversation, String requestId, String text, int defaultLimit) {
        return receive(conversation, requestId, text, defaultLimit, null);
    }

    default Ack receive(String conversation, String requestId, String text, int defaultLimit, Integer requestLimit) {
        return receive(conversation, requestId, text, defaultLimit, requestLimit, List.of());
    }

    Ack receive(String conversation, String requestId, String text, int defaultLimit, Integer requestLimit,
            List<String> selectedSkillIds);

    RunCapabilities capabilities(String run);

    /** 仅恢复同一任务内已被压缩覆盖的显式选择，最近的消息优先。 */
    default List<String> coveredSkills(String run, long through) {
        return List.of();
    }

    List<RunCapabilities.Skill> skillCatalog(String conversation);

    default RunCapabilities.SkillCatalog skillStatus(String conversation) {
        return new RunCapabilities.SkillCatalog(skillCatalog(conversation), List.of());
    }

    default Ack receive(String conversation, String requestId, String text, int defaultLimit, Integer requestLimit,
            List<String> selectedSkillIds, String browserSession) {
        return receive(conversation, requestId, text, defaultLimit, requestLimit, selectedSkillIds);
    }

    default String start(String conversation, int allowance) {
        return start(conversation, allowance, null);
    }

    String start(String conversation, int defaultLimit, Integer newLimit);

    default String start(String conversation, int defaultLimit, Integer newLimit, String browserSession) {
        return start(conversation, defaultLimit, newLimit);
    }

    Run run(String id);

    List<Run> owners();

    /** 原子领取当前最早且项目空闲的任务，队满时返回空。 */
    java.util.Optional<String> claimNext();

    void restoreQueuedInputs(int defaultLimit);

    boolean unstarted(String run);

    WorkbenchModels.Choice modelChoice(String conversation);

    void selectModel(String conversation, WorkbenchModels.Choice choice);

    WorkbenchModels.Frozen runModel(String run);

    WorkbenchModels.Frozen activeModel(String conversation);

    int capacity();

    void lockEnvironment(String project, String operation);

    /** 显式重建持锁期间，返回该项目唯一待核对 Preview 的原代次和端口。 */
    Optional<ExecutionEnvironment.PreviewTarget> blockedPreviewTarget(String project);

    /** 核对与项目维护互斥。已有维护锁时，待维护结案后重新申请。 */
    boolean beginRecovery(String run);

    void unlockEnvironment(String project);

    String maintenance(String project);

    Snapshot next(String run);

    default boolean requestModel(String run) {
        return requestModel(run, 0);
    }

    /** 正数为本次决策采用的搜索批次。首个获准的传输尝试在扣减额度时一并消费。 */
    boolean requestModel(String run, long searchBatch);

    default void modelReturned(String run) {}

    default boolean assistant(String run, AgentProtocol.Reply reply) {
        return assistant(run, reply, capabilities(run).remoteTools());
    }

    boolean assistant(String run, AgentProtocol.Reply reply, List<RunCapabilities.RemoteTool> routes);

    RunCapabilities decisionCapabilities(String run, String invocation);

    record SearchHits(long batch, List<String> ids) {
        public SearchHits {
            ids = List.copyOf(ids);
        }
    }

    SearchHits searchHits(String run);

    /** 当前任务宿主已披露的标识，以及检查点前实际使用顺序。 */
    record DisclosureHistory(List<String> ids, List<String> covered, List<String> recent) {}

    DisclosureHistory disclosures(String run, long through);

    List<Call> pending(String run);

    boolean currentDecision(String run);

    boolean prepare(Call call, ExecutionEnvironment.Prepared prepared);

    boolean admit(Call call);

    /** 在当前决定下只准入排在首位、归属宿主的调用。 */
    boolean admitHost(Call call);

    Optional<ExternalAction.Approval> approval(Call call);

    Optional<ExternalAction.Approval> pendingApproval(String conversation);

    List<ExternalAction.Approval> unresolvedApprovals(String conversation);

    /** 仅供本地用户确认原对话中已结束的未知操作，记录一次且不调度执行。 */
    ExternalAction.Resolution resolveUnknownApproval(String conversation, String invocation,
            ExternalAction.Outcome outcome);

    boolean requestApproval(Call call, ExternalAction action);

    ExternalAction.State decideApproval(String conversation, String invocation, boolean approve);

    boolean admitApproved(Call call, ExternalAction checked);

    default boolean canApproveForSession(String conversation, ExternalAction.Approval approval, String browserSession) {
        return false;
    }

    default ExternalAction.State approveForSession(String conversation, String invocation, String browserSession) {
        throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "当前会话不能批准此操作");
    }

    default List<ExternalAction.SessionAccess> sessionApprovals(String conversation, String browserSession) {
        return List.of();
    }

    default void revokeSessionApproval(String conversation, String browserSession, String server) {}

    default void endApprovalSession(String browserSession) {}

    default Optional<RemoteTools.SessionPermit> admitWithSession(Call call, ExternalAction checked,
            RemoteTools.SessionScope live) {
        return Optional.empty();
    }

    default void remoteNotDispatched(Call call, String receipt) {
        result(call, receipt, null, false);
    }

    Optional<PreviewChange> previewChange(Call call);

    /** 原网关已确认退役后，原子失效原登记并写入这次调用的唯一失败回执。 */
    void finishRetiredPreview(Call call, String failureReceipt);

    PreviewChange stagePreview(Call call, ExecutionEnvironment.PreviewTarget target, Integer port, String revoke);

    Map<String, Integer> previewRoutes(String project, String generation);

    /** 只返回原登记回执已成功且仍未撤销的本对话路由。 */
    List<ConversationPreview> conversationPreviews(String conversation);

    /** 仅从已准入的 invocation 推导归属。查询公开记录与输出时不占用准入写锁。 */
    Map<String, Object> lookup(Call call, String kind, String ref, int offset, int limit);

    void capture(String call, String channel, byte[] bytes);

    Output excerpt(String call, int limit);

    void result(Call call, String text, Integer exit, boolean gap);

    /** 将有界宿主回执和可选的完整输出作为一次执行事实提交。 */
    void hostResult(Call call, String receipt, byte[] captured);

    void stop(String run);

    void cancelQueued(String run);

    void state(String run, RunState state, String detail);

    void usage(String run, long tokens);

    void cacheUsage(String run, AgentProtocol.Usage usage);

    void modelAttempts(String run, boolean compaction, List<Map<String, Object>> attempts, String failureDetail);

    boolean summarize(String conversation, long expectedVersion, long through, String summary);


    /** 按 record.seq 降序分页，只读取属于当前对话、已被冻结前缀覆盖的用户原文。 */
    List<Entry> coveredUsers(String conversation, long through, int limit);

    boolean hasRecord(String conversation, long seq);

    List<Map<String, Object>> timeline(String conversation);

    List<Map<String, Object>> activeTools(String conversation);

    void interruptImports();

    List<Map<String, Object>> runs(String conversation);

    Map<String, Object> output(String conversation, String id, int offset, int limit);
}
