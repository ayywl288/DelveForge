package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.agent.AgentContextBudget;
import com.ayywl.delveforge.application.agent.AgentException;
import com.ayywl.delveforge.application.agent.AgentModelFailure;
import com.ayywl.delveforge.application.agent.AgentModelPort;
import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.agent.AgentProtocol.Message;
import com.ayywl.delveforge.application.agent.AgentTokenCounter;
import com.ayywl.delveforge.application.workbench.ConversationRetention.Originals;
import com.ayywl.delveforge.application.workbench.Workbench.Context;
import com.ayywl.delveforge.application.workbench.Workbench.Entry;
import com.ayywl.delveforge.application.workbench.Workbench.Run;
import com.ayywl.delveforge.domain.workbench.RunState;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 只替换模型请求视图；已配对的原始协议记录及输出始终保留在控制端。 */
public final class ConversationContext {
    public static final List<AgentProtocol.ToolSpec> TOOLS =
            List.of(
                    new AgentProtocol.ToolSpec(
                            "Read",
                            "从 1 起分页读取 UTF-8 文件。按 next 续读；有 nextByteOffset 时另传 byteOffset，直至 eof。",
                            schema(
                                    """
                                    "path":{"type":"string"},"start":{"type":"integer","minimum":1},"count":{"type":"integer","minimum":1,"maximum":500},"byteOffset":{"type":"integer","minimum":0}
                                    """,
                                    "\"path\"")),
                    new AgentProtocol.ToolSpec(
                            "Edit",
                            "以唯一精确匹配的 old 原文替换为 new，可保留 CRLF。",
                            schema(
                                    "\"path\":{\"type\":\"string\"},\"old\":{\"type\":\"string\"},\"new\":{\"type\":\"string\"}",
                                    "\"path\",\"old\",\"new\"")),
                    new AgentProtocol.ToolSpec(
                            "Write",
                            "创建新文件；覆盖已有文件必须提供 Read 返回的 expectedVersion。",
                            schema(
                                    "\"path\":{\"type\":\"string\"},\"content\":{\"type\":\"string\"},\"expectedVersion\":{\"type\":\"string\"}",
                                    "\"path\",\"content\"")),
                    new AgentProtocol.ToolSpec(
                            "Bash",
                            "在当前项目根目录启动新的 /bin/bash，可构建、测试、搜索、安装软件、启动服务。",
                            schema("\"command\":{\"type\":\"string\"}", "\"command\"")),
                    new AgentProtocol.ToolSpec(
                            "Lookup",
                            "查询本对话的公开历史或工具输出。history 省略 ref 时按记录编号浏览索引，指定 ref 时按字节读取该记录；output 的 ref 是 invocation。",
                            schema("""
                                    "kind":{"type":"string","enum":["history","output"]},
                                    "ref":{"type":"string","maxLength":200},
                                    "offset":{"type":"integer","minimum":0,"maximum":1073741824},
                                    "limit":{"type":"integer","minimum":1,"maximum":8192}
                                    """, "\"kind\"")),
                    new AgentProtocol.ToolSpec(
                            "Preview",
                            "提供 port 登记本项目的 HTTP 服务并取得独立 URL；或提供 revoke（原回执的 routeId）撤销路由。"
                                    + "只能选一项。登记仅确认服务可达，需另行核实具体页面并在最终答复中给出完整链接。",
                            schema("""
                                    "port":{"type":"integer","minimum":1,"maximum":65535},
                                    "revoke":{"type":"string","maxLength":36}
                                    """, "")));
    private final RunCapabilities capabilities;
    private final List<AgentProtocol.ToolSpec> tools;
    private final Workbench store;
    private final AgentModelPort model;
    private final AgentTokenCounter counter;
    private final AgentContextBudget budget;
    private final ConversationRetention retention;
    private final long searchBatch;
    private final String mcpMaterial;
    private final String mcpNotice;

    // 只在各 Run 内暂缓无效摘要。持久检查点由 SQLite 持有，关闭任务后可释放重试位置。
    private final ConcurrentHashMap<String, Deferred> deferred;

    private record Deferred(long version, long through, long tokens) {}

    void forget(String run) {
        deferred.remove(run);
    }

    public ConversationContext(
            Workbench store,
            AgentModelPort model,
            AgentTokenCounter counter,
            AgentContextBudget budget) {
        this(store, model, counter, budget, RunCapabilities.LEGACY);
    }

