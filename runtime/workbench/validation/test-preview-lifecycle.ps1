[CmdletBinding()]
param([string]$EvidenceDirectory = [IO.Path]::GetTempPath())
$ErrorActionPreference = 'Stop'
$root = [IO.Directory]::CreateDirectory((Join-Path $EvidenceDirectory ('df-preview-runtime-' + [guid]::NewGuid().ToString('N')))).FullName
$project = [guid]::NewGuid().ToString()
$control = Join-Path $root "environments/$project"
$manifest = Join-Path $control 'environment.json'
$projectPath = [IO.Directory]::CreateDirectory((Join-Path $root "projects/$project")).FullName
$runtime = Join-Path $PSScriptRoot '../Initialize-Environment.ps1'
$site = 'p-' + [guid]::NewGuid().ToString('N').Substring(0,24) + '.localhost'
$encoding = [Text.UTF8Encoding]::new($false)
$install = $null

function Invoke-TestEngine([string[]]$Arguments) {
    $result = & docker @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Test Docker operation failed ($($Arguments[0]))" }
    return $result
}
function Invoke-Maintenance([string]$action,[switch]$AllowPreviewRebind) {
    $options = @{DataDirectory=$root; ProjectId=$project; Action=$action}
    if ($action -ne 'Ensure') {
        $options.MaintenanceTicket = [guid]::NewGuid().ToString()
        [IO.File]::WriteAllText((Join-Path $control ('maintenance-' + $options.MaintenanceTicket)),$action,$encoding)
    }
    & $runtime @options -AllowPreviewRebind:$AllowPreviewRebind | Out-Host
    return (Get-Content -LiteralPath $manifest -Raw | ConvertFrom-Json)
}
function Publish-TestRoute($envInfo) {
    $path = Join-Path $control "preview-$($envInfo.owner)/routes.json"
    $snapshot = @{$site=4173} | ConvertTo-Json -Compress
    [IO.File]::WriteAllText("$path.new",$snapshot,$encoding)
    [IO.File]::Replace("$path.new",$path,"$path.previous")
    $sum = (Get-FileHash -LiteralPath $path).Hash.ToLowerInvariant()
    if ((Invoke-TestEngine @('exec',$envInfo.gatewayId,'/gateway','reload',$sum)) -cne $sum) { throw 'Missing reload receipt' }
}
function Start-FixtureService($envInfo) {
    Invoke-TestEngine @('exec','-d',$envInfo.containerId,'python3','-m','http.server','4173','--bind','0.0.0.0','--directory',"/projects/$project") | Out-Null
}
function Test-Route($envInfo, [bool]$available) {
    $uri = "http://127.0.0.1:$($envInfo.previewPort)/fixture.txt"
    for ($attempt = 0; $attempt -lt 12; $attempt++) {
        $body = & curl.exe --noproxy '*' --silent --max-time 2 --header "Host: ${site}:$($envInfo.previewPort)" --write-out '%{http_code}' $uri
        if ($LASTEXITCODE -eq 0) {
            if ($available -and ($body -join '') -ceq ($project + '200')) { return }
            if (-not $available -and ($body -join '') -match '404$') { return }
        }
        Start-Sleep -Milliseconds 250
    }
    throw "Unexpected route response (expected available=$available): $body"
}

