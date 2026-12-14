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
        return new RunCapabilities(instructions, skills.skills(), remote.tools(), effectiveTools(remote.tools()),
                diagnostics, Map.of());
    }

    public boolean searchable() {
        return tools.contains(McpToolSelection.SEARCH);
    }

    public RunCapabilities withRoutes(List<RemoteTool> routes) {
        var definitions = new ArrayList<>(effectiveTools(routes));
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
        String full = catalogText(catalog.size(), false);
        if (materialTokens(counter, full) <= limit) {
            return full;
        }
        int low = 0;
        int high = catalog.size();
        String best = "";
        while (low <= high) {
            int count = (low + high) >>> 1;
            String candidate = catalogText(count, true);
            if (materialTokens(counter, candidate) <= limit) {
                best = candidate;
                low = count + 1;
            } else {
                high = count - 1;
            }
        }
        return best;
    }

    private String catalogText(int count, boolean compact) {
        if (catalog.isEmpty()) {
            return "";
        }
        var text = new StringBuilder("\n可用 Skills（按需 Read 相应 SKILL.md，将引用和脚本的相对路径拼到该文件所在目录）：\n");
        if (compact) {
            text.append("目录已精简，显式选择以消息中的资料为准。\n");
        }
        for (Skill skill : catalog.subList(0, count)) {
            String description = skill.description();
            if (compact && description.codePointCount(0, description.length()) > 80) {
                description = description.substring(0, description.offsetByCodePoints(0, 80)) + "…";
            }
            text.append(skill.id()).append(" | ").append(description)
                    .append(" | ").append(skill.path()).append('\n');
        }
        return text.toString();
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
                throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "选择数量超过两个 Skills 根目录的容量");
            }
        }
        return List.copyOf(unique);
    }
}
