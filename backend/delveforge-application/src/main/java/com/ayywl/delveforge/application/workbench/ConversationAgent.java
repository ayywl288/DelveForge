package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.agent.AgentModelFailure;
import com.ayywl.delveforge.application.agent.AgentModelPort;
import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.domain.workbench.RunState;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 前台准入、纠正消息、工具配对与恢复走同一控制端存储。模型和外部命令均在事务之外。 */
public final class ConversationAgent implements AutoCloseable {
    private final Workbench store;
    private final RemoteTools remote;
    private final ConcurrentHashMap<String, Thread> remoteCalls = new ConcurrentHashMap<>();
    private final ProjectFiles files;
    private final ExecutionEnvironment environment;
    private record RunModel(AgentModelPort model, ConversationContext context) {}

    private final java.util.function.Function<String, RunModel> resolveModel;
    private final ConcurrentHashMap<String, RunModel> runModels = new ConcurrentHashMap<>();
    private final ObjectMapper json;
    private final ObjectReader mcpArguments;
    private final int allowance;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<String> scheduled = ConcurrentHashMap.newKeySet();

    public ConversationAgent(
            Workbench store,
            ProjectFiles files,
            ExecutionEnvironment environment,
            AgentModelPort model,
            ConversationContext context,
            ObjectMapper json,
            int allowance) {
        this(store, files, environment, id -> new RunModel(model, context), json, allowance, RemoteTools.NONE);
    }

    public ConversationAgent(Workbench store, ProjectFiles files, ExecutionEnvironment environment,
            WorkbenchModels models, ObjectMapper json, int allowance) {
        this(store, files, environment, models, json, allowance, RemoteTools.NONE);
    }

    public ConversationAgent(Workbench store, ProjectFiles files, ExecutionEnvironment environment,
            WorkbenchModels models, ObjectMapper json, int allowance, RemoteTools remote) {
        this(store, files, environment, id -> {
            var config = store.runModel(id);
            var binding = models.bind(config);
            return new RunModel(binding.model(), new ConversationContext(store, binding.model(),
                    binding.counter(), config.budget(), store.capabilities(id)));
        }, json, allowance, remote);
    }

    private ConversationAgent(Workbench store, ProjectFiles files, ExecutionEnvironment environment,
            java.util.function.Function<String, RunModel> resolveModel, ObjectMapper json, int allowance,
            RemoteTools remote) {
        this.remote = remote;
        this.store = store;
        this.files = files;
        this.environment = environment;
        this.resolveModel = resolveModel;
        this.json = json;
        this.mcpArguments = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.allowance = requestLimit(allowance);
    }

    public String project(String name, String source) {
        return project(name, source, null);
    }

    public String defaultWorkspace() {
        return files.defaultWorkspace();
    }

    public String proposedWorkcopy(String name, String source, String workspace) {
        return files.proposedWorkcopy(required(name, 160), source, workspace);
    }

    public String project(String name, String source, String workspace) {
        String id = store.beginProject(required(name, 160), source);
        try {
            store.projectResult(id, files.prepare(id, name, source, workspace), null);
        } catch (RuntimeException e) {
            store.projectResult(id, null, e.getMessage());
            throw e;
        }
        return id;
    }

