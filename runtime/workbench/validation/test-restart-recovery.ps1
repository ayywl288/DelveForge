[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$scriptPath = Join-Path $PSScriptRoot '../Initialize-Environment.ps1'
$parent = [IO.Path]::GetTempPath()
$leaf = 'df-restart-' + [guid]::NewGuid().ToString('N')
$root = [IO.Directory]::CreateDirectory((Join-Path $parent $leaf)).FullName
$project = [guid]::NewGuid().ToString()
$projectPath = [IO.Directory]::CreateDirectory((Join-Path $root "projects/$project")).FullName
$control = [IO.Directory]::CreateDirectory((Join-Path $root "environments/$project")).FullName
$sha = [Security.Cryptography.SHA256]::Create()
try {
    $bytes = $sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($root.ToLowerInvariant()))
    $install = 'df-wb-' + [BitConverter]::ToString($bytes).Replace('-','').Substring(0,12).ToLowerInvariant()
} finally { $sha.Dispose() }
$scope = $install + '-p' + $project.Replace('-','')
$group = $scope + '-g0123456789ab'
$endpoint = 'npipe:////./pipe/fixture'
$ids = @{dev=('a'*64); egress=('b'*64); gateway=('c'*64)}
$images = @{development=('sha256:' + $ids.dev); egress=('sha256:' + $ids.egress); gateway=('sha256:' + $ids.gateway)}
$fixtureRoles = @('dev','egress','gateway')
$states = @{dev=$true; egress=$true; gateway=$false}
$record = @{owner=$group; parent=$projectPath; installation=$install; project=$project; containerId=$ids.dev; gatewayId=$ids.gateway; endpoint=$endpoint; container="$group-dev"; stateVolume="$scope-state"; previewGeneration=[guid]::NewGuid().ToString(); previewPort=53199;
    images=$images; previewRuntime=3}
$config = Join-Path $control 'environment.json'
$journal = Join-Path $control 'handover.json'
[IO.File]::WriteAllText($config,($record | ConvertTo-Json))
[IO.File]::WriteAllText((Join-Path $root 'runtime-catalog.json'),(@{owner=$install; endpoint=$endpoint;
    images=$images; previewRuntime=3} | ConvertTo-Json))
$started = [Collections.Generic.List[string]]::new()
$operations = [Collections.Generic.List[string]]::new()
$fixtureFailures = @{denyStart=$false; failStartup=$false; failNetwork=$true; denyRules=$false}

function Labels([string]$owner) {
    return @{'dev.delveforge.installation'=$install; 'dev.delveforge.project'=$project; 'dev.delveforge.workbench'=$owner}
}

# 模拟 Docker 的当前代次和原容器 ID；任何未预期命令都中止，夹具不接触本机引擎。
function docker {
    $global:LASTEXITCODE = 0
    $command = $args -join ' '
    $operations.Add($command)
    $last = [string]$args[-1]
    $role = $last.Split('-')[-1]
    foreach ($key in $ids.Keys) { if ($last -ceq $ids[$key]) { $role = $key } }
    switch -Wildcard ($command) {
        'context inspect *' { return (@{docker=@{Host=$endpoint}} | ConvertTo-Json) }
        'info *' { return 'linux' }
        'ps -a *' { return @($fixtureRoles | ForEach-Object { "$group-$_" }) }
        'container inspect --format {{.Id}} {{.Image}} *' { return ($ids[$role] + ' sha256:' + $ids[$role]) }
        'container inspect --format {{json .Config.Labels}} *' { return ((Labels $group) | ConvertTo-Json) }
        'container inspect *' {
            return (@{Id=$ids[$role]; State=@{Running=$states[$role]}; Config=@{Labels=(Labels $group)}} | ConvertTo-Json)
        }
        'image inspect *' { return $last }
        'network ls *' { return @("$group-inside","$group-edge") }
        'network inspect --format {{json .IPAM.Config}} *' {
            if ($fixtureFailures.failNetwork) { throw 'fixture: network inspection failed' }
            return '[{"Subnet":"10.240.0.0/28","IPRange":"10.240.0.8/29"}]'
        }
        'network inspect *' { return ((Labels $group) | ConvertTo-Json) }
        'volume ls *' { return "$scope-state" }
        'volume inspect *' { return ((Labels $scope) | ConvertTo-Json) }
        'exec * nft -f /host/addresses.nft' {
            if ($fixtureFailures.denyRules) { $global:LASTEXITCODE = 1 }
            return
        }
        'inspect --format {{.State.Running}} *' { return $states[$role].ToString().ToLowerInvariant() }
        'inspect --format {{json .NetworkSettings.Networks}} *' {
            if ($role -eq 'dev') { return (@{"$group-inside"=@{IPAddress='10.240.0.2';IPAMConfig=@{IPv4Address='10.240.0.2'}}} | ConvertTo-Json -Depth 4) }
            return (@{"$group-edge"=@{}} | ConvertTo-Json)
        }
        'inspect --format {{json .Config.Env}} *' { return '["DF_PREVIEW_DEV_IP=10.240.0.2"]' }
        'stop *' { $states[$role] = $false; return }
        'start *' {
            if ($fixtureFailures.denyStart -and $role -eq 'egress') { throw 'fixture: restore failed' }
            $states[$role] = $true
            $started.Add($role)
            return
        }
        'port * 8080/tcp' {
            if ($fixtureFailures.failStartup) {
                $fixtureFailures.failStartup = $false
                throw 'fixture: port inspection failed'
            }
            return '127.0.0.1:53199'
        }
        default { throw "fixture: unexpected docker command $command" }
    }
}

