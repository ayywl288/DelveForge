package com.ayywl.delveforge.application.agent;

import com.ayywl.delveforge.application.workbench.Workbench.Entry;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

public interface AgentModelPort {
    /** 当前适配器实际使用的公开配置；服务端部署的权重不在本地可验证范围。 */
    record Identity(String adapter, String endpoint, String requestedModel, String thinking) {}

    default Identity identity() {
        return new Identity("未提供", "未提供", "未提供", "未提供");
    }

    /** 输入已按原始调用及其回执配对。返回包含前缀的请求视图，保持原始记录只读。 */
    default List<AgentProtocol.Message> projectHistory(List<AgentProtocol.Message> prefix, List<Entry> entries) {
        var messages = new ArrayList<>(prefix);
        entries.forEach(entry -> messages.add(entry.message()));
        return List.copyOf(messages);
    }

    default List<AgentProtocol.Message> projectHistory(List<AgentProtocol.Message> prefix, List<Entry> entries,
            List<AgentProtocol.ToolSpec> tools) {
        return projectHistory(prefix, entries);
    }

    AgentProtocol.Reply call(List<AgentProtocol.Message> history, List<AgentProtocol.ToolSpec> tools);

    /** 在每次实际发送前取得额度，包括首次发送和重试。 */
    default AgentProtocol.Reply call(List<AgentProtocol.Message> history, List<AgentProtocol.ToolSpec> tools,
            BooleanSupplier admitRequest) {
        if (!admitRequest.getAsBoolean()) {
            throw new AgentException("REQUEST_NOT_ADMITTED", "模型请求未获准入");
        }
        return call(history, tools);
    }

    default List<java.util.Map<String, Object>> drainDiagnostics() {
        return List.of();
    }
}
