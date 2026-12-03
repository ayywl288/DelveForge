package com.ayywl.delveforge.infrastructure.workbench;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.NTSecApi.LSA_UNICODE_STRING;
import com.sun.jna.platform.win32.NtDll;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef.DWORD;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.platform.win32.WinNT.HANDLEByReference;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/** Windows 本地卷。逐级在已固定目录句柄下打开单个名称，直到读取或枚举结束才释放祖先。 */
final class WindowsSkillInputFiles extends SkillInputFiles {
    private interface UnicodeKernel extends Kernel32 {
        UnicodeKernel API = Native.load("kernel32", UnicodeKernel.class, W32APIOptions.UNICODE_OPTIONS);
    }

    private interface NtFiles extends StdCallLibrary {
        NtFiles API = Native.load("ntdll", NtFiles.class);

        int NtCreateFile(HANDLEByReference result, int access, ObjectAttributes attributes, Pointer status,
                Pointer allocation, int fileAttributes, int sharing, int disposition, int options,
                Pointer extendedAttributes, int extendedLength);
    }

    @Structure.FieldOrder({"length", "root", "name", "attributes", "security", "quality"})
    public static class ObjectAttributes extends Structure {
        public int length;
        public HANDLE root;
        public LSA_UNICODE_STRING.ByReference name;
        public int attributes;
        public Pointer security;
        public Pointer quality;
    }

    // FILE_READ_DATA / FILE_LIST_DIRECTORY、FILE_READ_ATTRIBUTES、SYNCHRONIZE。
    private static final int ATTRIBUTES = 0x80 | 0x100000;
    private static final int READ = ATTRIBUTES | 0x1, TRAVERSE = ATTRIBUTES | 0x20;
    private static final int OBJ_CASE_INSENSITIVE = 0x40, OBJ_DONT_REPARSE = 0x1000;
    private static final int FILE_OPEN = 1, FILE_SYNCHRONOUS_IO_NONALERT = 0x20;
    private static final int FILE_OPEN_REPARSE_POINT = 0x200000;
    private static final int DIR_NAME = 68; // FILE_FULL_DIR_INFO.FileName

    WindowsSkillInputFiles(Path root) {
        super(root);
    }

    @Override
    <T> T open(Path anchor, Path relative, boolean attributesOnly, Operation<T> operation) throws IOException {
        int drive = UnicodeKernel.API.GetDriveType(anchor.getRoot().toString());
        if (drive != WinBase.DRIVE_FIXED && drive != WinBase.DRIVE_REMOVABLE && drive != WinBase.DRIVE_RAMDISK) {
            throw new IOException("宿主输入需要可核验的本地卷");
        }
        HANDLE root = UnicodeKernel.API.CreateFile("\\\\?\\" + anchor, TRAVERSE, WinNT.FILE_SHARE_READ, null,
                WinNT.OPEN_EXISTING, WinNT.FILE_FLAG_BACKUP_SEMANTICS | WinNT.FILE_FLAG_OPEN_REPARSE_POINT, null);
        if (WinBase.INVALID_HANDLE_VALUE.equals(root)) {
            throw failure("CreateFile", Native.getLastError());
        }
        try (var directory = new FileHandle(root)) {
            return descend(directory, relative, 0, attributesOnly ? ATTRIBUTES : READ, operation);
        }
    }

    private static <T> T descend(FileHandle directory, Path path, int index, int leafAccess, Operation<T> operation)
            throws IOException {
        if (!directory.inspect().directory()) {
            throw new IOException("宿主输入祖先必须是普通目录");
        }
        boolean last = index + 1 == path.getNameCount();
        FileHandle child = child(directory.value, path.getName(index).toString(), last ? leafAccess : TRAVERSE);
        if (last) {
            return inspected(child, operation);
        }
        try (child) {
            return descend(child, path, index + 1, leafAccess, operation);
        }
    }

