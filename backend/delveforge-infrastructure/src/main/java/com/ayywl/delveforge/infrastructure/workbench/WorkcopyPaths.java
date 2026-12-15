package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchRejection;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** 工作副本只按控制端登记的位置打开。恢复时不创建目录，也不在其他位置查找同名项目。 */
final class WorkcopyPaths {
    private WorkcopyPaths() {}

    static Path registered(Path root, String project, String location) {
        try {
            if (!UUID.fromString(project).toString().equals(project) || location == null) {
                throw new IOException();
            }
            Path path = Path.of(location);
            Path legacy = root.resolve("projects").resolve(project);
            if (!path.equals(legacy) && (path.startsWith(root) || root.startsWith(path))) {
                throw new IOException();
            }
            return checked(path);
        } catch (IOException | IllegalArgumentException invalid) {
            throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID,
                    "工作副本不可用。请接回磁盘、恢复登记目录并检查权限和目录链接，然后重试。");
        }
    }

    static Path checked(Path path) throws IOException {
        if (!path.isAbsolute() || path.getParent() == null || !path.equals(path.normalize())
                || path.toString().startsWith("\\\\") || path.toString().contains(",")) {
            throw new IOException("请选择本机绝对路径，避免逗号和网络位置");
        }
        for (Path entry = path; entry.getParent() != null; entry = entry.getParent()) {
            ProjectWorkcopies.rejectLink(entry);
        }
        if (!Files.isDirectory(path) || !path.toRealPath().equals(path)) {
            throw new IOException("目录不可用，请检查路径和权限");
        }
        return path;
    }
}
