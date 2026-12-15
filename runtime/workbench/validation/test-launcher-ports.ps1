#requires -Version 5.1
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../../../setup-delveforge.ps1')

function Assert-Rejected([scriptblock]$Action) {
    try { & $Action | Out-Null }
    catch { if ($_.Exception.Data['DelveForgeSetup']) { return }; throw }
    throw 'Expected a setup rejection'
}

$root = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString()))).FullName
$listeners = @()
try {
    $available = Get-DfPorts 0 0
    if ($available.Frontend -eq 5173) {
        $manual = Get-DfPorts 5173 0
        if ($manual.Backend -ne 5173 -or $manual.Frontend -eq 5173) { throw 'Manual backend lost priority' }
    }
    if ($available.Backend -eq 8080) {
        $manual = Get-DfPorts 0 8080
        if ($manual.Frontend -ne 8080 -or $manual.Backend -eq 8080) { throw 'Manual frontend lost priority' }
    }
    Assert-Rejected { Get-DfPorts 9000 9000 }
    foreach ($port in @(5173,8080)) {
        if ($available.Values -contains $port) {
            $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,$port)
            $listener.Start()
            $listeners += $listener
        }
    }
    $pair = Get-DfPorts 0 0
    if ($pair.Backend -eq $pair.Frontend -or $pair.Values -contains 5173 -or $pair.Values -contains 8080) {
        throw 'Expected two distinct fallback ports'
    }
    Assert-Rejected { Get-DfPorts 8080 0 }
    Assert-Rejected { Get-DfPorts 0 5173 }
    $fixed = Get-DfPorts $pair.Backend $pair.Frontend
    if ($fixed.Backend -ne $pair.Backend -or $fixed.Frontend -ne $pair.Frontend) { throw 'Changed explicit ports' }

    # 模拟 Windows 监听者信息，验证同一目录复用、过期记录与进程号重用。
    $file = Join-Path $root 'launcher.json'
    $process = Get-Process -Id $PID
    $record = @{}
    foreach ($role in @('Backend','Frontend')) {
        $record[$role] = @{ Id=$PID; Started=$process.StartTime.ToUniversalTime().Ticks.ToString(); Port=$pair[$role] }
    }
    function Get-DfListenerOwners { return $PID }
    function Wait-DfConnectivity { $script:checked++ }
    function Get-DfDependencies { throw 'Duplicate launch' }
    $script:checked = 0
    Save-DfInstance $file $record
    Invoke-DfSetup $root $root 0 Ensure -NoBrowser
    if ($script:checked -ne 2) { throw 'Did not verify both listeners' }
    Assert-Rejected { Get-DfInstance $file 8080 0 }
    $record.Frontend.Started = '0'
    Save-DfInstance $file $record
    Assert-Rejected { Get-DfInstance $file 0 0 }
    $record.Backend.Started = '0'
    Save-DfInstance $file $record
    if (Get-DfInstance $file 0 0) { throw 'Stale instance reused' }
    Write-Host 'PASS port conflicts, manual priority, existing instance, partial shutdown and stale PID'
} finally {
    foreach ($listener in $listeners) { $listener.Stop() }
    [IO.Directory]::Delete($root,$true)
}
