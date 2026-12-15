package com.ayywl.delveforge.application.workbench;

import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;

/** 通过同一环境准备并执行四种工具。隔离、命令身份与进程组证据由适配器提供。 */
public interface ExecutionEnvironment {
    record Prepared(String container, String generation, String execId) {}

    record End(boolean ended, Integer exit, String detail) {}

    /** 预览代次跨普通重启保持，hostPort 是 Windows 已核对的回环发布端口。 */
    record PreviewTarget(String generation, int hostPort) {
        public PreviewTarget {
            if (generation == null || generation.isBlank() || hostPort < 1 || hostPort > 65535) {
                throw new IllegalArgumentException("预览环境登记无效");
            }
        }
    }

    final class TimedOut extends RuntimeException {
        public TimedOut() {
            super("前台命令超时");
        }
    }

    /** 申请维护锁前只读校验现有登记，避免把不支持的环境误记为维护中。 */
    default void checkMaintenanceRegistration(String project) {
    }

    default void maintain(String project, String action) {
        throw new UnsupportedOperationException("此环境不支持维护");
    }

    /** 已退出的维护进程及登记状态都能核实后，才可解除崩溃留下的维护占用。 */
    default boolean maintenanceEnded(String project) {
        return false;
    }

    Prepared prepare(Workbench.Run run, Workbench.Call call);

    /** 仅读取受信环境登记，缺失或无法核实时返回空；查看对话不得启动容器。 */
    default Optional<PreviewTarget> registeredPreviewTarget(String project) {
        return Optional.empty();
    }

    default PreviewTarget previewTarget(String project) {
        throw new UnsupportedOperationException("此环境不支持预览");
    }

    /** 新登记可在探测前更换失效入口，已提交的预览核对必须仍走原目标。 */
    default PreviewTarget newPreviewTarget(String project) {
        return previewTarget(project);
    }

    /** 只有在原代次的网关无法继续提供路由、且旧快照无法复活时才能证明退役。 */
    default boolean previewRetired(String project, PreviewTarget previous) {
        return false;
    }

    /** 仅探测当前代次的本项目 HTTP 服务，不跟随重定向。 */
    default void probePreview(String project, PreviewTarget target, int port) {
        throw new UnsupportedOperationException("此环境不支持预览");
    }

    /** 成功返回表示网关已接受完整快照；重投相同快照必须保留原有连接。 */
    default void applyPreview(String project, PreviewTarget target, Map<String, Integer> routes) {
        throw new UnsupportedOperationException("此环境不支持预览");
    }

    void execute(Workbench.Call prepared, BiConsumer<String, byte[]> capture);

    End reconcile(Workbench.Call call, boolean stop);
}
