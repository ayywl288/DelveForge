package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.workbench.RunCapabilities.Diagnostic;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** 宿主连接的发现和执行。执行端只接受冻结路由与已经通过事务准入的调用。 */
public interface RemoteTools {
    record Discovery(List<RemoteTool> tools, List<Diagnostic> diagnostics) {
        public Discovery {
            tools = List.copyOf(tools);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    /** 会话授权保存当前目录版本及用户同意过的同连接工具。 */
    record SessionScope(String server, String version, Set<RemoteTool> tools) {
        public SessionScope {
            tools = Set.copyOf(tools);
        }
    }

    record SessionPermit(String version, BooleanSupplier active) {}

    /** 仅用于宿主已确认工具请求未发送的情况。 */
    final class NotDispatched extends RuntimeException {
        public NotDispatched() {
            this("会话批准已过期、撤销或远端工具已变更，操作未发送");
        }

        public NotDispatched(String detail) {
            super(detail);
        }
    }

    List<RemoteTool> discover();

    default Discovery snapshot() {
        return new Discovery(discover(), List.of());
    }

    enum CatalogueIssue {
        TIMEOUT, UNAVAILABLE, CHANGED
    }

    record Catalogue(List<RemoteTool> tools, Map<String, CatalogueIssue> issues) {
        public Catalogue {
            tools = List.copyOf(tools);
            issues = Map.copyOf(issues);
        }
    }

    /** 只读取此 Run 在入队时获准的连接。重启或失效后按原发现边界重新核对。 */
    default Catalogue catalogue(Set<String> servers, boolean refresh) {
        return new Catalogue(discover().stream().filter(tool -> servers.contains(tool.server())).toList(), Map.of());
    }

    boolean valid(RemoteTool tool, JsonNode arguments);

    Map<String, Object> execute(RemoteTool tool, JsonNode arguments);

    /** 在准入事务外读取审批依据。所有可能产生外部写入的调用仍由 Agent 调度。 */
    default ExternalAction approval(RemoteTool tool, JsonNode arguments, RunCapabilities capabilities) {
        throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "连接不支持动作审批");
    }

    default Map<String, Object> executeApproved(RemoteTool tool, JsonNode arguments, ExternalAction approved) {
        throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "连接不支持已审批操作");
    }

    default SessionScope sessionScope(RemoteTool tool, RunCapabilities capabilities) {
        throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "连接不支持会话审批");
    }

    default boolean sessionScopeCurrent(String server, String version) {
        return false;
    }

    default Map<String, Object> executeSessionApproved(RemoteTool tool, JsonNode arguments, ExternalAction approved,
            SessionPermit permit) {
        throw new NotDispatched();
    }

    RemoteTools NONE = new RemoteTools() {
        public List<RunCapabilities.RemoteTool> discover() {
            return List.of();
        }

        public boolean valid(RunCapabilities.RemoteTool tool, JsonNode arguments) {
            return false;
        }

        public Map<String, Object> execute(RunCapabilities.RemoteTool tool, JsonNode arguments) {
            throw new IllegalStateException("远端工具未配置");
        }
    };
}
