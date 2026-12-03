package com.ayywl.delveforge.infrastructure.workbench;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/** Linux x86-64 / AArch64。openat2 在一次内核路径解析中禁止链接和跨挂载，statx 直接查询返回的 fd。 */
final class LinuxSkillInputFiles extends SkillInputFiles {
    private interface LibC extends Library {
        LibC API = Native.load("c", LibC.class);

        long syscall(long number, int directory, byte[] path, Pointer how, long size);

        int statx(int fd, String path, int flags, int mask, Pointer stat);

        long getdents64(int fd, Pointer entries, long size);

        long read(int fd, byte[] buffer, long length);

        int close(int fd);
    }

    private static final long SYS_OPENAT2 = 437;
    private static final long NO_XDEV = 1, NO_SYMLINKS = 4, BENEATH = 8;
    private static final long PATH_FLAGS = 0x200000 | 0x80000; // O_PATH | O_CLOEXEC
    private static final long READ_FLAGS = 0x80000 | 0x800 | 0x100; // O_CLOEXEC | O_NONBLOCK | O_NOCTTY
    private static final int STAT_FIELDS = 0x001 | 0x004 | 0x200; // STATX_TYPE | STATX_NLINK | STATX_SIZE
    private static final int DIR_NAME = 19; // linux_dirent64.d_name

    LinuxSkillInputFiles(Path root) {
        super(root);
    }

    @Override
    <T> T open(Path anchor, Path relative, boolean attributesOnly, Operation<T> operation) throws IOException {
        try (Descriptor root = descriptor(-100, anchor.toString(), PATH_FLAGS, NO_SYMLINKS, false)) {
            if (!root.inspect().directory()) {
                throw new IOException("工作台根必须是目录");
            }
            long flags = attributesOnly ? PATH_FLAGS : READ_FLAGS;
            return inspected(descriptor(root.fd, relative.toString(), flags, BENEATH | NO_SYMLINKS | NO_XDEV, true),
                    operation);
        }
    }

    private static Descriptor descriptor(int parent, String path, long flags, long resolve, boolean optional) throws IOException {
        try (var how = new Memory(24)) {
            how.clear();
            how.setLong(0, flags);
            how.setLong(16, resolve);
            long fd = LibC.API.syscall(SYS_OPENAT2, parent, Native.toByteArray(path, StandardCharsets.UTF_8),
                    how, how.size());
            if (fd < 0) {
                int error = Native.getLastError();
                if (optional && error == 2) { // ENOENT
                    throw new NoSuchFileException("宿主输入");
                }
                throw failure("openat2", error);
            }
            return new Descriptor(Math.toIntExact(fd));
        }
    }

    private static IOException failure(String operation, int error) {
        return new IOException(operation + " 失败（errno " + error + "）");
    }

    private record Descriptor(int fd) implements Handle {
        @Override
        public Info inspect() throws IOException {
            try (var stat = new Memory(256)) {
                // Linux UAPI struct statx 的固定布局。AT_EMPTY_PATH 将查询绑定到 fd。
                if (LibC.API.statx(fd, "", 0x1000, STAT_FIELDS, stat) < 0) {
                    throw failure("statx", Native.getLastError());
                }
                int type = Short.toUnsignedInt(stat.getShort(28)) & 0170000;
                long size = stat.getLong(40);
                if ((stat.getInt(0) & STAT_FIELDS) != STAT_FIELDS || size < 0
                        || (type != 0040000 && (type != 0100000 || stat.getInt(16) != 1))) {
                    throw new IOException("无法确认宿主输入类型或唯一文件链接");
                }
                return new Info(type == 0040000, size);
            }
        }

        @Override
        public int read(byte[] buffer, int length) throws IOException {
            long count = LibC.API.read(fd, buffer, length);
            if (count < 0) {
                throw failure("read", Native.getLastError());
            }
            return Math.toIntExact(count);
        }

        @Override
        public void names(Visitor visitor) throws IOException {
            try (var entries = new Memory(8192)) {
                long used;
                while ((used = LibC.API.getdents64(fd, entries, entries.size())) > 0) {
                    for (long offset = 0; offset < used;) {
                        if (used - offset <= DIR_NAME) {
                            throw new IOException("目录项不完整");
                        }
                        int length = Short.toUnsignedInt(entries.getShort(offset + 16));
                        if (length <= DIR_NAME || length > used - offset) {
                            throw new IOException("目录项长度无效");
                        }
                        byte[] name = entries.getByteArray(offset + DIR_NAME, length - DIR_NAME);
                        int end = 0;
                        while (end < name.length && name[end] != 0) {
                            end++;
                        }
                        if (end == name.length) {
                            throw new IOException("目录项名称无效");
                        }
                        visitor.visit(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(name, 0, end)).toString());
                        offset += length;
                    }
                }
                if (used < 0) {
                    throw failure("getdents64", Native.getLastError());
                }
            }
        }

        @Override
        public void close() throws IOException {
            if (LibC.API.close(fd) < 0) {
                throw failure("close", Native.getLastError());
            }
        }
    }
}