Write-Host "Evidence $root"
try {
    & $runtime -DataDirectory $root
    $install = (Get-Content -LiteralPath (Join-Path $root 'runtime-catalog.json') -Raw | ConvertFrom-Json).owner
    [IO.File]::WriteAllText((Join-Path $projectPath 'fixture.txt'),$project,$encoding)
    $original = Invoke-Maintenance 'Ensure'
    $members = @(Invoke-TestEngine @('ps','-q','--filter',"label=dev.delveforge.workbench=$($original.owner)"))
    if ($members.Count -ne 3) { throw 'Expected exactly three active containers' }
    Start-FixtureService $original
    Publish-TestRoute $original
    Test-Route $original $true
    Write-Host 'PASS three-container topology and private reload'

    Invoke-TestEngine @('rm','-f',$original.gatewayId) | Out-Null
    $reservation = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,[int]$original.previewPort)
    $reservation.Start()
    $failure = $null
    try { Invoke-Maintenance 'Ensure' | Out-Null } catch { $failure = $_.Exception } finally { $reservation.Stop() }
    if (-not $failure -or $failure.Message -notmatch ([string]$original.previewPort)) { throw 'Failed to report occupied original port' }
    $recreated = Invoke-Maintenance 'Ensure'
    if ($recreated.previewPort -ne $original.previewPort -or $recreated.previewGeneration -ne $original.previewGeneration -or
            $recreated.gatewayId -eq $original.gatewayId -or $recreated.containerId -ne $original.containerId) { throw 'Incorrect recreation identity' }
    Test-Route $original $true
    Write-Host 'PASS occupied port and same-URL gateway recreation'

    $restarted = Invoke-Maintenance 'Restart'
    if ($restarted.previewGeneration -ne $original.previewGeneration -or $restarted.containerId -ne $original.containerId) { throw 'Restart changed identity' }
    Start-FixtureService $restarted
    Test-Route $original $true
    Write-Host 'PASS ordinary restart and port reuse'

    # 让候选网关占用已经发布的端口，验证切换失败时原环境仍能服务。
    $candidate = @{owner=($original.owner -replace '-g[a-f0-9]+$',('-g'+[guid]::NewGuid().ToString('N').Substring(0,12)));
        previewRuntime=$original.previewRuntime;images=$original.images;previewPort=$original.previewPort;previewGeneration=[guid]::NewGuid().ToString()}
    [IO.File]::WriteAllText((Join-Path $control 'provisioning.json'),($candidate | ConvertTo-Json),$encoding)
    $failure = $null
    try { Invoke-Maintenance 'Rebuild' | Out-Null } catch { $failure = $_.Exception }
    if (-not $failure -or (Get-Content -LiteralPath $manifest -Raw | ConvertFrom-Json).previewGeneration -ne $original.previewGeneration) { throw 'Failed switch lost the original generation' }
    Test-Route $original $true
    Write-Host 'PASS failed replacement keeps existing route and service'

    # Windows 允许旧登记继续读取，同时拒绝原子替换，以复现提交本身失败。
    $held = [IO.File]::Open($manifest,'Open','Read','Read')
    $failure = $null
    try { Invoke-Maintenance 'Rebuild' | Out-Null } catch { $failure = $_.Exception } finally { $held.Dispose() }
    if (-not $failure -or (Get-Content -LiteralPath $manifest -Raw | ConvertFrom-Json).previewGeneration -ne $original.previewGeneration) {
        throw 'Registration publication failure changed the active environment'
    }
    Test-Route $original $true
    Write-Host 'PASS failed publication resumes original service process and URL'

    $rebuilt = Invoke-Maintenance 'Rebuild'
    if ($rebuilt.previewGeneration -eq $original.previewGeneration -or $rebuilt.containerId -eq $original.containerId) { throw 'Rebuild reused identity' }
    Test-Route $rebuilt $false
    $retiredRoutes = Get-Content -LiteralPath (Join-Path $control "preview-$($original.owner)/routes.json") -Raw | ConvertFrom-Json
    if ($retiredRoutes.PSObject.Properties.Name -contains $site) { throw 'Retired snapshot still publishes the old host' }
    $rolledBack = Invoke-Maintenance 'Rollback'
    if ($rolledBack.containerId -ne $original.containerId -or $rolledBack.previewGeneration -in @($original.previewGeneration,$rebuilt.previewGeneration)) { throw 'Rollback failed to allocate a fresh preview generation' }
    Test-Route $rolledBack $false
    Write-Host 'PASS rebuild and rollback invalidate historical routes'

    Start-FixtureService $rolledBack
    Publish-TestRoute $rolledBack
    Test-Route $rolledBack $true
    Invoke-TestEngine @('stop',$rolledBack.gatewayId) | Out-Null
    $reservation = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,[int]$rolledBack.previewPort)
    $reservation.Start()
    try {
        $replacement = Invoke-Maintenance 'Ensure' -AllowPreviewRebind
        if ($replacement.previewPort -eq $rolledBack.previewPort -or $replacement.previewGeneration -eq $rolledBack.previewGeneration -or
                $replacement.containerId -ne $rolledBack.containerId -or $replacement.stateVolume -ne $rolledBack.stateVolume -or
                $replacement.gatewayId -eq $rolledBack.gatewayId) { throw 'Invalid gateway repair' }
        Test-Route $replacement $false
        Publish-TestRoute $replacement
        Test-Route $replacement $true
        $rolledBack = $replacement
    } finally { $reservation.Stop() }
    Write-Host 'PASS occupied port repair keeps live service and rejects stale route'

    $committed = [IO.File]::ReadAllText($manifest)
    Invoke-TestEngine @('rm','-f',$rolledBack.containerId) | Out-Null
    foreach ($action in @('Ensure','Restart')) {
        $failure = $null
        try { Invoke-Maintenance $action | Out-Null } catch { $failure = $_.Exception }
        if (-not $failure -or $failure.Message -notmatch '原开发容器已缺失' -or [IO.File]::ReadAllText($manifest) -cne $committed) {
            throw "$action silently replaced missing development state"
        }
    }
    $recovered = Invoke-Maintenance 'Rebuild'
    if ($recovered.previewGeneration -eq $rolledBack.previewGeneration -or $recovered.containerId -eq $rolledBack.containerId -or
            $recovered.stateVolume -cne $rolledBack.stateVolume -or [IO.File]::ReadAllText((Join-Path $projectPath 'fixture.txt')) -cne $project) {
        throw 'Explicit recovery of missing development container lost project data'
    }
    Write-Host 'PASS missing development state requires explicit rebuild and preserves private volume and workcopy'
} finally {
    if ($install -and $install -match '^df-wb-[0-9a-f]{12}$') {
        $filters = @('--filter',"label=dev.delveforge.installation=$install",'--filter',"label=dev.delveforge.project=$project")
        foreach ($id in @(Invoke-TestEngine (@('ps','-aq') + $filters))) { Invoke-TestEngine @('rm','-f',$id) | Out-Null }
        foreach ($id in @(Invoke-TestEngine (@('network','ls','-q') + $filters))) { Invoke-TestEngine @('network','rm',$id) | Out-Null }
        foreach ($name in @(Invoke-TestEngine (@('volume','ls','-q') + $filters))) { Invoke-TestEngine @('volume','rm',$name) | Out-Null }
    }
}
