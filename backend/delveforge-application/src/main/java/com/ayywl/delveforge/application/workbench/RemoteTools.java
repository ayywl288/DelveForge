package com.ayywl.delveforge.application.workbench;

import com.ayywl.delveforge.application.workbench.RunCapabilities.Diagnostic;
import com.ayywl.delveforge.application.workbench.RunCapabilities.RemoteTool;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/** 宿主连接的发现和执行。执行端只接受冻结路由与已经通过事务准入的调用。 */
public interface RemoteTools {
    record Discovery(List<RemoteTool> tools, List<Diagnostic> diagnostics) {
        public Discovery {
            tools = List.copyOf(tools);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    List<RemoteTool> discover();

    default Discovery snapshot() {
        return new Discovery(discover(), List.of());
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
