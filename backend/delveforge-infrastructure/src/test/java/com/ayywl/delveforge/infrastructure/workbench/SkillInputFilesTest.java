package com.ayywl.delveforge.infrastructure.workbench;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.platform.win32.NTSecApi.LSA_UNICODE_STRING;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class SkillInputFilesTest {
    @TempDir Path root;

    private SkillInputFiles withHandle(SkillInputFiles.Handle handle) {
        return new SkillInputFiles(root) {
            @Override
            <T> T open(Path anchor, Path relative, boolean attributesOnly, Operation<T> operation) throws IOException {
                return inspected(handle, operation);
            }
        };
    }

    @Test
    void checksAndReadsOneHandleAndCapsGrowthAtOneByteBeyondBudget() throws IOException {
        var handle = mock(SkillInputFiles.Handle.class);
        when(handle.inspect()).thenReturn(new SkillInputFiles.Info(false, 1));
        when(handle.read(any(), anyInt())).thenAnswer(call -> {
            byte[] buffer = call.getArgument(0);
            byte[] sample = "普通资料".getBytes(StandardCharsets.UTF_8);
            int length = call.getArgument(1);
            System.arraycopy(sample, 0, buffer, 0, length);
            return length;
        });
        assertArrayEquals("普".getBytes(StandardCharsets.UTF_8), withHandle(handle).read(root.resolve("AGENTS.md"), 2));
        var order = inOrder(handle);
        order.verify(handle).inspect();
        order.verify(handle).read(any(), eq(3));
        order.verify(handle).close();
        verifyNoMoreInteractions(handle);
    }

    @Test
    void anUnverifiedHandleIsClosedBeforeAnyReadOrEnumeration() throws IOException {
        for (boolean enumerate : List.of(false, true)) {
            var handle = mock(SkillInputFiles.Handle.class);
            when(handle.inspect()).thenThrow(new IOException("本机无法确认属性"));
            var files = withHandle(handle);
            var names = new ArrayList<String>();
            if (enumerate) {
                assertThrows(IOException.class, () -> files.names(root.resolve("skills"), names::add));
            } else {
                assertThrows(IOException.class, () -> files.read(root.resolve("AGENTS.md"), 100));
            }
            assertEquals(List.of(), names);
            verify(handle).inspect();
            verify(handle).close();
            verifyNoMoreInteractions(handle);
        }
    }

    @Test
    void ordinaryLocalDirectorySpansPagesAndFileReadsRespectTheByteBoundary() throws IOException {
        var files = SkillInputFiles.forRoot(root);
        Path base = Files.createDirectories(root.resolve("user/skills"));
        Set<String> expected = new HashSet<>();
        for (int i = 0; i < 90; i++) {
            String name = "目录-" + i + "-" + "a".repeat(70);
            expected.add(name);
            Files.createDirectory(base.resolve(name));
        }
        var names = new ArrayList<String>();
        files.names(base, names::add);
        assertEquals(expected, new HashSet<>(names));
        assertEquals(expected.size(), names.size());
        Path file = Files.writeString(base.resolve("说明.txt"), "普通资料");
        assertArrayEquals("普".getBytes(StandardCharsets.UTF_8), files.read(file, 2));
        assertArrayEquals(Files.readAllBytes(file), files.read(file, 100));
        assertThrows(IOException.class, () -> files.read(base, 100));
        assertThrows(NoSuchFileException.class, () -> files.read(base.resolve("missing.txt"), 100));
    }

    @Test
    void windowsRelativeOpenMarshalsTheParentAndCountedNameAtNativePointerWidth() {
        int width = Native.POINTER_SIZE;
        try (var parent = new Memory(1); var name = new Memory(6)) {
            byte[] utf16 = "手册".getBytes(StandardCharsets.UTF_16LE);
            name.write(0, utf16, 0, utf16.length);
            var unicode = new LSA_UNICODE_STRING.ByReference();
            unicode.Buffer = name;
            unicode.Length = (short) utf16.length;
            unicode.MaximumLength = (short) name.size();
            var attributes = new WindowsSkillInputFiles.ObjectAttributes();
            attributes.length = attributes.size();
            attributes.root = new HANDLE(parent);
            attributes.name = unicode;
            attributes.write();
            assertEquals(6 * width, attributes.size());
            var nativeAttributes = attributes.getPointer();
            assertEquals(parent, nativeAttributes.getPointer(width));
            var nativeName = nativeAttributes.getPointer(2L * width);
            assertEquals(utf16.length, nativeName.getShort(0));
            assertEquals(name, nativeName.getPointer(width));
        }
    }

    @Test
    void windowsDirectoryPageUsesByteLengthsAndOffsetsForOrdinaryUnicodeNames() throws IOException {
        var names = new ArrayList<String>();
        try (var page = new Memory(192)) {
            page.clear();
            page.setInt(0, 96);
            for (int i = 0; i < 2; i++) {
                byte[] name = List.of("手册", "第二册").get(i).getBytes(StandardCharsets.UTF_16LE);
                page.setInt(96L * i + 60, name.length);
                page.write(96L * i + 68, name, 0, name.length);
            }
            WindowsSkillInputFiles.visitDirectoryPage(page, names::add);
        }
        assertEquals(List.of("手册", "第二册"), names);
    }
}
