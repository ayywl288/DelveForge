[CmdletBinding()]
param(
    [string]$DataDirectory = (Join-Path $PSScriptRoot '..\..\data\workbench'),
    [ValidateSet('Ensure','Restart','Rebuild','Rollback','Recover')][string]$Action = 'Ensure',
    [switch]$AllowPreviewRebind,
    [string]$MaintenanceTicket,
    [string]$ProjectId,
    [string]$Workcopy,
    [ValidateRange(1,64)][int]$CpuLimit = 2,
    [ValidateRange(512,65536)][int]$MemoryMiB = 3072,
    [ValidateRange(64,16384)][int]$PidLimit = 768
)
$ErrorActionPreference = 'Stop'
function Invoke-Engine([string[]]$Arguments) {
    $result = & docker @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Docker $($Arguments[0]) 失败。" }
    return $result
}
function Get-Digest([string]$value) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try { return ([BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($value)))).Replace('-','').ToLowerInvariant() }
    finally { $sha.Dispose() }
}
$dataPath = [IO.Path]::GetFullPath($DataDirectory)
function Save-Registration([string]$file,$value) {
    $tmp = "$file.$([Guid]::NewGuid().ToString('N')).tmp"
    [IO.File]::WriteAllText($tmp, ($value | ConvertTo-Json -Depth 6), [Text.UTF8Encoding]::new($false))
    if ([IO.File]::Exists($file)) {
        $backup = "$tmp.previous"
        [IO.File]::Replace($tmp,$file,$backup)
        [IO.File]::Delete($backup)
    } else { [IO.File]::Move($tmp,$file) }
}
function New-SizedNetwork([string]$name,[string[]]$netArgs) {
    # Docker Desktop 默认自动分配的大子网很快耗尽。每组只有少数端点，使用小型独立子网。
    $seed = [Convert]::ToUInt32((Get-Digest $name).Substring(0,4),16)
    $allocated = $false
    for ($attempt = 0; $attempt -lt 64; $attempt++) {
        $slot = ($seed + $attempt) % 65536
        $subnet = '10.{0}.{1}.{2}/28' -f (240 + ($slot -shr 12)),(($slot -shr 4) -band 255),(($slot -band 15) * 16)
        $createArgs = $netArgs + @('--subnet',$subnet)
        if ($netArgs -contains '--internal') {
            # 动态池只用 /28 的上半区，Dev 的固定地址在下半区。
            $pool = '10.{0}.{1}.{2}/29' -f (240 + ($slot -shr 12)),(($slot -shr 4) -band 255),(($slot -band 15) * 16 + 8)
            $createArgs += @('--ip-range',$pool)
        }
        $createArgs += $name
        $beforeError = $ErrorActionPreference
        try { $ErrorActionPreference = 'Continue'; $answer = & docker @createArgs 2>&1 }
        finally { $ErrorActionPreference = $beforeError }
        if ($LASTEXITCODE -eq 0) { $allocated = $true; break }
        if (($answer | Out-String) -notmatch 'overlap') { throw "创建项目网络失败：$answer" }
    }
    if (-not $allocated) { throw '没有可用的项目子网，请检查 Docker 网络配置。' }
}
function Get-DevAddress([string]$network) {
    $config = @(Invoke-Engine @('network','inspect','--format','{{json .IPAM.Config}}',$network) | ConvertFrom-Json)
    if ($config.Count -ne 1 -or $config[0].Subnet -notmatch '^(10[.](?:24[0-9]|25[0-5])[.][0-9]+[.])([0-9]+)/28$') {
        throw '项目私网子网登记无效'
    }
    $prefix = $Matches[1]
    $base = [int]$Matches[2]
    if ($base % 16 -ne 0 -or $config[0].IPRange -cne ($prefix + ($base+8) + '/29')) { throw '项目私网未预留开发容器地址' }
    return $prefix + ($base+2)
}
$runtimeVersion = 3
$rootOwner = 'df-wb-' + (Get-Digest $dataPath.ToLowerInvariant()).Substring(0,12)
$catalogFile = Join-Path $dataPath 'runtime-catalog.json'
$endpoints = (Invoke-Engine @('context','inspect','--format','{{json .Endpoints}}')) | ConvertFrom-Json
$endpoint = [string]$endpoints.docker.Host
if ($endpoint -notlike 'npipe:*' -or (Invoke-Engine @('info','--format','{{.OSType}}')).Trim() -ne 'linux') {
    throw '请选择本机 Docker Desktop Linux 引擎。'
}
if (-not $ProjectId) {
    if ($Action -ne 'Ensure') { throw '请在项目的工作副本面板选择要维护的环境。' }
    [IO.Directory]::CreateDirectory($dataPath) | Out-Null
    $images = @{}
    foreach ($role in @('development','egress','gateway')) {
        $context = Join-Path $PSScriptRoot $role
        $hashes = Get-ChildItem -LiteralPath $context -File | Sort-Object Name | ForEach-Object {
            $_.Name + ':' + (Get-FileHash -Algorithm SHA256 -LiteralPath $_.FullName).Hash
        }
        $tag = 'df-workbench/' + $role + ':' + (Get-Digest ($hashes -join ',')).Substring(0,16)
        $images[$role] = $tag
        $available = Invoke-Engine @('image','ls','--format','{{.Repository}}:{{.Tag}}',$tag)
        if ($available -notcontains $tag) {
            Invoke-Engine @('build','--label','dev.delveforge.workbench.image=true','-t',$tag,$context) | Out-Host
        }
        $images[$role] = (Invoke-Engine @('image','inspect','--format','{{.Id}}',$tag)).Trim()
    }
    if ([IO.File]::Exists($catalogFile)) {
        $installed = Get-Content -Encoding UTF8 -Raw -LiteralPath $catalogFile | ConvertFrom-Json
        if ($installed.owner -cne $rootOwner -or $installed.endpoint -cne $endpoint) { throw '原镜像目录归属待核对' }
    }
    Save-Registration $catalogFile ([ordered]@{owner=$rootOwner;endpoint=$endpoint;images=$images;previewRuntime=$runtimeVersion})
    return
}
if ($ProjectId -cnotmatch '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$') { throw '项目 ID 无效' }
$catalog = Get-Content -Encoding UTF8 -Raw -LiteralPath $catalogFile | ConvertFrom-Json
if ($catalog.owner -cne $rootOwner -or $catalog.endpoint -cne $endpoint) { throw '镜像目录与本机引擎不符' }
if ($catalog.previewRuntime -ne $runtimeVersion) { throw '请先运行工作台安装脚本准备当前运行时镜像。' }
$legacyPath = Join-Path (Join-Path $dataPath 'projects') $ProjectId
$projectPath = if ($Workcopy) { [IO.Path]::GetFullPath($Workcopy) } else { $legacyPath }
if (($Workcopy -and $projectPath -ne $Workcopy) -or $projectPath -notmatch '^[A-Za-z]:\\[^,]+' -or
        $projectPath.Contains(',') -or ($projectPath -ne $legacyPath -and
        ($projectPath.StartsWith("$dataPath\",[StringComparison]::OrdinalIgnoreCase) -or
        $dataPath.StartsWith("$projectPath\",[StringComparison]::OrdinalIgnoreCase) -or $dataPath -eq $projectPath))) {
    throw '工作副本必须位于登记的独立本机目录。'
}
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$projectMount = '/projects/' + $ProjectId
for ($dir = $projectPath; $dir; $dir = [IO.Path]::GetDirectoryName($dir)) {
    $entry = Get-Item -LiteralPath $dir -Force
    if (-not $entry.PSIsContainer -or ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw '项目目录已移动或指向外部位置' }
}
$userDirectory = Join-Path $dataPath 'user'
$userSkills = Join-Path $userDirectory 'skills'
foreach ($dir in @($userDirectory,$userSkills)) {
    [IO.Directory]::CreateDirectory($dir) | Out-Null
    $entry = Get-Item -LiteralPath $dir -Force
    if (-not $entry.PSIsContainer -or ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw '用户 Skills 目录指向外部位置' }
}
$namespace = $rootOwner + '-p' + $ProjectId.Replace('-','')
$stateVolume = "$namespace-state"
$controlDir = Join-Path (Join-Path $dataPath 'environments') $ProjectId
[IO.Directory]::CreateDirectory($controlDir) | Out-Null
$guard = [IO.File]::Open((Join-Path $controlDir 'provision.lock'),'OpenOrCreate','ReadWrite','None')
$maintenanceStarted = $false
function Assert-Generation($record) {
    if ($record.previewRuntime -ne $runtimeVersion -or $record.owner -cnotmatch ('^'+[regex]::Escape($namespace)+'-g[0-9a-f]{12}$') -or
            $record.previewGeneration -cnotmatch '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$' -or
            [int]$record.previewPort -lt 1 -or [int]$record.previewPort -gt 65535) {
        throw '该环境登记不属于当前三容器运行时，已保留原资源。请在新项目中准备环境。'
    }
    if (@($record.images.PSObject.Properties.Name).Count -ne 3) { throw '环境登记包含未知镜像角色' }
    foreach ($role in @('development','egress','gateway')) {
        if ($record.images.$role -cnotmatch '^sha256:[a-f0-9]{64}$') { throw '环境镜像登记无效，已保留原资源。' }
    }
}
function Assert-Registration($record) {
    Assert-Generation $record
    if ($record.project -cne $ProjectId -or $record.parent -cne $projectPath -or $record.installation -cne $rootOwner -or
            $record.endpoint -cne $endpoint -or $record.container -cne ($record.owner+'-dev') -or
            $record.containerId -cnotmatch '^[a-f0-9]{64}$' -or $record.gatewayId -cnotmatch '^[a-f0-9]{64}$' -or
            $record.stateVolume -cne $stateVolume) { throw '项目环境身份与原登记不匹配，已保留原资源。' }
}
try {
$configFile = Join-Path $controlDir 'environment.json'
$pendingFile = Join-Path $controlDir 'provisioning.json'
$previous = if (Test-Path -LiteralPath $configFile) { Get-Content -Encoding UTF8 -LiteralPath $configFile -Raw | ConvertFrom-Json }
if ([IO.File]::Exists($configFile)) { Assert-Registration $previous }
$pending = if ([IO.File]::Exists($pendingFile)) {
    $record = Get-Content -Encoding UTF8 -Raw -LiteralPath $pendingFile | ConvertFrom-Json
    Assert-Generation $record
    $record
}
if ($Action -ne 'Ensure') {
    if ($MaintenanceTicket -notmatch '^[a-f0-9-]{36}$') { throw '请通过项目工作副本面板维护环境。' }
    $ticketFile = Join-Path $controlDir ('maintenance-' + $MaintenanceTicket)
    if (-not [IO.File]::Exists($ticketFile) -or [IO.File]::ReadAllText($ticketFile) -cne $Action) { throw '维护授权已失效' }
    [IO.File]::Delete($ticketFile)
}
$handover = Join-Path $controlDir 'handover.json'
function Get-GenerationMembers($registration) {
    $groupOwner = [string]$registration.owner
    Assert-Generation $registration
    $members = [ordered]@{}
    $groupNames = @(Invoke-Engine @('ps','-a','--format','{{.Names}}'))
    foreach ($role in @('dev','egress','gateway')) {
        $name = "$groupOwner-$role"
        if ($groupNames -notcontains $name) { continue }
        $resource = @(Invoke-Engine @('container','inspect',$name) | Out-String | ConvertFrom-Json)[0]
        $labels = $resource.Config.Labels
        if ($labels.'dev.delveforge.workbench' -cne $groupOwner -or $labels.'dev.delveforge.project' -cne $ProjectId -or
                $labels.'dev.delveforge.installation' -cne $rootOwner -or
                ($role -eq 'dev' -and $registration.containerId -and $resource.Id -cne $registration.containerId)) {
            throw '容器归属或原容器身份异常，已保留现场'
        }
        $members[$role] = [ordered]@{id=$resource.Id;running=[bool]$resource.State.Running;paused=[bool]$resource.State.Paused}
    }
    return $members
}
function Suspend-Generation($members) {
    foreach ($role in @('gateway','dev','egress')) {
        $member = $members[$role]
        if ($member -and $member.running -and -not $member.paused) {
            Invoke-Engine @('pause',$member.id) | Out-Null
        }
    }
}
function Clear-RetiredPreview($registration) {
    if ($registration.owner -cnotmatch ('^'+[regex]::Escape($namespace)+'-g[0-9a-f]{12}$')) { throw '旧环境代次无效' }
    $snapshot = Join-Path $controlDir ('preview-' + $registration.owner + '/routes.json')
    if ([IO.File]::Exists($snapshot) -and [IO.File]::ReadAllText($snapshot).Trim() -cne '{}') {
        Save-Registration $snapshot @{}
    }
}
function Stop-Generation($members) {
    foreach ($role in @('gateway','egress','dev')) {
        $member = $members[$role]
        if ($member -and $member.running) {
            if ($member.paused) { Invoke-Engine @('unpause',$member.id) | Out-Null }
            Invoke-Engine @('stop',$member.id) | Out-Null
        }
    }
}
function Confirm-EgressRules([string]$proxyId) {
    for ($attempt = 0; $attempt -lt 8; $attempt++) {
        & docker exec $proxyId nft -f /host/addresses.nft 2>$null
        if ($LASTEXITCODE -eq 0) { return }
        Start-Sleep -Milliseconds 300
    }
    Invoke-Engine @('stop',$proxyId) | Out-Null
    throw '无法在代理内加载宿主地址限制，已关闭该环境的下载代理。'
}
function Restore-Environment {
    $active = if ([IO.File]::Exists($configFile)) { Get-Content -Encoding UTF8 -LiteralPath $configFile -Raw | ConvertFrom-Json }
    if (-not $active) { throw '没有可恢复的原环境登记' }
    Assert-Registration $active
    $journal = if ([IO.File]::Exists($handover)) {
        $record = Get-Content -Encoding UTF8 -Raw -LiteralPath $handover | ConvertFrom-Json
        if ($record.previewRuntime -ne $runtimeVersion -or $active.owner -notin @($record.original,$record.replacement)) {
            throw '维护记录与当前运行时或活动代次不符，已保留现场'
        }
        $record
    }
    if ([IO.File]::Exists($pendingFile)) {
        $candidate = Get-Content -Encoding UTF8 -Raw -LiteralPath $pendingFile | ConvertFrom-Json
        Assert-Generation $candidate
        if ($candidate.owner -ne $active.owner) { Stop-Generation (Get-GenerationMembers $candidate) }
    }
    if ($journal) {
        if ($active.owner -eq $journal.original) {
            $members = Get-GenerationMembers $active
            if ($journal.restart) {
                # 重启失败也可能在 Start-Owned 之后。按原状态停回本次新启动的成员。
                $newlyRunning = @{}
                foreach ($role in @('dev','egress','gateway')) {
                    $saved = $journal.members.$role
                    $member = $members[$role]
                    if ($saved -and (-not $member -or $member.id -cne $saved.id)) {
                        throw '无法确认重启前的容器身份，已保留维护记录'
                    }
                    if ($member -and $member.running -and -not $saved.running) { $newlyRunning[$role] = $member }
                }
                Stop-Generation $newlyRunning
            }
            foreach ($role in @('dev','egress','gateway')) {
                $member = $members[$role]
                $saved = $journal.members.$role
                if ($saved -and $saved.running) {
                    if (-not $member -or $member.id -ne $saved.id) { throw '无法确认原环境身份，已保留切换记录' }
                    if (-not $member.running) { Invoke-Engine @('start',$member.id) | Out-Null }
                    elseif ($member.paused -and -not $saved.paused) { Invoke-Engine @('unpause',$member.id) | Out-Null }
                    if ($journal.restart -and $role -eq 'egress') { Confirm-EgressRules $member.id }
                }
            }
        } elseif ($active.owner -eq $journal.replacement -and $active.previousOwner -eq $journal.original) {
            $retired = Get-Content -Encoding UTF8 -Raw -LiteralPath (Join-Path $controlDir ('retired-' + $journal.original + '.json')) | ConvertFrom-Json
            Assert-Registration $retired
            Stop-Generation (Get-GenerationMembers $retired)
            Clear-RetiredPreview $retired
        } else { throw '切换记录与当前登记不符' }
    }
    [IO.File]::Delete($pendingFile)
    [IO.File]::Delete($handover)
}
if ($Action -eq 'Recover') { Restore-Environment; return }
if ([IO.File]::Exists($handover)) { throw '上次维护中断，请在项目面板核对环境' }
if ($previous -and $Action -eq 'Ensure' -and [IO.File]::Exists($pendingFile)) { Restore-Environment }
$names = @(Invoke-Engine @('ps','-a','--format','{{.Names}}'))
if (-not $previous -and -not $pending -and
        @(Invoke-Engine @('volume','ls','--format','{{.Name}}')) -contains $stateVolume) {
    throw '项目已有私有卷但缺少当前环境登记，已保留原资源。请使用新项目。'
}
$targetImages = $catalog.images
$toolFile = Join-Path $dataPath 'tool-images.json'
if ([IO.File]::Exists($toolFile)) {
    $latest = @((Get-Content -Encoding UTF8 -Raw -LiteralPath $toolFile | ConvertFrom-Json).releases | Where-Object base -eq $catalog.images.development) | Select-Object -Last 1
    if ($latest) {
        if ($latest.image -cnotmatch '^sha256:[a-f0-9]{64}$') { throw '全局开发镜像登记无效' }
        $targetImages.development = $latest.image
    }
}
if ($Action -eq 'Rollback') {
    if (-not $previous.previousOwner -or $previous.previousOwner -cnotmatch ('^'+[regex]::Escape($namespace)+'-g[0-9a-f]{12}$')) { throw '没有可回退的上一代环境' }
    $generation = Get-Content -Encoding UTF8 -Raw -LiteralPath (Join-Path $controlDir ('retired-' + $previous.previousOwner + '.json')) | ConvertFrom-Json
    Assert-Registration $generation
    if ($generation.owner -cne $previous.previousOwner) { throw '回退登记与原代次不匹配' }
    $members = Get-GenerationMembers $generation
    if (-not $members['dev'] -or $members['dev'].id -ne $generation.containerId) { throw '原代次的开发容器已缺失，已保留当前环境' }
    if (@($members.Values | Where-Object { $_.running }).Count -gt 0) { throw '原代次仍有运行中容器，请核对维护状态' }
} elseif ($previous -and $Action -ne 'Rebuild') {
    $generation = $previous
} elseif ($pending) {
    $generation = $pending
} else {
    $generation = [pscustomobject][ordered]@{owner=($namespace+'-g'+[Guid]::NewGuid().ToString('N').Substring(0,12));images=$targetImages;previewRuntime=$runtimeVersion}
}
if ($Action -eq 'Rollback' -or -not $generation.previewGeneration) {
    $generation | Add-Member -Force -NotePropertyName previewGeneration -NotePropertyValue ([guid]::NewGuid().ToString())
}
function New-PreviewPort {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
    try {
        $listener.ExclusiveAddressUse = $true
        $listener.Start()
        return $listener.LocalEndpoint.Port
    } finally { $listener.Stop() }
}
function Test-PreviewConflict([int]$port) {
    $socket = [Net.Sockets.Socket]::new('InterNetwork','Stream','Tcp')
    try {
        $socket.ExclusiveAddressUse = $true
        $socket.Bind([Net.IPEndPoint]::new([Net.IPAddress]::Loopback,$port))
        return $false
    } catch {
        $cause = $_.Exception.GetBaseException()
        if ($cause -is [Net.Sockets.SocketException] -and $cause.SocketErrorCode -in @('AccessDenied','AddressAlreadyInUse')) {
            return $true
        }
        throw
    } finally { $socket.Dispose() }
}
if (-not $generation.previewPort) {
    $generation | Add-Member -Force -NotePropertyName previewPort -NotePropertyValue (New-PreviewPort)
}
Assert-Generation $generation
if (-not $previous -or $generation.owner -ne $previous.owner) {
    Save-Registration $pendingFile $generation
    $maintenanceStarted = $true
}
$owner = $generation.owner
$label = "dev.delveforge.workbench=$owner"
$extraLabels = @('--label',"dev.delveforge.project=$ProjectId",'--label',"dev.delveforge.installation=$rootOwner")
$images = @{}
foreach ($role in @('development','egress','gateway')) { $images[$role] = $generation.images.$role }
$inside = "$owner-inside"
$outside = "$owner-edge"
$dev = "$owner-dev"
$proxy = "$owner-egress"
$gate = "$owner-gateway"
$routeDir = Join-Path $controlDir ('preview-' + $owner)
$routeFile = Join-Path $routeDir 'routes.json'
function Assert-Owned([string]$type,[string]$name) {
    if ($type -eq 'container') { $format = '{{json .Config.Labels}}' }
    else { $format = '{{json .Labels}}' }
    $resourceLabels = (Invoke-Engine @($type,'inspect','--format',$format,$name)) | ConvertFrom-Json
    $expected = if ($type -eq 'volume') { $namespace } else { $owner }
    if ($resourceLabels.'dev.delveforge.workbench' -ne $expected -or
            $resourceLabels.'dev.delveforge.project' -ne $ProjectId -or $resourceLabels.'dev.delveforge.installation' -ne $rootOwner) {
        throw "名称已被其他资源占用：$name"
    }
}
$roles = [ordered]@{development=$dev; egress=$proxy; gateway=$gate}
$existing = @{}
$outdated = @(foreach ($role in $roles.Keys) {
    $name = $roles[$role]
    if ($names -notcontains $name) {
        if ($role -eq 'development' -and $previous -and $previous.owner -eq $owner) { throw '原开发容器已缺失，请明确选择重建' }
        continue
    }
    $identity = (Invoke-Engine @('container','inspect','--format','{{.Id}} {{.Image}}',$name)).Trim().Split(' ')
    Assert-Owned 'container' $identity[0]
    if ($role -eq 'development' -and $previous -and $previous.owner -eq $owner -and $identity[0] -ne $previous.containerId) { throw '开发容器已被替换，停止操作' }
    $existing[$name] = $identity[0]
    if ($Action -ne 'Rebuild') {
        $expected = (Invoke-Engine @('image','inspect','--format','{{.Id}}',$images[$role])).Trim()
        if ($identity[1] -ne $expected) { $role }
    }
})
if ($outdated.Count -gt 0) { throw '已登记镜像与容器不符，请检查环境后显式升级。' }
foreach ($path in @($dataPath,$routeDir)) {
    [IO.Directory]::CreateDirectory($path) | Out-Null
}
if ($Action -eq 'Rollback' -or -not [IO.File]::Exists($routeFile)) {
    Save-Registration $routeFile @{}
}
$networks = @(Invoke-Engine @('network','ls','--format','{{.Name}}'))
foreach ($name in @($inside,$outside)) {
    if ($networks -contains $name) { Assert-Owned 'network' $name }
    else {
        $netArgs = @('network','create','--label',$label) + $extraLabels
        if ($name -eq $inside) { $netArgs += @('--internal','--opt','com.docker.network.bridge.gateway_mode_ipv4=isolated') }
        New-SizedNetwork $name $netArgs
    }
}
if (@(Invoke-Engine @('volume','ls','--format','{{.Name}}')) -contains $stateVolume) { Assert-Owned 'volume' $stateVolume }
else {
    if ($previous) { throw '原项目私有卷已缺失，停止准备环境。' }
    Invoke-Engine (@('volume','create','--label',"dev.delveforge.workbench=$namespace") + $extraLabels + $stateVolume) | Out-Null
}
if (-not $previous -and -not $existing.ContainsKey($dev)) {
    Invoke-Engine @('run','--rm','--network','none','--read-only','--security-opt','no-new-privileges',
        '--cap-drop','ALL','--cap-add','DAC_OVERRIDE','--mount',"type=volume,src=$stateVolume,target=/state",
        '-e',"PROJECT_ID=$ProjectId",'--entrypoint','python3',$catalog.images.development,'-I','/opt/delveforge/prepare_maven.py') | Out-Null
}
$hostRules = Join-Path $controlDir 'egress'
[IO.Directory]::CreateDirectory($hostRules) | Out-Null
$addresses = @(foreach ($adapter in [Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
    foreach ($unicast in $adapter.GetIPProperties().UnicastAddresses) { $unicast.Address }
})
$rules = @('flush set inet delveforge windows4','flush set inet delveforge windows6')
foreach ($family in @('InterNetwork','InterNetworkV6')) {
    $set = if ($family -eq 'InterNetwork') { 'windows4' } else { 'windows6' }
    $ips = @($addresses | Where-Object { $_.AddressFamily.ToString() -eq $family } |
        ForEach-Object { $_.ToString().Split('%')[0] } | Sort-Object -Unique)
    if ($ips.Count -gt 0) { $rules += "add element inet delveforge $set { $($ips -join ', ') }" }
}
$ruleFile = Join-Path $hostRules 'addresses.nft'
$ruleTemp = Join-Path $hostRules ([Guid]::NewGuid().ToString() + '.tmp')
[IO.File]::WriteAllText($ruleTemp,($rules -join "`n") + "`n",[Text.Encoding]::ASCII)
if ([IO.File]::Exists($ruleFile)) {
    $backup = $ruleTemp + '.previous'
    [IO.File]::Replace($ruleTemp,$ruleFile,$backup)
    [IO.File]::Delete($backup)
} else { [IO.File]::Move($ruleTemp,$ruleFile) }
if ($Action -eq 'Restart') {
    Write-Host '重启会终止该环境后台服务，保留已安装的软件。'
    if ($previous) {
        # 配置升级需要停机；记录原运行成员使写入失败或宿主中断时可以恢复。
        $members = Get-GenerationMembers $previous
        Save-Registration $handover ([ordered]@{previewRuntime=$runtimeVersion;original=$owner;replacement=$owner;restart=$true;members=$members})
        $maintenanceStarted = $true
        Stop-Generation $members
    } else {
        foreach ($name in @($gate,$proxy,$dev)) {
            if ($existing.ContainsKey($name)) { Invoke-Engine @('stop',$existing[$name]) | Out-Null }
        }
    }
}
function Start-Owned([string]$name,[string]$image,[string[]]$argsForCreate,[bool]$external) {
    $id = $existing[$name]
    if (-not $id) {
        $create = @('create','--name',$name,'--label',$label,'--security-opt','no-new-privileges') + $extraLabels + $argsForCreate + $image
        $id = (Invoke-Engine $create).Trim()
    }
    if ($external) {
        $attached = (Invoke-Engine @('inspect','--format','{{json .NetworkSettings.Networks}}',$id)) | ConvertFrom-Json
        if ($null -eq $attached.PSObject.Properties[$outside]) {
            $connect = @('network','connect','--gw-priority','1')
            if ($name -eq $gate) { $connect += @('--alias','preview-ingress') }
            Invoke-Engine ($connect + @($outside,$id)) | Out-Null
        }
    }
    if ((Invoke-Engine @('inspect','--format','{{.State.Running}}',$id)).Trim() -ne 'true') {
        Invoke-Engine @('start',$id) | Out-Null
    }
    return $id
}
$devAddress = Get-DevAddress $inside
$devArgs = @('--network',$inside,'--ip',$devAddress,'--network-alias','dev','--user','0:0','--cap-drop','ALL',
    '--cap-add','CHOWN','--cap-add','DAC_OVERRIDE','--cap-add','FOWNER','--cap-add','SETUID','--cap-add','SETGID',
    '--cap-add','SYS_CHROOT','--mount',"type=bind,src=$projectPath,target=$projectMount",
    '--mount',"type=bind,src=$userSkills,target=/opt/delveforge/user-skills,readonly",
    '--mount',"type=volume,src=$stateVolume,target=/state",'--pids-limit',"$PidLimit",'--cpus',"$CpuLimit",'--memory',"${MemoryMiB}m")
foreach ($key in @('http_proxy','https_proxy','HTTP_PROXY','HTTPS_PROXY')) { $devArgs += @('-e',"$key=http://egress:3128") }
$devArgs += @('-e','NO_PROXY=localhost,127.0.0.1','-e','no_proxy=localhost,127.0.0.1','-e','npm_config_cache=/state/cache/npm','-e','PNPM_CONFIG_STORE_DIR=/state/cache/pnpm')
$devId = Start-Owned $dev $images.development $devArgs $false
$devNetworks = Invoke-Engine @('inspect','--format','{{json .NetworkSettings.Networks}}',$devId) | ConvertFrom-Json
if (@($devNetworks.PSObject.Properties.Name).Count -ne 1 -or $devNetworks.$inside.IPAddress -cne $devAddress -or
        $devNetworks.$inside.IPAMConfig.IPv4Address -cne $devAddress) { throw '开发容器与已预留的项目私网地址不匹配' }
$proxyId = Start-Owned $proxy $images.egress @('--network',$inside,'--network-alias','egress','--cap-add','NET_ADMIN',
    '--sysctl','net.ipv4.ip_forward=0','--mount',"type=bind,src=$hostRules,target=/host,readonly") $true
if ($existing.ContainsKey($gate)) {
    $gateEnv = Invoke-Engine @('inspect','--format','{{json .Config.Env}}',$existing[$gate]) | ConvertFrom-Json
    $pins = @($gateEnv | Where-Object { $_ -clike 'DF_PREVIEW_DEV_IP=*' })
    if ($pins.Count -ne 1 -or $pins[0] -cne "DF_PREVIEW_DEV_IP=$devAddress") {
        throw '网关绑定的开发地址与当前代次不符，请显式重建该项目环境。'
    }
}
# 仅在普通任务准备时修复失效端口。不能把运行中网关自己的监听判作冲突。
function Repair-PreviewBinding {
    $id = $existing[$gate]
    $port = [int]$generation.previewPort
    $running = $false
    $resuming = $false
    if ($id) {
        $bindingInfo = Invoke-Engine @('inspect','--format','{{json .HostConfig.PortBindings}}',$id) | ConvertFrom-Json
        $published = @($bindingInfo.'8080/tcp')
        if (@($bindingInfo.PSObject.Properties.Name).Count -ne 1 -or $published.Count -ne 1 -or
                $published[0].HostIp -cne '127.0.0.1') { throw '网关回环绑定不符' }
        $port = [int]$published[0].HostPort
        if ($port -ne $generation.previewPort) {
            # 仅接管本代次中断前留下的候选，禁止接管任意不同端口。
            $labels = Invoke-Engine @('inspect','--format','{{json .Config.Labels}}',$id) | ConvertFrom-Json
            if ($labels.'dev.delveforge.replaces' -cne $generation.previewGeneration -or $port -lt 1 -or $port -gt 65535) {
                throw '候选网关与原预览代次不符'
            }
            $resuming = $true
        }
        $running = (Invoke-Engine @('inspect','--format','{{.State.Running}}',$id)).Trim() -eq 'true'
    }
    if (-not $running -and (Test-PreviewConflict $port)) {
        $replacement = New-PreviewPort
        if ($replacement -eq $port -or $replacement -eq $generation.previewPort) { throw '未获得新的回环端口' }
        $port = $replacement
        if ($id) {
            # 外层已按 ID 核对归属、镜像和开发地址。不强制删除，若并发启动则失败。
            Invoke-Engine @('rm',$id) | Out-Null
            $existing.Remove($gate)
        }
    } elseif (-not $resuming) { return }
    if ($previous) {
        $generation.previewGeneration = [guid]::NewGuid().ToString()
        Save-Registration $routeFile @{}
    }
    $generation.previewPort = $port
    if (-not $previous) { Save-Registration $pendingFile $generation }
    Write-Host "正在为预览网关尝试新回环端口 $port。"
}
$gatewayArgs = @()
if ($AllowPreviewRebind -and $Action -eq 'Ensure') {
    $originalGeneration = $generation.previewGeneration
    Repair-PreviewBinding
    if ($generation.previewGeneration -ne $originalGeneration) {
        $gatewayArgs = @('--label',"dev.delveforge.replaces=$originalGeneration")
    }
}
try {
    $gatewayId = Start-Owned $gate $images.gateway ($gatewayArgs + @('--network',$inside,'--env',"DF_PREVIEW_DEV_IP=$devAddress",'--read-only','--cap-drop','ALL','--sysctl','net.ipv4.ip_forward=0',
        '--tmpfs','/run/preview:rw,noexec,nosuid,nodev,mode=0700,uid=65534,gid=65534',
        '--mount',"type=bind,src=$routeDir,target=/routes,readonly",'-p',("127.0.0.1:" + $generation.previewPort + ":8080"))) $true
} catch {
    throw "预览网关启动失败；原 URL 所需的 Windows 回环端口 $($generation.previewPort) 未恢复。请检查 provision.log 中的 Docker 错误，释放被占用的端口后重试，或显式重建环境以重新登记。$($_.Exception.Message)"
}
$binding = (Invoke-Engine @('port',$gate,'8080/tcp')).Trim()
if ($binding -cne ("127.0.0.1:" + $generation.previewPort)) { throw '网关没有恢复登记的 Windows 回环端口' }
$identity = (Invoke-Engine @('inspect','--format','{{.Id}} {{.Image}} {{.State.StartedAt}}',$devId)).Trim().Split(' ')
$info = [ordered]@{owner=$owner; installation=$rootOwner; project=$ProjectId; endpoint=$endpoint;
    container=$dev; parent=$projectPath; containerId=$identity[0]; image=$identity[1]; startedAt=$identity[2];
    stateVolume=$stateVolume; images=$images; previewRuntime=$runtimeVersion; previewGeneration=$generation.previewGeneration;
    gatewayId=$gatewayId; previewPort=[int]$generation.previewPort}
if ($previous -and $previous.owner -ne $owner) { $info.previousOwner = $previous.owner }
elseif ($previous.previousOwner) { $info.previousOwner = $previous.previousOwner }
$ready = $false
for ($attempt = 0; $attempt -lt 12; $attempt++) {
    $probe = & curl.exe --noproxy '*' --silent --max-time 2 --output NUL --write-out '%{http_code}' "http://127.0.0.1:$($info.previewPort)/"
    if ($LASTEXITCODE -eq 0 -and $probe -eq '404') { $ready = $true; break }
    Start-Sleep -Milliseconds 250
}
if (-not $ready) { throw 'Windows 回环入口未连通 Go 网关；请检查该环境的 gateway 容器。' }
Confirm-EgressRules $proxyId
if ($previous -and $previous.owner -ne $owner) {
    $originalMembers = Get-GenerationMembers $previous
    Save-Registration $handover ([ordered]@{previewRuntime=$runtimeVersion;original=$previous.owner;replacement=$owner;members=$originalMembers})
    Save-Registration (Join-Path $controlDir ('retired-' + $previous.owner + '.json')) $previous
    # 登记提交前只冻结旧进程，写入失败时可原样恢复监听服务。
    Suspend-Generation $originalMembers
}
Save-Registration $configFile $info
if ($previous -and $previous.owner -ne $owner) {
    Stop-Generation (Get-GenerationMembers $previous)
    Clear-RetiredPreview $previous
}
[IO.File]::Delete($pendingFile)
[IO.File]::Delete($handover)
$maintenanceStarted = $false
Write-Host "项目工作副本 $projectPath"
} catch {
    if ($maintenanceStarted -and $previous) {
        $failure = $_
        try { Restore-Environment }
        catch {
            throw [AggregateException]::new('环境维护失败，原运行状态尚未恢复，已保留维护记录',
                [Exception[]]@($failure.Exception,$_.Exception))
        }
        throw $failure
    }
    throw
} finally { $guard.Dispose() }
