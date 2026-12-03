package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.agent.AgentProtocol.Message;
import com.ayywl.delveforge.application.agent.AgentProtocol.ToolSpec;
import com.ayywl.delveforge.application.agent.AgentTokenCounter;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/** 入队时冻结的宿主资料与有效工具。只持有容器路径和公开定义，凭据不属于快照。 */
public record RunCapabilities(String instructions, List<Skill> catalog, List<RemoteTool> remoteTools,
        List<ToolSpec> tools) {
    public static final RunCapabilities LEGACY = new RunCapabilities("", List.of(), List.of());

    public record Skill(String id, String name, String scope, String description, String path) {
        public Selected selected() {
            return new Selected(id, name, scope);
        }
    }

    public record Selected(String id, String name, String scope) {}

    public record RemoteTool(String server, String name, ToolSpec definition) {}

    public record Selection(List<Selected> selected, String material) {
        public static final Selection EMPTY = new Selection(List.of(), "");
    }

    public RunCapabilities {
        catalog = List.copyOf(catalog);
        remoteTools = List.copyOf(remoteTools);
        tools = List.copyOf(tools);
    }

    public RunCapabilities(String instructions, List<Skill> catalog, List<RemoteTool> remoteTools) {
        this(instructions, catalog, remoteTools, effectiveTools(remoteTools));
    }

    private static List<ToolSpec> effectiveTools(List<RemoteTool> remoteTools) {
        var result = new ArrayList<>(ConversationContext.TOOLS);
        remoteTools.forEach(tool -> result.add(tool.definition()));
        return List.copyOf(result);
    }

    public String catalogText() {
        if (catalog.isEmpty()) {
            return "";
        }
        var text = new StringBuilder("\n可用 Skills（按需 Read 相应 SKILL.md，将引用和脚本的相对路径拼到该文件所在目录）：\n");
        for (Skill skill : catalog) {
            text.append(skill.id()).append(" | ").append(skill.description())
                    .append(" | ").append(skill.path()).append('\n');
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
