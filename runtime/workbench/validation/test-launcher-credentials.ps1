#requires -Version 5.1
# 在独立的 PowerShell 进程中运行。依赖、端口和进程启动边界均由夹具代替。
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../../../setup-delveforge.ps1')
$root = Join-Path ([IO.Path]::GetTempPath()) ('DelveForge fixture ' + [Guid]::NewGuid())
$names = @('DELVEFORGE_GITHUB_MCP_TOKEN', 'OPENAI_API_KEY')
# 夹具只使用合成值。在新的脚本宿主中清除其他提供方设置。
foreach ($name in @('ANTHROPIC_API_KEY','GEMINI_API_KEY','GOOGLE_API_KEY','DEEPSEEK_API_KEY','ZAI_API_KEY',
        'DASHSCOPE_API_KEY','MOONSHOT_API_KEY','OPENROUTER_API_KEY','DELVEFORGE_CREDENTIAL_MASTER_KEY')) {
    Set-DfEnvironment $name $null
}
$tokens = @{}
foreach ($name in $names) {
    $tokens[$name] = [Guid]::NewGuid().ToString()
    $spelling = $name
    if ($name -eq 'DELVEFORGE_GITHUB_MCP_TOKEN' -and [Environment]::OSVersion.Platform -eq 'Win32NT') {
        Set-DfEnvironment $name $null
        $spelling = 'DelveForge_GitHub_Mcp_Token'
    }
    Set-DfEnvironment $spelling $tokens[$name]
}

function Assert-FixtureStage([string] $Stage) {
    foreach ($name in $names) {
        $value = [Environment]::GetEnvironmentVariable($name, 'Process')
        if ($Stage -eq 'backend') {
            if ($value -cne $tokens[$name]) { throw "Missing backend credential at $Stage" }
        } elseif ($null -ne $value) { throw "Credential inherited at $Stage" }
    }
    if (-not $breakAt -and $Stage -in @('probe','initializer','build','backend','frontend')) {
        # 子进程只返回可见性。命令、输出与磁盘都不含合成凭据的值。
        $check = 'if ($env:DELVEFORGE_GITHUB_MCP_TOKEN -and $env:OPENAI_API_KEY) { exit 17 }; '
        $check += 'if ($env:DELVEFORGE_GITHUB_MCP_TOKEN -or $env:OPENAI_API_KEY) { exit 18 }; exit 0'
        $encodedCheck = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($check))
        & ([Diagnostics.Process]::GetCurrentProcess().MainModule.FileName) -NoProfile -NonInteractive -EncodedCommand $encodedCheck
        $expected = if ($Stage -eq 'backend') { 17 } else { 0 }
        if ($LASTEXITCODE -ne $expected) { throw "Unexpected child environment at $Stage" }
    }
    $stages.Add($Stage)
    if ($Stage -eq $breakAt) { throw 'fixture interruption' }
}

function Get-DfDependencies {
    Assert-FixtureStage 'probe'
    return @{ Java = 'fixture-java.exe'; JavaHome = $root; Pnpm = 'fixture-pnpm.cmd' }
}
function Get-DfPorts { Assert-FixtureStage 'ports'; return @{ Backend=9191; Frontend=5191 } }
function Save-DfInstance {}
function Invoke-DfBuild { Assert-FixtureStage 'build' }
function Wait-DfConnectivity { Assert-FixtureStage 'health' }
function Start-Process {
    param($FilePath, $WorkingDirectory, $ArgumentList, $WindowStyle, [switch] $PassThru)
    if ($FilePath -eq 'fixture-java.exe') {
        $stage = 'backend'
        if ($env:SERVER_PORT -ne 9191 -or $ArgumentList[2] -ne '--delveforge.workbench.ui-port=5191' -or $ArgumentList.Count -ne 3 -or $ArgumentList[0] -ne '-jar' -or
                $ArgumentList[1] -ne ('"' + (Join-Path $root 'backend/delveforge-app/target/delveforge-app-1.jar') + '"')) {
            throw 'Unexpected backend invocation'
        }
        $command = $ArgumentList -join ' '
    } else {
        $stage = 'frontend'
        if ($ArgumentList[-2] -ne '-EncodedCommand') { throw 'Unexpected frontend invocation' }
        $command = [Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($ArgumentList[-1]))
        if ($env:BACKEND_DEV_URL -ne 'http://127.0.0.1:9191' -or -not $command.Contains('--port 5191 --strictPort') -or -not $command.Contains('fixture-pnpm.cmd')) { throw 'Expected Vite launcher' }
    }
    foreach ($token in $tokens.Values) {
        if ($command.Contains($token) -or ($ArgumentList -join ' ').Contains($token)) { throw 'Credential in arguments' }
    }
    Assert-FixtureStage $stage
    return [Diagnostics.Process]::GetCurrentProcess()
}

try {
    $runtime = [IO.Directory]::CreateDirectory((Join-Path $root 'runtime/workbench')).FullName
    [IO.File]::WriteAllText((Join-Path $root 'pom.xml'), '<project><version>1</version></project>')
    [IO.File]::WriteAllText((Join-Path $runtime 'Initialize-Environment.ps1'),
        'param($DataDirectory, $Action); Assert-FixtureStage "initializer"')
    foreach ($breakAt in @('', 'probe', 'initializer', 'build', 'backend', 'frontend')) {
        $stages = New-Object 'Collections.Generic.List[string]'
        try {
            $output = Invoke-DfSetup $root $root 9191 Ensure -NoBrowser 6>&1 | Out-String
            if ($breakAt) { throw 'Expected fixture interruption' }
            if (($stages -join ',') -ne 'probe,ports,initializer,build,ports,backend,health,frontend,health') {
                throw 'Unexpected launcher stages'
            }
            foreach ($token in $tokens.Values) {
                if ($output.Contains($token)) { throw 'Credential in launcher output' }
            }
        } catch {
            if (-not $breakAt -or $_.Exception.Message -ne 'fixture interruption' -or $stages[-1] -ne $breakAt) { throw }
        }
        foreach ($name in $names) {
            if ([Environment]::GetEnvironmentVariable($name, 'Process') -cne $tokens[$name]) {
                throw 'Parent environment was not restored'
            }
        }
    }
    Write-Output 'PASS launcher credential boundaries and parent restoration (6 scenarios)'
} finally {
    foreach ($name in $names) { Set-DfEnvironment $name $null }
    if ([IO.Directory]::Exists($root)) { [IO.Directory]::Delete($root, $true) }
}
