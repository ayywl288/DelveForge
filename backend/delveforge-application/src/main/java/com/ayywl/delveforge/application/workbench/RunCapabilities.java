package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol.Message;
import com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec;
import com.ayywl.delveforge.application.agent.AgentTokenCounter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** 入队时冻结的宿主资料与有效工具。只持有容器路径和公开定义，凭据不属于快照。 */
public record RunCapabilities(String instructions, List<Skill> catalog, List<RemoteTool> remoteTools,
        List<ToolSpec> tools, List<Diagnostic> diagnostics, Map<String, String> mcpCatalogues) {
    public static final RunCapabilities LEGACY = new RunCapabilities("", List.of(), List.of());

    public record Skill(String id, String name, String scope, String description, String path) {
        public Selected selected() {
            return new Selected(id, name, scope);
        }
    }

    public record Selected(String id, String name, String scope) {}

    public record Diagnostic(String id, String detail) {}

    public record SkillCatalog(List<Skill> skills, List<Diagnostic> diagnostics) {
        public SkillCatalog {
            skills = List.copyOf(skills);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    public enum ExecutionPolicy {
        ALLOW, ASK, REQUIRE_APPROVAL, DENY;

        public boolean requiresApproval() {
            return this == ASK || this == REQUIRE_APPROVAL;
        }
    }

    public record RemoteTool(String server, String name, ToolSpec definition, String revision, ExecutionPolicy policy) {
        public RemoteTool(String server, String name, ToolSpec definition) {
            this(server, name, definition, null, ExecutionPolicy.ALLOW);
        }

        public RemoteTool {
            // V11 的固定 GitHub 路由没有配置版本和策略字段。
            policy = policy == null ? ExecutionPolicy.ALLOW : policy;
        }
    }

    public record Selection(List<Selected> selected, String material) {
        public static final Selection EMPTY = new Selection(List.of(), "");
    }

    public RunCapabilities {
        mcpCatalogues = mcpCatalogues == null ? Map.of() : Map.copyOf(mcpCatalogues);
        catalog = List.copyOf(catalog);
        remoteTools = List.copyOf(remoteTools);
        tools = List.copyOf(tools);
        diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
    }

    public RunCapabilities(String instructions, List<Skill> catalog, List<RemoteTool> remoteTools) {
        this(instructions, catalog, remoteTools, effectiveTools(remoteTools), List.of(), Map.of());
    }

    public static RunCapabilities freeze(String instructions, SkillCatalog skills, RemoteTools.Discovery remote) {
        var diagnostics = new ArrayList<>(remote.diagnostics());
        diagnostics.addAll(skills.diagnostics());
        var definitions = new ArrayList<>(effectiveTools(remote.tools()));
        if (!skills.skills().isEmpty() || skills.diagnostics().stream().anyMatch(d -> d.id().startsWith("scan:"))) {
            definitions.add(SkillSearch.TOOL);
        }
        return new RunCapabilities(instructions, skills.skills(), remote.tools(), definitions,
                diagnostics, Map.of());
    }

    public boolean searchable() {
        return tools.stream().anyMatch(tool -> McpToolSelection.NAME.equals(tool.name()));
    }

    public boolean fixedMcp() {
        return tools.stream().anyMatch(tool -> McpToolSelection.CALL_NAME.equals(tool.name()));
    }

    public RunCapabilities withRoutes(List<RemoteTool> routes) {
        if (fixedMcp()) {
            return new RunCapabilities(instructions, catalog, routes, tools, diagnostics, mcpCatalogues);
        }
        var definitions = new ArrayList<>(effectiveTools(routes));
        if (tools.contains(SkillSearch.TOOL)) {
            definitions.add(SkillSearch.TOOL);
        }
        if (searchable()) {
            definitions.add(McpToolSelection.SEARCH);
        }
        return new RunCapabilities(instructions, catalog, routes, definitions, diagnostics, mcpCatalogues);
    }

    private static List<ToolSpec> effectiveTools(List<RemoteTool> remoteTools) {
        var result = new ArrayList<>(ConversationContext.TOOLS);
        remoteTools.forEach(tool -> result.add(tool.definition()));
        return List.copyOf(result);
    }

    /** 只缩减自动发现提示。用户选择、回读路径和投递证据始终使用完整的冻结目录。 */
    public String catalogText(AgentTokenCounter counter, long inputBudget) {
        if (catalog.isEmpty()) {
            return "";
        }
        long limit = Math.min(inputBudget / 50, 4000);
        StringBuilder names = new StringBuilder("\n可用 Skills 名称。用 SearchSkills 查完整说明与路径，再按需 Read。\n");
        StringBuilder full = new StringBuilder("\n可用 Skills（按需 Read 相应 SKILL.md，关联文件以其目录为准）：\n");
        for (Skill skill : catalog) {
            names.append(skill.name()).append('\n');
            full.append(skill.id()).append(" | ").append(skill.description()).append(" | ").append(skill.path()).append('\n');
        }
        if (materialTokens(counter, full.toString()) <= limit) {
            return full.toString();
        }
        if (materialTokens(counter, names.toString()) <= limit) {
            return names.toString();
        }
        String hint = "\nSkills 目录较大，按任务需要用 SearchSkills 检索，不必遍历全部页。\n";
        return materialTokens(counter, hint) <= limit ? hint : "";
    }

    public String diagnosticText() {
        if (diagnostics.isEmpty()) {
            return "";
        }
        var text = new StringBuilder("\n能力不可用记录。若用户明确要求其中的能力，请如实说明受阻部分，"
                + "不要自行替换能力或声称已完成。\n");
        for (Diagnostic diagnostic : diagnostics) {
            text.append(diagnostic.id()).append(" | ").append(diagnostic.detail()).append('\n');
        }
        return text.toString();
    }

    public static long materialTokens(AgentTokenCounter counter, String text) {
        return counter.countPromptTokens(List.of(Message.text("user", text)), List.of())
                - counter.countPromptTokens(List.of(Message.text("user", "")), List.of());
    }

    public static List<String> normalize(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        var unique = new TreeSet<String>();
        for (String id : ids) {
            if (id == null || id.isBlank() || id.length() > 160) {
                throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "Skill 标识无效");
            }
            unique.add(id);
            if (unique.size() > 512) {
                throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "每条消息最多选择 512 个 Skills");
            }
        }
        return List.copyOf(unique);
    }
}