    public static String required(String value, int max) {
        if (value == null || value.isBlank() || value.length() > max) {
            throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "内容为空或超出长度上限");
        }
        return value;
    }

    public Workbench.Ack receive(String conversation, String request, String text) {
        return receive(conversation, request, text, null);
    }

    public int defaultRequestLimit() {
        return allowance;
    }

    /** 快捷入口按已登记代次和回环端口筛选。维护或登记不明时只展示历史记录。 */
    public Optional<List<String>> activePreviewRouteIds(String conversation) {
        List<Workbench.ConversationPreview> previews = store.conversationPreviews(conversation);
        boolean maintaining = !previews.isEmpty() && !store.maintenance(previews.getFirst().project()).isEmpty();
        return activePreviewRouteIds(previews, maintaining);
    }

    /** 从短读事务取得候选和维护标志后，单独核对宿主登记。 */
    public Optional<List<String>> activePreviewRouteIds(List<Workbench.ConversationPreview> previews, boolean maintaining) {
        if (previews.isEmpty()) {
            return Optional.of(List.of());
        }
        String project = previews.getFirst().project();
        if (maintaining) {
            return Optional.empty();
        }
        return environment.registeredPreviewTarget(project).map(target -> previews.stream()
                .filter(preview -> target.equals(preview.target()))
                .map(Workbench.ConversationPreview::routeId)
                .toList());
    }

    private static int requestLimit(int limit) {
        if (limit < 1 || limit > 10000) {
            throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "任务请求总上限须在 1 到 10000 之间");
        }
        return limit;
    }

    public Workbench.Ack receive(String conversation, String request, String text, Integer limit) {
        return receive(conversation, request, text, limit, List.of());
    }

    public Workbench.Ack receive(String conversation, String request, String text, Integer limit, List<String> ids) {
        return receive(conversation, request, text, limit, ids, null);
    }

    public Workbench.Ack receive(String conversation, String request, String text, Integer limit, List<String> ids,
            String browserSession) {
        var ack = store.receive(
                        conversation, required(request, 120), required(text, 64000),
                        allowance, limit == null ? null : requestLimit(limit), ids, browserSession);
        if (ack.newlyStarted()) {
            schedule(ack.runId(), false);
        }
        dispatch();
        return ack;
    }

    public String start(String conversation) {
        return start(conversation, null);
    }

    public String start(String conversation, Integer limit) {
        return start(conversation, limit, null);
    }

    public String start(String conversation, Integer limit, String browserSession) {
        String id = store.start(conversation, allowance, limit == null ? null : requestLimit(limit), browserSession);
        if (store.run(id).state() == RunState.RUNNING) {
            schedule(id, false);
        }
        dispatch();
        return id;
    }

    public ExternalAction.State decideApproval(String conversation, String invocation, boolean approve) {
        ExternalAction.State state = store.decideApproval(conversation, invocation, approve);
        dispatch();
        return state;
    }

    public ExternalAction.State approveForSession(String conversation, String invocation, String browserSession) {
        ExternalAction.State state = store.approveForSession(conversation, invocation, browserSession);
        dispatch();
        return state;
    }

    public void stop(String id) {
        store.stop(id);
        var state = store.run(id).state();
        if (!state.ownsForeground()) {
            if (state == RunState.STOPPED) {
                forgetModel(id);
            }
            return;
        }
        if (state == RunState.BLOCKED) {
            recover(id);
            return;
        }
        // 仅封存已准入的调用。工作线程负责在所有前置调用后提交配对结果。
        workers.execute(
                () -> {
                    for (var call : store.pending(id)) {
                        if (call.executor().equals("MCP")) {
                            Thread request = remoteCalls.get(call.id());
                            if (request != null) {
                                request.interrupt();
                            }
                        } else if (call.state().equals("ADMITTED") && !hostTool(call)) {
                            try {
                                environment.reconcile(call, true);
                            } catch (RuntimeException failure) {
                                store.state(
                                        id, RunState.BLOCKED, "停止请求已保存，前台执行仍待核对：" + safe(failure));
                            }
                        }
                    }
                });
    }

    public void recover(String id) {
        if (!store.beginRecovery(id)) {
            return;
        }
        schedule(id, true);
    }

    public void startup() {
        store.interruptImports();
        store.restoreQueuedInputs(allowance);
        for (var run : store.owners()) {
            if (store.unstarted(run.id())) {
                schedule(run.id(), false);
            } else {
                recover(run.id());
            }
        }
        dispatch();
    }

    private void dispatch() {
        while (!workers.isShutdown()) {
            Optional<String> next = store.claimNext();
            if (next.isEmpty()) {
                return;
            }
            schedule(next.get(), false);
        }
    }

    public synchronized void maintain(String project, String action) {
        if (action.equals("Check")) {
            if (store.maintenance(project).isEmpty() || !environment.maintenanceEnded(project)) {
                throw new WorkbenchRejection(WorkbenchRejection.Kind.BUSY, "尚不能确认项目维护已经结束");
            }
        } else {
            if (!List.of("Restart", "Rebuild", "Rollback").contains(action)) {
                throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "请选择重启或重建项目环境");
            }
            environment.checkMaintenanceRegistration(project);
            store.lockEnvironment(project, action);
            try {
                environment.maintain(project, action);
            } catch (RuntimeException failure) {
                if (environment.maintenanceEnded(project)) {
                    store.unlockEnvironment(project);
                    dispatch();
                }
                throw failure;
            }
        }
        store.unlockEnvironment(project);
        store.owners().stream().filter(run -> run.projectId().equals(project) && run.state() == RunState.BLOCKED)
                .forEach(run -> recover(run.id()));
        dispatch();
    }

    public Optional<String> chooseSourceFolder(boolean destination) {
        return files.chooseSourceFolder(destination);
    }

    public void open(String project) {
        files.open(project, store.workcopy(project));
    }

    private void schedule(String id, boolean recovering) {
        if (scheduled.add(id)) {
            workers.execute(
                    () -> {
                        try {
                            if (recovering) {
                                reconcileRun(id);
                            } else {
                                loop(id);
                            }
                        } catch (RuntimeException e) {
                            var pending = store.pending(id);
                            // 未确认的容器执行和已准入的 Preview 都要保留现场；只读 Lookup 可以直接配对中断回执。
                            if (pending.stream().anyMatch(c -> c.state().equals("ADMITTED")
                                    && (!hostTool(c) || c.name().equals("Preview")))) {
                                store.state(id, RunState.BLOCKED, "前台执行待核对：" + safe(e));
                            } else {
                                for (var call : pending) {
                                    interrupted(call);
                                }
                                store.state(
                                        id,
                                        store.run(id).stop() ? RunState.STOPPED : RunState.PAUSED,
                                        safe(e));
                            }
                        } finally {
                            scheduled.remove(id);
                            // “继续”可能恰好发生在旧工作线程准备退出时；补上已提交的新调度。
                            if (!workers.isShutdown()) {
                                var state = store.run(id).state();
                                if (state == RunState.RUNNING || state == RunState.RECONCILING) {
                                    schedule(id, state == RunState.RECONCILING);
                                } else if (state != RunState.PAUSED && state != RunState.BLOCKED) {
                                    forgetModel(id);
                                }
                                dispatch();
                            }
                        }
                    });
        }
    }

    private void forgetModel(String id) {
        var runtime = runModels.remove(id);
        if (runtime != null) {
            runtime.context().forget(id);
        }
    }

    private static String safe(RuntimeException e) {
        // 外部异常不转发 HTTP 请求体、响应或原始命令。
        if (e instanceof AgentModelFailure failure) {
            return ModelRequests.describe(failure);
        }
        if (e instanceof com.ayywl.delveforge.application.agent.AgentException a) {
            return switch (a.code()) {
                case "SKILLS_MOUNT_REQUIRED" -> "原项目环境缺少只读用户 Skills 挂载，请在工作副本面板显式重建环境。";
                case "MODEL_AUTHORIZATION" -> "提供方未接受当前凭据。请检查密钥及模型权限。";
                case "MODEL_ACCESS_DENIED" -> "当前账户没有访问模型的权限。请检查提供方账户。";
                case "MODEL_CAPABILITY_UNSUPPORTED" -> "提供方不支持所选工具或思考设置。可结束任务后更换配置。";
                case "MODEL_NOT_AVAILABLE" -> "当前端点或账户无法使用此模型。可以结束任务并选择其他模型。";
                case "MODEL_CREDENTIAL_CHANGED" -> "本次任务绑定的凭据已更换或删除。请结束此任务后重新发送。";
                case "MODEL_BILLING" -> "提供方账户余额或付款权限不足。请检查账户后继续。";
                case "MODEL_RATE_LIMIT" -> "模型账户已限流或额度不足。请检查额度后继续。";
                case "MODEL_CONTEXT_LENGTH" -> "提供方拒绝本次上下文长度。可结束任务，改用更大窗口的模型。";
                case "MODEL_OPTIONS_REJECTED" -> "提供方拒绝当前模型或参数。请检查区域、模型权限与思考设置。";
                default -> a.code();
            };
        }
        return "控制操作失败（" + e.getClass().getSimpleName() + "）";
    }

    private void loop(String id) {
        while (!Thread.currentThread().isInterrupted()) {
            var run = store.run(id);
            if (run.stop()) {
                reconcileRun(id);
                return;
            }
            if (run.state() != RunState.RUNNING) {
                return;
            }
            var calls = store.pending(id);
            if (!calls.isEmpty()) {
                if (!tool(run, calls.getFirst())) {
                    return;
                }
                continue;
            }
            var snapshot = store.next(id);
            var runtime = runModels.computeIfAbsent(id, resolveModel);
            var decision = remote == RemoteTools.NONE ? runtime.context() : runtime.context().decision(id, remote, snapshot.context().through());
            var messages = decision.build(snapshot);
            if (messages.isEmpty()) {
                continue;
            }
            var admitted =
                    ModelRequests.call(store, runtime.model(), id, messages, decision.tools(), decision.searchBatch());
            if (admitted.isEmpty()) {
                continue;
            }
            var reply = admitted.get();
            validate(reply);
            store.assistant(id, reply, decision.routes());
        }
    }

    private void validate(AgentProtocol.Reply reply) {
        var ids = new HashSet<String>();
        if (reply.calls().isEmpty() && (reply.text() == null || reply.text().isBlank())) {
            throw new IllegalArgumentException("模型响应为空");
        }
        for (var c : reply.calls()) {
            if (c.id() == null
                    || c.id().isBlank()
                    || !ids.add(c.id())
                    || c.name() == null
                    || c.arguments() == null) {
                throw new IllegalArgumentException("模型工具协议不完整");
            }
        }
    }

    private boolean tool(Workbench.Run run, Workbench.Call call) {
        if (!call.state().equals("PROPOSED")) {
            reconcileRun(run.id());
            return false;
        }
        var capabilities = store.decisionCapabilities(run.id(), call.id());
        if (capabilities.fixedMcp() && McpToolSelection.CALL_NAME.equals(call.name())) {
            skip(call, McpToolSelection.envelope(call.arguments()) == null,
                    "请用已披露的 id 和 arguments 对象调用；未知或失效的工具请先 search_mcp_tools。调用未开始。");
            return true;
        }
        if (!(capabilities.fixedMcp() && call.executor().equals("MCP"))
                && capabilities.tools().stream().noneMatch(tool -> tool.name().equals(call.name()))) {
            boolean canSearch = capabilities.searchable() && call.name().startsWith("mcp_");
            skip(call, capabilities.fixedMcp() && canSearch
                    ? "请用 call_mcp_tool 调用本任务已披露的 id。未知工具先用 search_mcp_tools 搜索。调用未开始。"
                    : canSearch
                    ? "本轮未提供此 MCP 工具，调用未开始。请用 search_mcp_tools 按具体工具名重新搜索，"
                            + "仅在下一轮实际提供该工具定义时调用。搜索结果不会让工具在后续各轮持续可用。"
                    : "本任务未登记此工具，调用未开始");
            return true;
        }
        try {
            if (call.name().equals(SkillSearch.NAME)) {
                if (call.arguments().length() > 1024 || !store.admitHost(call)) {
                    skip(call, "搜索参数过长或任务已改变，未执行");
                    return true;
                }
                try {
                    var page = SkillSearch.find(capabilities, mcpArguments.readTree(call.arguments()));
                    store.result(call, serialize(Map.of("invocation", call.id(), "operationStatus", "SUCCEEDED",
                            "value", page)), null, false);
                } catch (IllegalArgumentException | JsonProcessingException invalid) {
                    hostFailure(call, "请使用至多 128 字的 query 和有效的 offset");
                }
                return true;
            }
            if (call.name().equals(McpToolSelection.NAME)) {
                search(call, capabilities);
                return true;
            }
            if (call.executor().equals("MCP")) {
                if (call.arguments().length() > 64 * 1024) {
                    skip(call, true, "远端工具参数超出大小限制，未执行");
                    return true;
                }
                return remoteTool(run, call, mcpArguments.readTree(call.arguments()), capabilities);
            }
            var a = json.readTree(call.arguments());
            if (a != null && a.isObject() && call.name().equals("Lookup")) {
                lookup(call, a);
                return true;
            }
            if (a != null && a.isObject() && call.name().equals("Preview")) {
                return preview(call, a);
            }
            if (a == null || !a.isObject()
                    || !List.of("Read", "Edit", "Write", "Bash").contains(call.name())
                    || call.name().equals("Bash") && !a.path("command").isTextual()) {
                skip(call, "工具或参数无效，未执行");
                return true;
            }
        } catch (JsonProcessingException e) {
            skip(call, "参数 JSON 无效，未执行");
            return true;
        }

        if (!store.currentDecision(run.id())) {
            skip(call, "新输入或停止请求先到，此调用未开始");
            return true;
        }
        var prepared = environment.prepare(run, call);
        if (!store.prepare(call, prepared) || !store.admit(call)) {
            skip(call, "新输入或停止请求先到，此调用未开始");
            return true;
        }
        var active = store.pending(run.id()).getFirst();
        boolean gap = false;
        boolean timeout = false;
        try {
            environment.execute(
                    active, (stream, bytes) -> store.capture(active.id(), stream, bytes));
        } catch (ExecutionEnvironment.TimedOut expired) {
            gap = true;
            timeout = true;
        } catch (RuntimeException lost) {
            gap = true;
        }
        return finish(active, gap, timeout);
    }

    private void search(Workbench.Call call, RunCapabilities capabilities) {
        if (call.arguments().length() > 1024 || !store.admitHost(call)) {
            skip(call, "搜索参数过长或任务已改变，未执行");
            return;
        }
        try {
            var args = mcpArguments.readTree(call.arguments());
            var catalogue = McpToolSelection.inspect(capabilities, remote, false);
            var disclosure = capabilities.fixedMcp()
                    ? runModels.computeIfAbsent(call.runId(), resolveModel).context().selection().find(args, catalogue.tools()) : null;
            List<?> candidates = disclosure == null ? McpToolSelection.search(args, catalogue.tools()) : disclosure.tools();
            var issues = new TreeMap<>(catalogue.issues());
            if (args.has("server")) {
                issues.keySet().retainAll(List.of(args.path("server").textValue()));
            }
            if (disclosure != null && disclosure.omitted() > 0 && candidates.isEmpty()) {
                hostFailure(call, "匹配的完整工具定义超出披露预算，无法加载。请勿重复相同搜索。");
                return;
            }
            String status = issues.isEmpty() ? (candidates.isEmpty() ? "NO_MATCH" : "MATCHED")
                    : candidates.isEmpty() ? "INCOMPLETE" : "PARTIAL";
            store.result(call, serialize(Map.of("invocation", call.id(), "operationStatus",
                    "INCOMPLETE".equals(status) ? "FAILED" : "SUCCEEDED", "catalogueStatus", status,
                    "catalogueIssues", issues, "value", candidates,
                    "omitted", disclosure == null ? 0 : disclosure.omitted(),
                    "estimatedSchemaTokens", disclosure == null ? 0 : disclosure.estimatedTokens())), null, false);
        } catch (IllegalArgumentException | JsonProcessingException invalid) {
            hostFailure(call, "请提供搜索关键词 query，可用 server 指定连接 ID");
        }
    }

    private boolean remoteTool(Workbench.Run run, Workbench.Call call, JsonNode arguments, RunCapabilities capabilities) {
        var tool = capabilities.remoteTools().stream()
                .filter(route -> route.definition().name().equals(call.name())).findFirst();
        if (tool.isEmpty() || tool.get().policy() == RunCapabilities.ExecutionPolicy.DENY
                || !remote.valid(tool.get(), arguments)) {
            skip(call, tool.isPresent() && tool.get().policy() != RunCapabilities.ExecutionPolicy.DENY,
                    "此远端工具或参数未获准，调用未开始");
            return true;
        }
        var route = tool.get();
        if (route.policy().requiresApproval()) {
            return approvedTool(run, call, arguments, capabilities, route);
        }
        if (store.admitHost(call)) {
            completeRemote(call, () -> remote.execute(route, arguments), false);
        } else {
            skip(call, "新输入或停止请求先到，此调用未开始");
        }
        return true;
    }

    private boolean approvedTool(Workbench.Run run, Workbench.Call call, JsonNode arguments,
            RunCapabilities capabilities, RunCapabilities.RemoteTool route) {
        if (!store.currentDecision(run.id())) {
            skip(call, "新输入或停止请求先到，外部操作未发送");
            return true;
        }
        ExternalAction checked;
        var approval = store.approval(call);
        try {
            checked = awaitRemote(call, () -> remote.approval(route, arguments, capabilities));
            if (route.policy() == RunCapabilities.ExecutionPolicy.ASK) {
                var scope = awaitRemote(call, () -> remote.sessionScope(route, capabilities));
                var permit = store.admitWithSession(call, checked, scope);
                if (permit.isPresent()) {
                    completeRemote(call, () -> remote.executeSessionApproved(route, arguments, checked, permit.get()),
                            true);
                    return true;
                }
            }
            if ((approval.isEmpty() || approval.get().state() == ExternalAction.State.PENDING)
                    && store.requestApproval(call, checked)) {
                return false;
            }
            if (approval.isEmpty() || !store.admitApproved(call, checked)) {
                skip(call, "审批已失效或远端审阅版本发生变化，外部操作未发送");
                return true;
            }
        } catch (RuntimeException failure) {
            skip(call, remoteDetail(failure, "无法确认外部操作的审批依据，操作未发送"));
            return true;
        }
        completeRemote(call, () -> remote.executeApproved(route, arguments, checked), true);
        return true;
    }

    private <T> T awaitRemote(Workbench.Call call, java.util.function.Supplier<T> operation) {
        // 只中断请求线程。即使停止和结果同时到达，工作线程也能写入真实的配对回执。
        var completed = new java.util.concurrent.CompletableFuture<T>();
        Thread request = Thread.ofVirtual().unstarted(() -> {
            try {
                if (workers.isShutdown() || store.run(call.runId()).stop()) {
                    throw new RemoteTools.NotDispatched("发送前任务已停止，操作未发送");
                }
                completed.complete(operation.get());
            } catch (Throwable failure) {
                completed.completeExceptionally(failure);
            }
        });
        remoteCalls.put(call.id(), request);
        try {
            request.start();
            return completed.join();
        } finally {
            remoteCalls.remove(call.id(), request);
        }
    }

    private void completeRemote(Workbench.Call call, java.util.function.Supplier<Map<String, Object>> operation,
            boolean externalWrite) {
        try {
            Map<String, Object> value = awaitRemote(call, operation);
            byte[] payload = serialize(value).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] captured = null;
            if (payload.length > 24_000) {
                captured = payload;
                String text = String.valueOf(value.getOrDefault("text", ""));
                int end = text.offsetByCodePoints(0, Math.min(2400, text.codePointCount(0, text.length())));
                value = Map.of("text", text.substring(0, end), "displayTruncated", true, "bytes", payload.length,
                        "lookup", Map.of("kind", "output", "ref", call.id()));
            }
            store.hostResult(call, serialize(Map.of("invocation", call.id(), "operationStatus", "SUCCEEDED", "value", value)), captured);
        } catch (java.util.concurrent.CompletionException failure) {
            if (failure.getCause() instanceof RemoteTools.NotDispatched stale) {
                store.remoteNotDispatched(call, serialize(Map.of("invocation", call.id(),
                        "operationStatus", "SKIPPED", "detail", stale.getMessage())));
                return;
            }
            String detail = remoteDetail(failure, "远端请求中断，结果未知");
            hostFailure(call, externalWrite ? detail + "；外部状态待核对，请先使用只读工具查询结果。" : detail);
        }
    }

    private static String remoteDetail(RuntimeException failure, String fallback) {
        Throwable cause = failure instanceof java.util.concurrent.CompletionException ? failure.getCause() : failure;
        return cause instanceof WorkbenchRejection || cause instanceof RemoteTools.NotDispatched
                ? cause.getMessage() : fallback;
    }

    private void lookup(Workbench.Call call, JsonNode arguments) {
        String kind = arguments.path("kind").asText("");
        String ref = arguments.path("ref").asText("");
        if (!Set.of("history", "output").contains(kind)
                || arguments.has("ref") && !arguments.get("ref").isTextual()
                || ref.length() > 200 || kind.equals("output") && ref.isBlank()
                || !optionalRange(arguments.get("offset"), 0, 1 << 30)
                || !optionalRange(arguments.get("limit"), 1, 8192)
                || !Set.of("kind", "ref", "offset", "limit").containsAll(arguments.properties().stream()
                        .map(Map.Entry::getKey).toList())) {
            skip(call, "查询参数无效，未执行");
            return;
        }
        if (!store.admitHost(call)) {
            skip(call, "新输入或停止请求先到，此调用未开始");
            return;
        }

        Map<String, Object> value;
        try {
            value = store.lookup(call, kind, ref, arguments.path("offset").asInt(0),
                    arguments.path("limit").asInt(4096));
        } catch (WorkbenchRejection rejected) {
            hostFailure(call, rejected.kind() == WorkbenchRejection.Kind.MISSING
                    ? "当前对话中没有对应资料" : "查询未获准");
            return;
        } catch (RuntimeException failure) {
            hostFailure(call, "读取对话资料失败");
            return;
        }
        store.result(call, serialize(Map.of("invocation", call.id(), "operationStatus", "SUCCEEDED", "value", value)),
                null, false);
    }

    private static boolean optionalRange(JsonNode value, int minimum, int maximum) {
        return value == null || value.isIntegralNumber() && value.canConvertToInt()
                && value.intValue() >= minimum && value.intValue() <= maximum;
    }

    private static boolean hostTool(Workbench.Call call) {
        return !call.executor().equals("CONTAINER");
    }

    private boolean preview(Workbench.Call call, JsonNode arguments) {
        JsonNode port = arguments.get("port");
        String revoke = arguments.path("revoke").asText("");
        if (arguments.size() != 1 || (port != null
                ? !optionalRange(port, 1, 65535)
                : !revoke.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) {
            skip(call, "提供一个 HTTP 服务端口，或用 revoke 指定要撤销的 routeId");
            return true;
        }
        if (!store.admitHost(call)) {
            skip(call, "新输入或停止请求先到达，此调用未开始");
            return true;
        }
        String project = store.run(call.runId()).projectId();
        ExecutionEnvironment.PreviewTarget target;
        try {
            target = port == null ? environment.previewTarget(project) : environment.newPreviewTarget(project);
            if (port != null) {
                environment.probePreview(project, target, port.intValue());
            }
        } catch (WorkbenchRejection rejected) {
            hostFailure(call, rejected.getMessage());
            return true;
        } catch (RuntimeException unavailable) {
            hostFailure(call, "无法验证预览环境或服务。检查原回环端口是否可用，以及 HTTP 服务是否监听 0.0.0.0");
            return true;
        }
        Workbench.PreviewChange change;
        try {
            // 先提交意图，网关接受快照后才发送带 URL 的配对回执。
            change = store.stagePreview(call, target, port == null ? null : port.intValue(),
                    port == null ? revoke : null);
        } catch (WorkbenchRejection rejected) {
            hostFailure(call, rejected.getMessage());
            return true;
        }
        return projectPreview(call, change);
    }

    private boolean projectPreview(Workbench.Call call, Workbench.PreviewChange change) {
        try {
            Map<String, Integer> routes = store.previewRoutes(change.project(), change.target().generation());
            environment.applyPreview(change.project(), change.target(), routes);
        } catch (RuntimeException unavailable) {
            // 响应可能在网关应用后丢失。保留调用和原地址，核对时仅重新投影相同意图。
            store.state(call.runId(), RunState.BLOCKED,
                    "预览网关未确认原地址。恢复回环端口 " + change.target().hostPort()
                            + " 后重新核对，或在项目环境中显式重建并重新登记");
            return false;
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("action", change.revoke() ? "revoke" : "register");
        value.put("routeId", change.routeId());
        value.put("port", change.port());
        if (!change.revoke()) {
            value.put("url", "http://" + change.hostname() + ":" + change.target().hostPort());
        }
        store.result(call, serialize(Map.of("invocation", call.id(), "operationStatus", "SUCCEEDED", "value", value)),
                null, false);
        return true;
    }

    private void hostFailure(Workbench.Call call, String detail) {
        store.result(call, serialize(Map.of("invocation", call.id(), "operationStatus", "FAILED", "detail", detail)),
                null, false);
    }

    private boolean finish(Workbench.Call call, boolean gap, boolean timeout) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var proof = environment.reconcile(call, true);
                if (proof.ended()) {
                    var bytes = store.excerpt(call.id(), 24000);
                    var facts = new LinkedHashMap<String, Object>();
                    facts.put("invocation", call.id());
                    facts.put("exit", proof.exit());
                    facts.put("stdout", bytes.stdout());
                    facts.put("stderr", bytes.stderr());
                    facts.put("capturedBytes", bytes.bytes());
                    facts.put("displayTruncated", bytes.truncated());
                    facts.put("outputGap", gap);
                    facts.put("detail", proof.detail());
                    facts.put("timedOut", timeout);
                    facts.put("stopRequested", store.run(call.runId()).stop());
                    if (gap || proof.exit() == null) {
                        facts.put("next", "先检查当前文件及服务，再决定进一步操作");
                    }
                    store.result(call, serialize(facts), proof.exit(), gap);
                    return true;
                }
            } catch (RuntimeException e) {
                if (attempt == 2) {
                    break;
                }
            }
            try {
                Thread.sleep(200L * (attempt + 1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        store.state(call.runId(), RunState.BLOCKED, "无法证明前台进程已结束。恢复 Docker 后重新核对，必要时显式重启该项目环境。");
        return false;
    }

    private void reconcileRun(String id) {
        store.state(id, RunState.RECONCILING, "正在核对原前台执行");
        for (var c : store.pending(id)) {
            if (c.state().equals("ADMITTED") && c.name().equals("Preview")) {
                Optional<Workbench.PreviewChange> change = store.previewChange(c);
                if (change.isEmpty()) {
                    hostFailure(c, "预览在持久登记之前中断");
                } else if (!recoverPreview(c, change.get())) {
                    return;
                }
            } else if (c.state().equals("ADMITTED") && !hostTool(c)) {
                if (!finish(c, true, false)) {
                    return;
                }
            } else {
                interrupted(c);
            }
        }
        boolean stopped = store.run(id).stop();
        store.state(
                id,
                stopped ? RunState.STOPPED : RunState.PAUSED,
                stopped ? "前台已结束，已完成的修改保留" : "已核对前台执行，继续时将使用实际工作副本和留存记录");
    }

    private boolean recoverPreview(Workbench.Call call, Workbench.PreviewChange change) {
        ExecutionEnvironment.PreviewTarget active;
        try {
            active = environment.previewTarget(change.project());
        } catch (RuntimeException unavailable) {
            store.state(call.runId(), RunState.BLOCKED,
                    "无法核对原预览环境。恢复回环端口 " + change.target().hostPort()
                            + " 后重新核对，或在项目环境中显式重建并重新登记");
            return false;
        }
        if (!active.equals(change.target())) {
            if (active.generation().equals(change.target().generation())
                    || !environment.previewRetired(change.project(), change.target())) {
                store.state(call.runId(), RunState.BLOCKED,
                        "原预览网关尚未确认退役。请核对环境维护，或显式重建项目后重新核对");
                return false;
            }
            String receipt = serialize(Map.of("invocation", call.id(), "operationStatus", "FAILED",
                    "detail", "原预览网关及路由已退役，请在当前环境重新登记"));
            store.finishRetiredPreview(call, receipt);
            return true;
        }
        return projectPreview(call, change);
    }

    private void interrupted(Workbench.Call call) {
        if (call.state().equals("ADMITTED") && call.executor().equals("MCP")) {
            hostFailure(call, "已准入的远端调用中断，结果未知，未重新执行");
        } else if (call.state().equals("ADMITTED") && Set.of("Lookup", SkillSearch.NAME).contains(call.name())) {
            // 宿主退出后读取不可能仍在运行；未保存的页面不重新查询，也不推断查询结果。
            hostFailure(call, "宿主查询中断，结果未保存");
        } else {
            skip(call, "控制端中断或用户停止，调用未开始");
        }
    }

    private void skip(Workbench.Call call, String detail) {
        skip(call, false, detail);
    }

    private void skip(Workbench.Call call, boolean invalid, String detail) {
        var receipt = json.createObjectNode().put("invocation", call.id()).put("notStarted", true).put("detail", detail);
        if (invalid) {
            receipt.put("mcpInvalid", true);
        }
        store.result(call, serialize(receipt), null, false);
    }

    private String serialize(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("工具收据编码失败", e);
        }
    }

    @Override
    public void close() {
        workers.shutdownNow();
        remoteCalls.values().forEach(Thread::interrupt);
        // Run 进入终态后线程还会核对队列；等它退出再交还数据库。
        workers.close();
    }
}
