package com.ayywl.delveforge.infrastructure.workbench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/** 向桌面请求打开目录，并只尝试激活确实显示该目录的资源管理器窗口。 */
final class WindowsExplorer {
    private static final String OPEN_FOLDER = """
            $ErrorActionPreference = 'Stop'
            $folder = $env:DELVEFORGE_OPEN_FOLDER
            $shell = New-Object -ComObject Shell.Application
            $shell.Open($folder)
            try {
                Add-Type -TypeDefinition @'
            using System;
            using System.Runtime.InteropServices;
            public static class DelveForgeExplorerWindow {
                [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr window);
                [DllImport("user32.dll")] public static extern bool ShowWindowAsync(IntPtr window, int command);
                [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr window);
            }
            '@
                for ($attempt = 0; $attempt -lt 12; $attempt++) {
                    foreach ($window in $shell.Windows()) {
                        $id = $null
                        try {
                            if ([string]::Equals($window.Document.Folder.Self.Path, $folder,
                                    [StringComparison]::OrdinalIgnoreCase)) { $id = [IntPtr][long]$window.HWND }
                        } catch { continue }
                        if ($id -and $id -ne [IntPtr]::Zero) {
                            if ([DelveForgeExplorerWindow]::IsIconic($id)) {
                                [void][DelveForgeExplorerWindow]::ShowWindowAsync($id, 9)
                            }
                            [void][DelveForgeExplorerWindow]::SetForegroundWindow($id)
                            return
                        }
                    }
                    Start-Sleep -Milliseconds 100
                }
            } catch {
                # 资源管理器已收到打开请求，前台切换由 Windows 决定。
            }
            """;

    private WindowsExplorer() {}

    static void open(Path folder) throws IOException {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot == null) {
            throw new IOException("需要 Windows 资源管理器");
        }
        String command = Base64.getEncoder().encodeToString(OPEN_FOLDER.getBytes(StandardCharsets.UTF_16LE));
        Path powershell = Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        var builder = new ProcessBuilder(powershell.toString(), "-NoProfile", "-NonInteractive", "-STA",
                "-WindowStyle", "Hidden", "-EncodedCommand", command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        McpConfiguration.removeCredentialsFrom(builder.environment());
        builder.environment().put("DELVEFORGE_OPEN_FOLDER", folder.toString());
        Process process = builder.start();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("未能确认资源管理器收到打开请求");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("请求打开目录被中断", interrupted);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
