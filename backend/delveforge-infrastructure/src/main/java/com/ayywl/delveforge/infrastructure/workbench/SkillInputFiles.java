package com.ayywl.delveforge.infrastructure.workbench;

import com.sun.jna.Platform;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;

/** 只读的宿主输入边界。平台实现从可信工作台根打开对象，调用方只能使用核验过的同一个句柄。 */
abstract class SkillInputFiles {
    record Info(boolean directory, long size) {}

    interface Handle extends AutoCloseable {
        Info inspect() throws IOException;

        int read(byte[] buffer, int length) throws IOException;

        void names(Visitor visitor) throws IOException;

        @Override
        void close() throws IOException;
    }

    interface Visitor {
        void visit(String name) throws IOException;
    }

    interface Operation<T> {
        T apply(Handle handle, Info info) throws IOException;
    }

    private final Path root;

    SkillInputFiles(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    static SkillInputFiles forRoot(Path root) {
        if (Platform.isWindows()) {
            return new WindowsSkillInputFiles(root);
        }
        if (Platform.isLinux() && (Platform.ARCH.equals("x86-64") || Platform.ARCH.equals("aarch64"))) {
            return new LinuxSkillInputFiles(root);
        }
        return new SkillInputFiles(root) {
            @Override
            <T> T open(Path anchor, Path relative, boolean attributesOnly, Operation<T> operation) throws IOException {
                throw new IOException("此平台无法核验宿主输入的归属");
            }
        };
    }

    abstract <T> T open(Path anchor, Path relative, boolean attributesOnly, Operation<T> operation) throws IOException;

    static boolean validName(String name) {
        return name != null && !name.isEmpty() && !name.equals(".") && !name.equals("..") && name.indexOf('/') < 0
                && name.indexOf('\\') < 0 && name.indexOf(':') < 0 && name.indexOf('\0') < 0;
    }

    private static void checkName(String name) throws IOException {
        if (!validName(name)) {
            throw new IOException("宿主输入名称无效");
        }
    }

    private <T> T access(Path path, boolean attributesOnly, Operation<T> operation) throws IOException {
        if (!path.isAbsolute() || !path.startsWith(root) || !path.equals(path.normalize()) || path.equals(root)) {
            throw new IOException("宿主输入位置无效");
        }
        Path relative = root.relativize(path);
        for (Path part : relative) {
            checkName(part.toString());
        }
        try {
            return open(root, relative, attributesOnly, operation);
        } catch (LinkageError unavailable) {
            throw new IOException("本机缺少安全读取宿主输入的接口", unavailable);
        }
    }

    static <T> T inspected(Handle handle, Operation<T> operation) throws IOException {
        try (handle) {
            return operation.apply(handle, handle.inspect());
        }
    }

    boolean directory(Path path) throws IOException {
        return access(path, true, (handle, info) -> info.directory());
    }

    void names(Path path, Visitor visitor) throws IOException {
        access(path, false, (handle, info) -> {
            if (!info.directory()) {
                throw new IOException("宿主输入目录类型无效");
            }
            handle.names(name -> {
                if (!name.equals(".") && !name.equals("..")) {
                    checkName(name);
                    visitor.visit(name);
                }
            });
            return null;
        });
    }

    /** 包含上限之后的一个字节，供调用方判断截断。文件增长时仍受同一个上限约束。 */
    byte[] read(Path path, int limit) throws IOException {
        return access(path, false, (handle, info) -> {
            if (info.directory()) {
                throw new IOException("宿主输入必须是普通文件");
            }
            int maximum = Math.addExact(limit, 1);
            byte[] chunk = new byte[Math.min(maximum, 8192)];
            var bytes = new ByteArrayOutputStream((int) Math.min(info.size(), chunk.length));
            while (bytes.size() < maximum) {
                int requested = Math.min(chunk.length, maximum - bytes.size());
                int count = handle.read(chunk, requested);
                if (count < 0 || count > requested) {
                    throw new IOException("宿主输入返回的读取长度无效");
                }
                if (count == 0) {
                    break;
                }
                bytes.write(chunk, 0, count);
            }
            return bytes.toByteArray();
        });
    }
}
