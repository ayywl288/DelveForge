package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.workbench.ProjectFiles.FolderPickerUnavailable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 在控制端的 Windows 桌面打开系统目录对话框，只有确认后才将路径返回给浏览器。 */
final class WindowsFolderPicker {
    private static final String DIALOG = """
            $ErrorActionPreference = 'Stop'
            if (-not [Environment]::UserInteractive) { exit 1 }
            Add-Type -AssemblyName System.Windows.Forms
            [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
            Add-Type -ReferencedAssemblies 'System.dll','System.Windows.Forms.dll','System.Drawing.dll' -TypeDefinition @'
            using System;
            using System.Runtime.InteropServices;
            using System.Windows.Forms;

            public static class DelveForgeFolderDialog {
                [ComImport, Guid("DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7")]
                private class FileOpenDialog {}

                // IFileDialog 的完整 vtable 前缀；保留未使用方法的槽位。
                [ComImport, Guid("42F85136-DB7E-439C-85F1-E4075D135FC8"),
                    InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
                private interface IFileDialog {
                    [PreserveSig] int Show(IntPtr parent);
                    void SetFileTypes(uint count, IntPtr types);
                    void SetFileTypeIndex(uint index);
                    void GetFileTypeIndex(out uint index);
                    void Advise(IntPtr events, out uint cookie);
                    void Unadvise(uint cookie);
                    void SetOptions(uint options);
                    void GetOptions(out uint options);
                    void SetDefaultFolder(IntPtr folder);
                    void SetFolder(IntPtr folder);
                    void GetFolder(out IntPtr folder);
                    void GetCurrentSelection(out IntPtr item);
                    void SetFileName([MarshalAs(UnmanagedType.LPWStr)] string name);
                    void GetFileName(out IntPtr name);
                    void SetTitle([MarshalAs(UnmanagedType.LPWStr)] string title);
                    void SetOkButtonLabel([MarshalAs(UnmanagedType.LPWStr)] string label);
                    void SetFileNameLabel([MarshalAs(UnmanagedType.LPWStr)] string label);
                    void GetResult(out IShellItem item);
                }

                [ComImport, Guid("43826D1E-E718-42EE-BC55-A1E261C37BFE"),
                    InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
                private interface IShellItem {
                    void BindToHandler(IntPtr context, ref Guid handler, ref Guid iid, out IntPtr result);
                    void GetParent(out IShellItem parent);
                    void GetDisplayName(uint type, out IntPtr name);
                }

                public static string Choose(string title) {
                    var dialog = (IFileDialog)new FileOpenDialog();
                    using (var owner = new Form()) {
                        owner.Text = title;
                        owner.StartPosition = FormStartPosition.CenterScreen;
                        owner.Width = 420;
                        owner.Height = 110;
                        owner.MinimizeBox = false;
                        owner.MaximizeBox = false;
                        owner.Controls.Add(new Label { Text = "正在等待 Windows 目录选择器…",
                            AutoSize = true, Left = 16, Top = 16 });
                        uint options;
                        dialog.GetOptions(out options);
                        dialog.SetOptions(options | 0x20 | 0x40 | 0x800); // PICKFOLDERS | FORCEFILESYSTEM | PATHMUSTEXIST
                        dialog.SetTitle(title);
                        owner.TopMost = true;
                        owner.Show();
                        owner.Activate();
                        owner.TopMost = false; // 父窗口保留任务栏入口，不全局置顶。
                        int result = dialog.Show(owner.Handle);
                        if (result == unchecked((int)0x800704C7)) return null;
                        Marshal.ThrowExceptionForHR(result);
                        IShellItem item;
                        dialog.GetResult(out item);
                        IntPtr path;
                        item.GetDisplayName(0x80058000, out path); // SIGDN_FILESYSPATH
                        try { return Marshal.PtrToStringUni(path); }
                        finally { Marshal.FreeCoTaskMem(path); }
                    }
                }
            }
            '@
            $path = [DelveForgeFolderDialog]::Choose('%s')
            if ($path) { [Console]::Write($path) }
            """;

    private WindowsFolderPicker() {}

    static Optional<String> choose(boolean destination) {
        try {
            String systemRoot = System.getenv("SystemRoot");
            if (systemRoot == null) {
                throw new IOException("需要可交互的 Windows 桌面");
            }
            Path powershell = Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
            String title = destination ? "DelveForge · 选择工作区" : "DelveForge · 选择要导入的项目文件夹";
            String script = Base64.getEncoder().encodeToString(DIALOG.formatted(title).getBytes(StandardCharsets.UTF_16LE));
            var builder = new ProcessBuilder(powershell.toString(), "-NoProfile", "-NonInteractive", "-STA",
                    "-WindowStyle", "Hidden", "-EncodedCommand", script)
                    .redirectError(ProcessBuilder.Redirect.DISCARD);
            McpConfiguration.removeCredentialsFrom(builder.environment());
            Process dialog = builder.start();
            try (var input = dialog.getInputStream()) {
                // 并行消费输出，确保对话框等待受超时约束。
                var output = new FutureTask<>(() -> input.readNBytes(128 * 1024));
                Thread.startVirtualThread(output);
                if (!dialog.waitFor(120, TimeUnit.SECONDS) || dialog.exitValue() != 0) {
                    throw new IOException("系统目录对话框未正常退出");
                }
                String path = new String(output.get(2, TimeUnit.SECONDS), StandardCharsets.UTF_8);
                return path.isEmpty() ? Optional.empty() : Optional.of(path);
            } catch (ExecutionException | TimeoutException failure) {
                throw new IOException("无法读取所选目录", failure);
            } finally {
                dialog.destroyForcibly();
            }
        } catch (IOException e) {
            throw new FolderPickerUnavailable(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FolderPickerUnavailable(e);
        }
    }
}
