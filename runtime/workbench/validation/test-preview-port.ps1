$ErrorActionPreference = 'Stop'
# 只装入被测函数，使用真实回环绑定与内存中的 Docker 记录，不启动容器。
$source = (Resolve-Path (Join-Path $PSScriptRoot '../Initialize-Environment.ps1')).Path
$errors = $null
$tree = [Management.Automation.Language.Parser]::ParseFile($source,[ref]$null,[ref]$errors)
if ($errors.Count) { throw $errors[0] }
foreach ($name in @('New-PreviewPort','Test-PreviewConflict','Repair-PreviewBinding')) {
    $definition = $tree.Find({param($n) $n -is [Management.Automation.Language.FunctionDefinitionAst] -and $n.Name -eq $name},$true)
    . ([scriptblock]::Create($definition.Extent.Text))
}
function Invoke-Engine($arguments) {
    if ($arguments[0] -eq 'rm' -and $arguments.Count -eq 2 -and $arguments[1] -eq 'stopped') {
        $script:removed++
        return
    }
    switch -Wildcard ($arguments[2]) {
        '*PortBindings*' { return (@{'8080/tcp'=@(@{HostIp='127.0.0.1';HostPort=$script:bound})} | ConvertTo-Json -Depth 5) }
        '*Labels*' { return (@{'dev.delveforge.replaces'=$script:label} | ConvertTo-Json) }
        '*Running*' { return [string]$script:isRunning }
        default { throw 'Unexpected engine call' }
    }
}
function Save-Registration($path,$value) {
    if ($path -ne 'routes' -or $value.Count -ne 0) { throw 'Expected empty route snapshot' }
    $script:cleared++
}
$gate = 'owned-gateway'
$routeFile = 'routes'
$removed = $cleared = 0
$listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
$listener.Start()
try {
    $bound = $listener.LocalEndpoint.Port
    $original = [guid]::NewGuid().ToString()
    $generation = [pscustomobject]@{previewPort=$bound;previewGeneration=$original}
    $previous = $generation
    $existing = @{$gate='stopped'}
    $isRunning = $true
    Repair-PreviewBinding
    if ($removed -or $cleared -or $generation.previewPort -ne $bound) { throw 'Replaced running gateway' }
    $isRunning = $false
    Repair-PreviewBinding
    $candidate = $generation.previewPort
    if ($removed -ne 1 -or $cleared -ne 1 -or $existing.Count -or $candidate -eq $bound -or
            $generation.previewGeneration -eq $original -or (Test-PreviewConflict $candidate)) { throw 'Failed to rotate' }
    Repair-PreviewBinding
    if ($cleared -ne 1 -or $generation.previewPort -ne $candidate) { throw 'Changed free port' }
    $generation.previewGeneration = $original
    $generation.previewPort = $bound
    $bound = $candidate
    $existing[$gate] = 'candidate'
    $isRunning = $true
    $label = 'other'
    $refused = $false
    try { Repair-PreviewBinding } catch { $refused = $_.Exception.Message -match '候选网关' }
    if (-not $refused -or $cleared -ne 1) { throw 'Adopted unknown candidate' }
    $label = $original
    Repair-PreviewBinding
    if ($generation.previewPort -ne $candidate -or $generation.previewGeneration -eq $original -or
            $removed -ne 1 -or $cleared -ne 2) { throw 'Failed to resume candidate' }
    Write-Host 'PASS running, occupied, available, mismatched and interrupted gateway'
} finally { $listener.Stop() }
