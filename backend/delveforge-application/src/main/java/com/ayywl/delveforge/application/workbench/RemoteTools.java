package com.ayywl.delveforge.application.workbench;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/** 宿主连接的发现和执行。执行端只接受冻结路由与已经通过事务准入的调用。 */
public interface RemoteTools {
    List<RunCapabilities.RemoteTool> discover();
    boolean valid(RunCapabilities.RemoteTool tool, JsonNode arguments);
    Map<String, Object> execute(RunCapabilities.RemoteTool tool, JsonNode arguments);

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