    public ConversationContext(Workbench store, AgentModelPort model, AgentTokenCounter counter,
            AgentContextBudget budget, RunCapabilities capabilities) {
        this(store, model, counter, budget, capabilities, new ConcurrentHashMap<>(), 0, "", "");
    }

    private ConversationContext(Workbench store, AgentModelPort model, AgentTokenCounter counter,
            AgentContextBudget budget, RunCapabilities capabilities, ConcurrentHashMap<String, Deferred> deferred,
            long searchBatch, String mcpMaterial, String mcpNotice) {
        this.mcpMaterial = mcpMaterial;
        this.mcpNotice = mcpNotice;
        this.searchBatch = searchBatch;
        this.deferred = deferred;
        this.capabilities = capabilities;
        this.tools = capabilities.tools();
        this.store = store;
        this.model = model;
        this.counter = counter;
        this.budget = budget;
        this.retention = new ConversationRetention(store, model, counter, budget, tools);
    }

    McpToolSelection selection() {
        return new McpToolSelection(counter, budget.usableInputTokens());
    }

    /** 摘要、历史裁剪和真正发出的请求共用本次工具视图。 */
    ConversationContext decision(String run, RemoteTools remote, long through) {
        if (capabilities.mcpCatalogues().isEmpty() && capabilities.remoteTools().isEmpty()) {
            return this;
        }
        var hits = capabilities.searchable() ? store.searchHits(run) : new Workbench.SearchHits(0, List.of());
        var live = McpToolSelection.inspect(capabilities, remote, !hits.ids().isEmpty());
        var selection = selection();
        if (capabilities.fixedMcp()) {
            var history = store.disclosures(run, through);
            var ids = new java.util.LinkedHashSet<String>();
            capabilities.remoteTools().forEach(tool -> ids.add(tool.definition().name()));
            ids.addAll(history.ids());
            var available = live.tools().stream().filter(tool -> ids.contains(tool.definition().name())).toList();
            var byId = available.stream().collect(java.util.stream.Collectors.toMap(t -> t.definition().name(), t -> t));
            var restored = new java.util.LinkedHashSet<>(history.recent());
            restored.addAll(history.covered());
            capabilities.remoteTools().forEach(tool -> restored.add(tool.definition().name()));
            var material = selection.material(capabilities,
                    restored.stream().map(byId::get).filter(java.util.Objects::nonNull).toList());
            String notice = live.issues().isEmpty() ? ""
                    : "宿主通知：以下 MCP 服务当前不可用，旧定义不能调用。目录变化需新任务重新发现。"
                            + new java.util.TreeMap<>(live.issues());
            return new ConversationContext(store, model, counter, budget, capabilities.withRoutes(available),
                    deferred, hits.batch(), material, notice);
        }
        var selected = capabilities.searchable() ? selection.select(capabilities, live.tools(), hits.ids())
                : capabilities.withRoutes(capabilities.remoteTools().stream().filter(live.tools()::contains).toList());
        if (!live.issues().isEmpty()) {
            var diagnostics = new ArrayList<>(selected.diagnostics());
            live.issues().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                    diagnostics.add(new RunCapabilities.Diagnostic("mcp:" + entry.getKey(), switch (entry.getValue()) {
                        case TIMEOUT -> "工具目录读取超时，暂时无法确认工具";
                        case CHANGED -> "工具目录已变化，请在新任务中重新发现";
                        case UNAVAILABLE -> "工具目录暂时不可用";
                    })));
            selected = new RunCapabilities(selected.instructions(), selected.catalog(), selected.remoteTools(),
                    selected.tools(), diagnostics, selected.mcpCatalogues());
        }
        return new ConversationContext(store, model, counter, budget, selected, deferred, hits.batch(), "", "");
    }

    long searchBatch() {
        return searchBatch;
    }

    List<RunCapabilities.RemoteTool> routes() {
        return capabilities.remoteTools();
    }

    private static String schema(String properties, String required) {
        return "{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{"
                + properties.strip()
                + "},\"required\":["
                + required
                + "]}";
    }

    public List<AgentProtocol.ToolSpec> tools() {
        return tools;
    }

    private String instructions(Workbench.Run run) {
        var identity = model.identity();
        return """
        你是用户个人项目的开发助手，帮助用户完成当前对话的任务。用中文与用户交流。
        控制端当前配置：提供方适配器 %s，服务端点来源 %s，请求模型 ID %s，思考模式 %s。
        回答身份问题时以此配置为准。历史对话中的自称不是配置事实；提供方实际部署的权重和精确版本无法在本地独立核实。
        项目工作副本根目录为 /projects/%s，Linux 工具共享同一文件系统，每次 Bash 都是新 shell。
        这份副本就是用户看到的结果。可直接解释或只读调查。

        任务执行
        根据当前任务自行选择工具。继续任务前检查相关文件和服务的当前状态，以已记录的退出码及输出缺口为依据，避免重复副作用。
        需要 HTTP 预览时，让服务监听 0.0.0.0 并保持后台运行。先用 Bash 在容器内逐一请求用户指定的页面路径，
        核对状态和各页独有内容；单页应用还要核对路由与组件，不能只凭首页或通用 HTML 的 200 判定成功。
        调用 Preview(port=实际端口) 登记。预览就绪时 Run 仍在进行。将回执 URL 拼上已核实的完整子路径，
        保留必要的查询和锚点。回复后保持服务和路由可用。
        普通预览的可选视觉检查不阻塞交付，不反复安装 Chrome。仅在用户明确要求截图或交互验证时将其作为必做项；
        若受阻，说明未完成的验证及原因，交付已核实的链接，不把 HTTP 检查说成视觉或交互验证。
        预览绑定本代环境的服务端口。要换新地址，先用 Preview(revoke=原 routeId) 撤销旧路由，再登记端口。
        需要保持服务时用 setsid -f 并重定向 stdin/stdout/stderr。用 Lookup 查询本对话资料：history 的 ref 为 [#N] 中的数字字符串，
        省略 ref 时按 next 翻页，读至首页的 through 即停。output 的 ref 为 invocation。字节页用 next 续读，gap 表示有输出未捕获。
        不向外发布项目。模型选择行动，平台负责授权、预算与执行事实。

        沟通与回复
        普通交付用两三句说清用户能感受到的变化和用法，紧接各页可点击的 Markdown 链接。验证只讲使用结论，技术细节留在工具区。
        语气示例：“可按日期筛选了。[订单](完整地址) 刷新后筛选仍保留，手机端未测。”
        原理或排错结合代码解释。审查时优先讲证据、影响和建议，区分推测。始终说明重要风险、未完成项和验证局限。
        """
                .formatted(identity.adapter(), identity.endpoint(), identity.requestedModel(),
                        identity.thinking(), run.projectId()) + capabilities.instructions()
                + capabilities.catalogText(counter, budget.usableInputTokens())
                + capabilities.diagnosticText();
    }

    private Message system(Run run, String summary, long through, Originals originals, List<String> refs) {
        var text = new StringBuilder(instructions(run));
        if (!refs.isEmpty()) {
            for (var skill : capabilities.catalog()) {
                if (refs.contains(skill.id())) {
                    text.append('\n').append(skill.id()).append(" → ").append(skill.path());
                }
            }
            text.append("\n当前任务已选用或读取的 Skills：").append(String.join(", ", refs))
                    .append("。已附完整正文时直接遵循，无需重复读取。若本次视图缺少相关完整正文，请在继续依赖它的步骤前按目录路径重新 Read，"
                            + "根据 next/eof 续读。此前读过一页并不表示已读完。\n");
        }
        if (through > 0) {
            text.append("\n此前任务检查点（覆盖至 [#").append(through).append("]）\n").append(summary);
        }
        if (originals.newestOmitted() > 0) {
            text.append("\n最近未逐字重放的历史用户消息 [#").append(originals.newestOmitted()).append("]。");
        }
        return Message.text("system", text.toString());
    }

    private List<Message> restoreSkills(Run run, Context ctx, Message system, Originals originals,
            List<Message> current, long before) {
        if (ctx.through() == 0 || ctx.skillRefs().isEmpty()) {
            return current;
        }
        long allowance = Math.min(16_000, budget.usableInputTokens() / 10);
        var restored = new ArrayList<Message>();
        for (String material : store.coveredSkills(run.id(), ctx.through())) {
            if (material.isBlank() || RunCapabilities.materialTokens(counter, material) > allowance) {
                continue;
            }
            restored.addFirst(Message.text("user", material));
            var prefix = new ArrayList<>(originals.messages());
            prefix.addAll(restored);
            var candidate = retention.view(system, prefix, ctx.records());
            long size = retention.count(candidate);
            if (size >= budget.triggerTokens() || size - before > allowance) {
                restored.removeFirst();
            } else {
                current = candidate;
            }
        }
        return current;
    }

    public List<Message> build(Workbench.Snapshot snapshot) {
        var messages = buildHistory(snapshot);
        if (messages.isEmpty() || mcpNotice.isEmpty()) {
            return messages;
        }
        var notified = new ArrayList<>(messages);
        notified.add(Message.text("user", mcpNotice));
        return retention.count(notified) <= budget.usableInputTokens() ? notified : messages;
    }

    private List<Message> buildHistory(Workbench.Snapshot snapshot) {
        Run run = snapshot.run();
        Context ctx = snapshot.context();
        List<Entry> records = ctx.records();
        var cuts = ConversationRetention.boundaries(records);
        if (cuts.isEmpty()) {
            return pause(run, "历史工具调用与回执未完整配对，无法安全重放。请检查本对话的原始记录。");
        }
        Originals originals = retention.originals(run.conversationId(), ctx.through());
        if (!mcpMaterial.isEmpty()) {
            var prefix = new ArrayList<>(originals.messages());
            prefix.add(Message.text("user", mcpMaterial));
            originals = new Originals(prefix, originals.newestOmitted());
        }
        Message system = system(run, ctx.summary(), ctx.through(), originals, ctx.skillRefs());
        var current = retention.view(system, originals.messages(), records);
        long before = retention.count(current);
        if (before < budget.triggerTokens()) {
            return restoreSkills(run, ctx, system, originals, current, before);
        }

        int unanswered = ConversationRetention.firstUnanswered(records);
        var mandatory = records.subList(unanswered, records.size());
        if (before > budget.usableInputTokens()
                && retention.count(retention.view(
                        system(run, "", 0, new Originals(List.of(), 0), ctx.skillRefs()), List.of(), mandatory)) > budget.usableInputTokens()) {
            return pause(run, "最新尚未回应的用户输入连同系统指令和工具超过上下文容量。请另开对话并缩短输入，或选择上下文容量更大的模型。");
        }

        int lastCut = cuts.indexOf(unanswered);
        long fixed = retention.count(current.subList(0, 1 + originals.messages().size()));
        long tailBudget = Math.min(retention.suffixBudget,
                Math.max(0, retention.target - fixed - retention.originalBudget));
        Outcome outcome = compact(run, ctx, cuts, lastCut, before, tailBudget);
        if (outcome.reload || !store.currentDecision(run.id())) {
            return List.of();
        }
        if (before <= budget.usableInputTokens()) {
            return current;
        }
        var fallback = fallback(system, originals, records, cuts, lastCut);
        if (!fallback.isEmpty()) {
            return fallback;
        }
        return pause(run, outcome.detail + "；完整用户要求、已有任务检查点与历史依据无法同时放入上下文。请结束暂停的任务，再选择上下文容量更大的模型。");
    }

    private enum Outcome {
        PUBLISHED(true, ""), STALE(true, ""), NOT_ADMITTED(true, ""),
        NO_PREFIX(false, "没有可压缩的完整历史前缀"), SUMMARY_LIMIT(false, "摘要请求超过容量"),
        NO_HEADROOM(false, "摘要未腾出足够空间"), DEFERRED(false, "此前压缩未成功，尚无足够的新材料"),
        INVALID(false, "摘要的结构或来源引用无效"), TRUNCATED(false, "摘要响应被截断"),
        FAILED(false, "摘要服务请求失败");

        final boolean reload;
        final String detail;

        Outcome(boolean reload, String detail) {
            this.reload = reload;
            this.detail = detail;
        }
    }

    private Outcome compact(Run run, Context ctx, List<Integer> cuts, int lastCut,
            long before, long tailBudget) {
        if (lastCut == 0) {
            return Outcome.NO_PREFIX;
        }
        var records = ctx.records();
        int chosen = ConversationRetention.first(1, lastCut, i ->
                retention.suffixCost(records.subList(cuts.get(i), records.size())) <= tailBudget);
        // 缩短摘要输入只会加长决策尾部。分别预检无工具摘要请求与含工具的决策请求。
        var request = ConversationCheckpoint.request(ctx, records.subList(0, cuts.get(chosen)));
        if (counter.countPromptTokens(request, List.of()) > budget.usableInputTokens()) {
            chosen = ConversationRetention.first(1, chosen, i -> counter.countPromptTokens(
                    ConversationCheckpoint.request(ctx, records.subList(0, cuts.get(i))), List.of())
                    > budget.usableInputTokens()) - 1;
            if (chosen == 0) {
                return Outcome.SUMMARY_LIMIT;
            }
            request = ConversationCheckpoint.request(ctx, records.subList(0, cuts.get(chosen)));
            if (counter.countPromptTokens(request, List.of()) > budget.usableInputTokens()) {
                return Outcome.SUMMARY_LIMIT;
            }
        }
        int cut = cuts.get(chosen);
        long through = records.get(cut - 1).seq();
        if (defer(run, ctx.version(), through, before)) {
            return Outcome.DEFERRED;
        }
        var originals = retention.originals(run.conversationId(), through);
        var suffix = records.subList(cut, records.size());
        long floor = retention.count(retention.view(system(run, "", through, originals, ctx.skillRefs()),
                originals.messages(), suffix));
        if (!enough(before, floor)) {
            return Outcome.NO_HEADROOM;
        }

        AgentProtocol.Reply reply;
        try {
            var admitted = ModelRequests.call(store, model, run.id(), request, List.of(), 0);
            if (admitted.isEmpty()) {
                return Outcome.NOT_ADMITTED;
            }
            reply = admitted.get();
        } catch (AgentModelFailure failure) {
            deferred.put(run.id(), new Deferred(ctx.version(), through, before));
            return failure.reason() == AgentModelFailure.Reason.RESPONSE_TRUNCATED ? Outcome.TRUNCATED : Outcome.FAILED;
        } catch (AgentException failure) {
            if (!"REQUEST_BYTES_LIMIT".equals(failure.code())) {
                throw failure;
            }
            deferred.put(run.id(), new Deferred(ctx.version(), through, before));
            return Outcome.SUMMARY_LIMIT;
        }

        if (!ConversationCheckpoint.usable(reply, store, run.conversationId(), ctx, records.subList(0, cut))) {
            deferred.put(run.id(), new Deferred(ctx.version(), through, before));
            return Outcome.INVALID;
        }
        String summary = reply.text().strip();
        long after = retention.count(retention.view(system(run, summary, through, originals, ctx.skillRefs()),
                originals.messages(), suffix));
        if (!enough(before, after)) {
            deferred.put(run.id(), new Deferred(ctx.version(), through, before));
            return Outcome.NO_HEADROOM;
        }
        if (!store.summarize(run.conversationId(), ctx.version(), through, summary)) {
            return Outcome.STALE;
        }
        if (after > retention.target) {
            deferred.put(run.id(), new Deferred(ctx.version() + 1, through, after));
        } else {
            forget(run.id());
        }
        return Outcome.PUBLISHED;
    }

    private boolean enough(long before, long after) {
        return after <= retention.target || (before > budget.usableInputTokens() && after <= budget.usableInputTokens()
                && before - after >= budget.triggerTokens() - retention.target);
    }

    private boolean defer(Run run, long version, long through, long before) {
        var last = deferred.get(run.id());
        if (last == null || last.version() != version) {
            return false;
        }
        boolean crossedHard = before > budget.usableInputTokens() && last.tokens() <= budget.usableInputTokens();
        long growth = before - last.tokens();
        return through <= last.through() || (!crossedHard && growth < budget.triggerTokens() - retention.target);
    }

    /** 临时视图不推进覆盖位置。没有成功摘要的用户原文全部保留，只有完整执行组可暂由原记录引用代替。 */
    private List<Message> fallback(Message system, Originals originals, List<Entry> records, List<Integer> cuts,
            int lastCut) {
        if (lastCut == 0) {
            return List.of();
        }
        int index = ConversationRetention.first(1, lastCut, i ->
                retention.count(fallbackView(system, originals, records, cuts.get(i))) <= budget.usableInputTokens());
        var view = fallbackView(system, originals, records, cuts.get(index));
        return retention.count(view) <= budget.usableInputTokens() ? view : List.of();
    }

    private List<Message> fallbackView(Message system, Originals originals, List<Entry> records, int cut) {
        var users = new ArrayList<>(originals.messages());
        var prefix = records.subList(0, cut);
        long first = 0;
        long last = 0;
        for (Entry entry : prefix) {
            if ("user".equals(entry.message().role())) {
                users.add(entry.message());
            } else {
                if (first == 0) {
                    first = entry.seq();
                }
                last = entry.seq();
            }
        }
        Message source = first == 0 ? system : Message.text("system", system.text()
                + "\n执行记录暂以历史引用代替（首条 [#" + first + "]，末条 [#" + last
                + "]）。先查看对应回执核实结果、缺口及当前状态，避免重复执行。");
        return retention.view(source, users, records.subList(cut, records.size()));
    }

    private List<Message> pause(Run run, String detail) {
        if (store.currentDecision(run.id())) {
            store.state(run.id(), RunState.PAUSED, detail);
        }
        return List.of();
    }
}