    private static FileHandle child(HANDLE parent, String name, int access) throws IOException {
        int length = name.length() * 2;
        if (length > 65532) {
            throw new IOException("宿主输入名称过长");
        }
        try (var text = new Memory(length + 2L); var status = new Memory(2L * Native.POINTER_SIZE)) {
            text.setWideString(0, name);
            var unicode = new LSA_UNICODE_STRING.ByReference();
            unicode.Length = (short) length;
            unicode.MaximumLength = (short) (length + 2);
            unicode.Buffer = text;
            unicode.write();
            var attributes = new ObjectAttributes();
            attributes.length = attributes.size();
            attributes.root = parent;
            attributes.name = unicode;
            attributes.attributes = OBJ_CASE_INSENSITIVE | OBJ_DONT_REPARSE;
            var result = new HANDLEByReference();
            int code = NtFiles.API.NtCreateFile(result, access, attributes, status, null, 0, WinNT.FILE_SHARE_READ,
                    FILE_OPEN, FILE_SYNCHRONOUS_IO_NONALERT | FILE_OPEN_REPARSE_POINT, null, 0);
            if (code != 0) {
                if (code == 0xc0000034 || code == 0xc000003a) { // STATUS_OBJECT_{NAME,PATH}_NOT_FOUND
                    throw new NoSuchFileException("宿主输入");
                }
                throw failure("NtCreateFile", NtDll.INSTANCE.RtlNtStatusToDosError(code));
            }
            return new FileHandle(result.getValue());
        }
    }

    private static IOException failure(String operation, int error) {
        return new IOException(operation + " 失败（Windows " + error + "）");
    }

    private record FileHandle(HANDLE value) implements Handle {
        @Override
        public Info inspect() throws IOException {
            if (Kernel32.INSTANCE.GetFileType(value) != WinNT.FILE_TYPE_DISK) {
                throw new IOException("宿主输入必须是磁盘文件或目录");
            }
            try (var tag = new Memory(8); var standard = new Memory(24)) {
                query(9, tag);      // FILE_ATTRIBUTE_TAG_INFO
                query(1, standard); // FILE_STANDARD_INFO，尾部两个 BOOLEAN 各占一个字节
                int attributes = tag.getInt(0);
                boolean directory = (attributes & WinNT.FILE_ATTRIBUTE_DIRECTORY) != 0;
                long size = standard.getLong(8);
                if ((attributes & (WinNT.FILE_ATTRIBUTE_REPARSE_POINT | WinNT.FILE_ATTRIBUTE_DEVICE)) != 0
                        || standard.getByte(20) != 0 || directory != (standard.getByte(21) != 0) || size < 0
                        || (!directory && standard.getInt(16) != 1)) {
                    throw new IOException("无法确认宿主输入类型或唯一文件链接");
                }
                return new Info(directory, size);
            }
        }

        private void query(int kind, Memory result) throws IOException {
            if (!Kernel32.INSTANCE.GetFileInformationByHandleEx(value, kind, result, new DWORD(result.size()))) {
                throw failure("GetFileInformationByHandleEx", Native.getLastError());
            }
        }

        @Override
        public int read(byte[] buffer, int length) throws IOException {
            var count = new IntByReference();
            if (!Kernel32.INSTANCE.ReadFile(value, buffer, length, count, null)) {
                int error = Native.getLastError();
                if (error == 38) { // ERROR_HANDLE_EOF
                    return 0;
                }
                throw failure("ReadFile", error);
            }
            return count.getValue();
        }

        @Override
        public void names(Visitor visitor) throws IOException {
            try (var entries = new Memory(8192)) {
                int kind = 15; // FileFullDirectoryRestartInfo；后续调用继续同一句柄的游标
                while (Kernel32.INSTANCE.GetFileInformationByHandleEx(value, kind, entries, new DWORD(entries.size()))) {
                    kind = 14; // FileFullDirectoryInfo
                    visitDirectoryPage(entries, visitor);
                }
                int error = Native.getLastError();
                if (error != 18) { // ERROR_NO_MORE_FILES
                    throw failure("GetFileInformationByHandleEx(directory)", error);
                }
            }
        }

        @Override
        public void close() throws IOException {
            if (!Kernel32.INSTANCE.CloseHandle(value)) {
                throw failure("CloseHandle", Native.getLastError());
            }
        }
    }

    static void visitDirectoryPage(Memory entries, Visitor visitor) throws IOException {
        for (long offset = 0; entries.size() - offset >= DIR_NAME;) {
            long next = Integer.toUnsignedLong(entries.getInt(offset));
            long length = Integer.toUnsignedLong(entries.getInt(offset + 60));
            long available = entries.size() - offset;
            if ((length & 1) != 0 || length == 0 || length > available - DIR_NAME
                    || (next != 0 && ((next & 7) != 0 || next < DIR_NAME + length || next > available - DIR_NAME))) {
                throw new IOException("目录项长度无效");
            }
            visitor.visit(StandardCharsets.UTF_16LE.newDecoder()
                    .decode(entries.getByteBuffer(offset + DIR_NAME, length)).toString());
            if (next == 0) {
                return;
            }
            offset += next;
        }
        throw new IOException("目录项不完整");
    }
}