function Invoke-Action([string]$maintenance) {
    # 每个重启场景独立生成临时出口规则，避免依赖宿主沙箱的 ReplaceFile 权限。
    $fixtureRules = Join-Path $control 'egress/addresses.nft'
    if ($maintenance -eq 'Restart' -and [IO.File]::Exists($fixtureRules)) { [IO.File]::Delete($fixtureRules) }
    if ($maintenance -eq 'Ensure') {
        & $scriptPath -DataDirectory $root -Action $maintenance -ProjectId $project
    } else {
        $ticket = [guid]::NewGuid().ToString()
        [IO.File]::WriteAllText((Join-Path $control "maintenance-$ticket"),$maintenance)
        & $scriptPath -DataDirectory $root -Action $maintenance -MaintenanceTicket $ticket -ProjectId $project
    }
}

try {
    $initial = [IO.File]::ReadAllText($config)
    $unsupported = $record.Clone()
    $unsupported.previewRuntime = 2
    $old = $unsupported | ConvertTo-Json
    [IO.File]::WriteAllText($config,$old)
    foreach ($action in @('Ensure','Restart','Rebuild','Rollback','Recover')) {
        $operations.Clear()
        $failure = $null
        try { Invoke-Action $action } catch { $failure = $_.Exception }
        if (-not $failure -or $failure.Message -notmatch '不属于当前' -or [IO.File]::ReadAllText($config) -cne $old -or
                @($operations | Where-Object { $_ -notmatch '^(context inspect|info )' }).Count) {
            throw "Unsupported active registration touched resources during $action"
        }
    }
    [IO.File]::WriteAllText($config,$initial)
    $pending = Join-Path $control 'provisioning.json'
    [IO.File]::WriteAllText($pending,$old)
    $operations.Clear()
    $failure = $null
    try { Invoke-Action 'Recover' } catch { $failure = $_.Exception }
    if (-not $failure -or [IO.File]::ReadAllText($pending) -cne $old -or
            @($operations | Where-Object { $_ -notmatch '^(context inspect|info )' }).Count) {
        throw 'Unsupported pending registration was adopted during recovery'
    }
    [IO.File]::Delete($pending)
    $previous = $record.Clone()
    $previous.previousOwner = $scope + '-g987654321abc'
    $unsupported.owner = $previous.previousOwner
    $retired = Join-Path $control ('retired-' + $previous.previousOwner + '.json')
    [IO.File]::WriteAllText($retired,($unsupported | ConvertTo-Json))
    [IO.File]::WriteAllText($config,($previous | ConvertTo-Json))
    $operations.Clear()
    $failure = $null
    try { Invoke-Action 'Rollback' } catch { $failure = $_.Exception }
    if (-not $failure -or $failure.Message -notmatch '不属于当前' -or [IO.File]::Exists($pending) -or
            @($operations | Where-Object { $_ -notmatch '^(context inspect|info |ps -a )' }).Count) {
        throw 'Unsupported rollback target changed the active environment'
    }
    [IO.File]::WriteAllText($config,$initial)
    Write-Output 'PASS unsupported active, pending and retired registrations remain untouched'
    foreach ($interrupt in @($false,$true)) {
        $started.Clear()
        $fixtureFailures.denyStart = $interrupt
        $failure = $null
        try { Invoke-Action 'Restart' }
        catch { $failure = $_.Exception }
        if (-not $failure -or $failure.ToString() -notmatch 'fixture: network inspection failed') {
            throw "Failure cause lost: $failure"
        }
        if ($interrupt) {
            if ($failure.ToString() -notmatch 'fixture: restore failed' -or -not [IO.File]::Exists($journal)) {
                throw "Recovery evidence lost: $failure"
            }
            $fixtureFailures.denyStart = $false
            Invoke-Action 'Recover'
        }
        if (($started -join ',') -cne 'dev,egress' -or $states.gateway -or [IO.File]::Exists($journal) -or
                [IO.File]::ReadAllText($config) -cne $initial) {
            throw 'Unexpected generation state after recovery'
        }
        Write-Output "PASS Restart recovery (interrupted=$interrupt)"
    }
    $started.Clear()
    $fixtureFailures.failNetwork = $false
    $fixtureFailures.failStartup = $true
    $failure = $null
    try { Invoke-Action 'Restart' }
    catch { $failure = $_.Exception }
    if (-not $failure -or $failure.ToString() -notmatch 'fixture: port inspection failed' -or
            ($started -join ',') -cne 'dev,egress,gateway' -or $states.gateway -or
            [IO.File]::Exists($journal) -or [IO.File]::ReadAllText($config) -cne $initial) {
        throw "Partially started generation did not return to its initial state: $failure"
    }
    Write-Output 'PASS Restart recovery after a previously idle member started'
    $fixtureFailures.failNetwork = $true
    $fixtureFailures.denyRules = $true
    $failure = $null
    try { Invoke-Action 'Restart' }
    catch { $failure = $_.Exception }
    if (-not $failure -or $failure.ToString() -notmatch 'fixture: network inspection failed' -or
            $states.egress -or -not [IO.File]::Exists($journal)) {
        throw 'Proxy failed to stay closed during interrupted recovery'
    }
    $fixtureFailures.denyRules = $false
    Invoke-Action 'Recover'
    if (-not $states.egress -or $states.gateway -or [IO.File]::Exists($journal)) {
        throw 'Proxy did not recover with valid egress rules'
    }
    Write-Output 'PASS egress failure stays closed until rules can be restored'
} finally {
    $created = (Resolve-Path -LiteralPath $root).ProviderPath
    if ([IO.Path]::GetDirectoryName($created) -eq $parent.TrimEnd('\','/') -and [IO.Path]::GetFileName($created) -eq $leaf) {
        Remove-Item -LiteralPath $created -Recurse -Force
    }
}
