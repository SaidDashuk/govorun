#Requires -RunAsAdministrator
param(
    [Parameter(Mandatory)][ValidatePattern('^govorun://join/')][string]$Invitation,
    [ValidateLength(1, 88)][string]$Name = $env:COMPUTERNAME,
    [string]$StorageRoot,
    [ValidateRange(1, 4096)][int]$QuotaGiB = 100,
    [string]$Binary = (Join-Path $env:ProgramFiles 'Govorun\Govorun.exe'),
    [switch]$AllowOnPrivateNetwork
)

$ErrorActionPreference = 'Stop'
$serviceName = 'GovorunStation'
$binaryPath = (Resolve-Path -LiteralPath $Binary).ProviderPath
if ([IO.Path]::GetFileName($binaryPath) -ne 'Govorun.exe' -or $binaryPath.Contains('"')) {
    throw 'Укажите установленный Govorun.exe.'
}

$state = Join-Path $env:ProgramData 'Govorun\Station'
New-Item -ItemType Directory -Path $state -Force | Out-Null
& icacls.exe $state /inheritance:r /grant:r '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-18:(OI)(CI)F' '*S-1-5-19:(OI)(CI)M' | Out-Null
if ($LASTEXITCODE -ne 0) { throw 'Не удалось установить права на каталог службы.' }

$config = Join-Path $state 'station.json'
$cache = ''
$quota = 0L
$links = @()
if (Test-Path -LiteralPath $config) {
    $previous = Get-Content -Raw -LiteralPath $config -Encoding UTF8 | ConvertFrom-Json
    $links = @($previous.invites)
    $cache = [string]$previous.folder
    $quota = [long]$previous.quota
}
if ($StorageRoot) {
    $base = (Resolve-Path -LiteralPath $StorageRoot).ProviderPath
    $cache = Join-Path $base 'Govorun replicas'
    New-Item -ItemType Directory -Path $cache -Force | Out-Null
    & icacls.exe $cache /grant '*S-1-5-19:(OI)(CI)M' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Службе требуется запись в выбранный каталог копий.' }
    $quota = [long]$QuotaGiB * 1GB
}
$links = @($links + $Invitation | Where-Object { $_ } | Select-Object -Unique)
$configuration = [ordered]@{name = $Name; folder = $cache; quota = $quota; invites = $links}
$next = Join-Path $state 'station.next'
[IO.File]::WriteAllText($next, ($configuration | ConvertTo-Json -Depth 4), [Text.UTF8Encoding]::new($false))
Move-Item -LiteralPath $next -Destination $config -Force

$current = Get-Service -Name $serviceName -ErrorAction SilentlyContinue
if ($current) {
    Stop-Service -Name $serviceName
    & sc.exe config $serviceName binPath= ('"' + $binaryPath + '" --station') start= auto | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось обновить службу Говоруна.' }
} else {
    & sc.exe create $serviceName binPath= ('"' + $binaryPath + '" --station') start= auto obj= 'NT AUTHORITY\LocalService' DisplayName= 'Говорун · узел площадки' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Не удалось зарегистрировать службу Говоруна.' }
}

if ($AllowOnPrivateNetwork) {
    $rule = 'GovorunStation-LAN'
    if (Get-NetFirewallRule -Name $rule -ErrorAction SilentlyContinue) {
        Set-NetFirewallRule -Name $rule -Program $binaryPath -Profile Private,Domain -RemoteAddress LocalSubnet | Out-Null
    } else {
        New-NetFirewallRule -Name $rule -DisplayName 'Говорун · локальный узел' -Direction Inbound -Program $binaryPath `
            -Action Allow -Profile Private,Domain -RemoteAddress LocalSubnet | Out-Null
    }
}
Start-Service -Name $serviceName
Get-Service -Name $serviceName
