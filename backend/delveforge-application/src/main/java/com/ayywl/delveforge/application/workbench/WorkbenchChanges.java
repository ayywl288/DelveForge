package com.ayywl.delveforge.application.workbench;

import java.util.Set;

/** 可公开展示的事实已改变。通知只携带变更范围，持久化端不依赖浏览器连接。 */
@FunctionalInterface
public interface WorkbenchChanges {
    enum Part {
        RECORDS, INPUTS, RUN, TOOLS, MODEL, FOREGROUNDS, PREVIEWS, ENVIRONMENT,
        INVENTORY, CATALOG, PROJECTS, CONVERSATIONS
    }

    record Change(Part part, String scope, String id) {}

    WorkbenchChanges NONE = (part, scope, id) -> {};

    /** 会话或项目范围使用稳定 ID；全局摘要的 scope 为空。RUN 附带要刷新的 Run ID。 */
    void changed(Part part, String scope, String id);

    default void committed(Set<Change> changes) {
        changes.forEach(change -> changed(change.part(), change.scope(), change.id()));
    }

    default void changed(Part part, String scope) {
        changed(part, scope, null);
    }
}
