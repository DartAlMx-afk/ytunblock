[CmdletBinding()]
param(
    [string]$Sid = "",
    [string]$SourceDir = "",
    [switch]$Build,
    [switch]$ResetSettings
)

$ErrorActionPreference = 'Stop'

$ServiceName = 'YtUnblockSvc'
$DisplayName = 'YtUnblock bypass service'
$Root = Join-Path $env:ProgramData 'YtUnblock'
$ServiceDir = Join-Path $Root 'service'
$LogsDir = Join-Path $Root 'logs'
$SettingsPath = Join-Path $Root 'service-settings.json'

function Fail([string]$Message) {
    Write-Host "ERROR: $Message" -ForegroundColor Red
    exit 1
}

function Test-Administrator {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

if (-not (Test-Administrator)) {
    Fail 'Administrator rights are required. Open PowerShell with "Run as administrator" and run this script again.'
}

$RepoRoot = Split-Path -Parent $PSScriptRoot

if ([string]::IsNullOrWhiteSpace($Sid)) {
    $Sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
}

if ($Sid -notmatch '^S-1-\d+(-\d+)+$') {
    Fail "Invalid SID '$Sid'. Expected a value such as S-1-5-21-1111111111-2222222222-3333333333-1001."
}

$forbiddenSids = @(
    'S-1-1-0', 'S-1-5-2', 'S-1-5-7', 'S-1-5-11', 'S-1-5-18',
    'S-1-5-32-544', 'S-1-5-32-545', 'S-1-5-32-546'
)
if ($forbiddenSids -contains $Sid) {
    Fail "Refusing broad or built-in SID '$Sid'. Pass the SID of the interactive user (whoami /user)."
}

Write-Host "Service SID for IPC access: $Sid"

if ($Build) {
    $artifacts = Join-Path $RepoRoot 'artifacts\service'
    Write-Host "Publishing YtUnblock.Service to $artifacts ..."
    & dotnet publish (Join-Path $RepoRoot 'src\YtUnblock.Service\YtUnblock.Service.csproj') -c Release -o $artifacts --nologo
    if ($LASTEXITCODE -ne 0) {
        Fail 'dotnet publish failed.'
    }
    $SourceDir = $artifacts
}

if ([string]::IsNullOrWhiteSpace($SourceDir)) {
    $candidates = @(
        (Join-Path $RepoRoot 'src\YtUnblock.Service\bin\Release\net10.0-windows'),
        (Join-Path $RepoRoot 'src\YtUnblock.Service\bin\Release\net10.0-windows\win-x64'),
        (Join-Path $RepoRoot 'src\YtUnblock.Service\bin\x64\Release\net10.0-windows'),
        (Join-Path $RepoRoot 'artifacts\service')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path (Join-Path $candidate 'YtUnblock.Service.exe')) {
            $SourceDir = $candidate
            break
        }
    }
}

if ([string]::IsNullOrWhiteSpace($SourceDir) -or -not (Test-Path (Join-Path $SourceDir 'YtUnblock.Service.exe'))) {
    Fail "YtUnblock.Service.exe was not found. Run 'dotnet build YtUnblock.sln -c Release' or pass -Build."
}

Write-Host "Service binaries: $SourceDir"

# Remove an existing service before touching locked files.
$existing = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
if ($existing) {
    Write-Host "Stopping existing $ServiceName ..."
    & sc.exe stop $ServiceName | Out-Null
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        $svc = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
        if (-not $svc -or $svc.Status -eq 'Stopped') {
            break
        }
        Start-Sleep -Milliseconds 500
    }

    Write-Host "Deleting existing $ServiceName ..."
    & sc.exe delete $ServiceName | Out-Null
    $deadline = (Get-Date).AddSeconds(15)
    while ((Get-Date) -lt $deadline) {
        if (-not (Get-Service -Name $ServiceName -ErrorAction SilentlyContinue)) {
            break
        }
        Start-Sleep -Milliseconds 500
    }

    if (Get-Service -Name $ServiceName -ErrorAction SilentlyContinue) {
        Fail 'The existing service is still marked for deletion. Reboot or close the Service console and retry.'
    }
}

foreach ($dir in @($Root, $ServiceDir, $LogsDir)) {
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
}

Write-Host "Copying service files to $ServiceDir ..."
Copy-Item -Path (Join-Path $SourceDir '*') -Destination $ServiceDir -Recurse -Force

# Build service-settings.json. Reuse the app's current settings when available.
$appSettingsPath = Join-Path $env:LOCALAPPDATA 'YtUnblock\settings.json'
$app = $null
if (Test-Path $appSettingsPath) {
    try {
        $app = Get-Content -Raw -Path $appSettingsPath | ConvertFrom-Json
        Write-Host "App settings source: $appSettingsPath"
    }
    catch {
        Write-Warning "Could not read $appSettingsPath : $($_.Exception.Message)"
    }
}

$existingSettings = $null
if ((Test-Path $SettingsPath) -and -not $ResetSettings) {
    try {
        $existingSettings = Get-Content -Raw -Path $SettingsPath | ConvertFrom-Json
        Write-Host "Keeping existing $SettingsPath (use -ResetSettings to rebuild it)."
    }
    catch {
        Write-Warning "Could not read $SettingsPath : $($_.Exception.Message)"
    }
}

if ($existingSettings) {
    $watchdog = 3
    $maxRestarts = 5
    $restartWindow = 5
    if ($null -ne $existingSettings.watchdogIntervalSeconds) { $watchdog = [int]$existingSettings.watchdogIntervalSeconds }
    if ($null -ne $existingSettings.maxRestartsPerWindow) { $maxRestarts = [int]$existingSettings.maxRestartsPerWindow }
    if ($null -ne $existingSettings.restartWindowMinutes) { $restartWindow = [int]$existingSettings.restartWindowMinutes }

    $settings = [ordered]@{
        winwsPath = [string]$existingSettings.winwsPath
        binDir = [string]$existingSettings.binDir
        hostList = [string]$existingSettings.hostList
        strategyId = [string]$existingSettings.strategyId
        strategyArgs = [string]$existingSettings.strategyArgs
        allowedSid = $Sid
        watchdogIntervalSeconds = $watchdog
        maxRestartsPerWindow = $maxRestarts
        restartWindowMinutes = $restartWindow
    }
}
else {
    $defaultArgs = '--wf-tcp=443 --filter-tcp=443 --hostlist={hostlist} --ip-id=zero --dpi-desync=fake,multisplit ' +
        '--dpi-desync-repeats=6 --dpi-desync-fooling=ts ' +
        '--dpi-desync-fake-tls={bin}\tls_clienthello_www_google_com.bin --dpi-desync-split-seqovl=568 ' +
        '--dpi-desync-split-pos=1 --dpi-desync-split-seqovl-pattern={bin}\tls_clienthello_4pda_to.bin'

    $winws = ''
    $binDir = ''
    $hostList = ''
    $strategyId = 'fake-ts-multisplit-568'
    $strategyArgs = $defaultArgs

    if ($app) {
        if ($app.winwsPath) { $winws = [string]$app.winwsPath }
        if ($app.binDir) { $binDir = [string]$app.binDir }
        if ($app.hostList) { $hostList = [string]$app.hostList }
        if ($app.strategyId) { $strategyId = [string]$app.strategyId }
        if ($app.strategyArgs) { $strategyArgs = [string]$app.strategyArgs }
    }

    if ([string]::IsNullOrWhiteSpace($winws)) {
        $downloads = Join-Path ([Environment]::GetFolderPath('UserProfile')) 'Downloads'
        $bundle = Get-ChildItem -Path $downloads -Directory -Filter 'zapret-discord-youtube-*' -ErrorAction SilentlyContinue |
            Sort-Object Name -Descending |
            Select-Object -First 1
        if ($bundle) {
            $winws = Join-Path $bundle.FullName 'bin\winws.exe'
            $binDir = Join-Path $bundle.FullName 'bin'
            $hostList = Join-Path $bundle.FullName 'lists\list-google.txt'
            Write-Host "Detected zapret bundle: $($bundle.FullName)"
        }
    }

    if ([string]::IsNullOrWhiteSpace($winws) -or -not (Test-Path -LiteralPath $winws)) {
        Write-Warning "winws.exe not found at '$winws'. The service will start in 'error' state until service-settings.json is fixed."
    }

    $settings = [ordered]@{
        winwsPath = $winws
        binDir = $binDir
        hostList = $hostList
        strategyId = $strategyId
        strategyArgs = $strategyArgs
        allowedSid = $Sid
        watchdogIntervalSeconds = 3
        maxRestartsPerWindow = 5
        restartWindowMinutes = 5
    }
}

# The service runs as SYSTEM. Never let it execute winws.exe from a user-writable
# folder: copy the zapret bundle into ProgramData and point service-settings there.
$RootPrefix = $Root.TrimEnd('\') + '\'

# Reinstalling over an existing service-settings.json keeps its paths, but the
# installed bundle is still refreshed when the app points at a newer bundle
# outside ProgramData (the copy block below updates %ProgramData%\YtUnblock\bundle).
if ($existingSettings -and $app -and -not $ResetSettings) {
    $appWinws = [string]$app.winwsPath
    $appWinwsProtected = (-not [string]::IsNullOrWhiteSpace($appWinws)) -and
        $appWinws.StartsWith($RootPrefix, [StringComparison]::OrdinalIgnoreCase)
    if (-not [string]::IsNullOrWhiteSpace($appWinws) -and -not $appWinwsProtected -and (Test-Path -LiteralPath $appWinws)) {
        $settings['winwsPath'] = $appWinws
        if (-not [string]::IsNullOrWhiteSpace([string]$app.binDir)) {
            $settings['binDir'] = [string]$app.binDir
        }
        else {
            $settings['binDir'] = Split-Path -Parent $appWinws
        }
        if (-not [string]::IsNullOrWhiteSpace([string]$app.hostList)) {
            $settings['hostList'] = [string]$app.hostList
        }
    }
}

$sourceWinws = [string]$settings['winwsPath']
$sourceBin = [string]$settings['binDir']
$sourceHostList = [string]$settings['hostList']
$bundleDir = Join-Path $Root 'bundle'
$bundledWinws = Join-Path $bundleDir 'bin\winws.exe'

if ([string]::IsNullOrWhiteSpace($sourceWinws) -and (Test-Path -LiteralPath $bundledWinws)) {
    $settings['winwsPath'] = $bundledWinws
    $settings['binDir'] = Join-Path $bundleDir 'bin'
    $settings['hostList'] = Join-Path $bundleDir 'lists\list-google.txt'
    Write-Host "Using the previously installed bundle at $bundleDir"
}
elseif (-not [string]::IsNullOrWhiteSpace($sourceWinws) -and (Test-Path -LiteralPath $sourceWinws)) {
    $alreadyProtected = $sourceWinws.StartsWith($RootPrefix, [StringComparison]::OrdinalIgnoreCase)

    if ($alreadyProtected) {
        Write-Host "winws bundle is already under $Root."
    }
    else {
        if ([string]::IsNullOrWhiteSpace($sourceBin)) {
            $sourceBin = Split-Path -Parent $sourceWinws
        }

        if (-not (Test-Path -LiteralPath $sourceBin)) {
            Fail "The winws bin folder was not found at '$sourceBin'."
        }

        Write-Host "Copying the winws bundle into $bundleDir ..."
        Remove-Item -Path $bundleDir -Recurse -Force -ErrorAction SilentlyContinue
        New-Item -ItemType Directory -Force -Path (Join-Path $bundleDir 'bin') | Out-Null
        Copy-Item -Path (Join-Path $sourceBin '*') -Destination (Join-Path $bundleDir 'bin') -Recurse -Force

        $hostListName = 'list-google.txt'
        if (-not [string]::IsNullOrWhiteSpace($sourceHostList)) {
            $hostListName = Split-Path -Leaf $sourceHostList
            $listSourceDir = Split-Path -Parent $sourceHostList
            if (-not [string]::IsNullOrWhiteSpace($listSourceDir) -and (Test-Path -LiteralPath $listSourceDir)) {
                New-Item -ItemType Directory -Force -Path (Join-Path $bundleDir 'lists') | Out-Null
                Copy-Item -Path (Join-Path $listSourceDir '*') -Destination (Join-Path $bundleDir 'lists') -Recurse -Force
            }
        }

        if (-not (Test-Path -LiteralPath $bundledWinws)) {
            Fail 'Copying winws.exe into ProgramData failed.'
        }

        $settings['winwsPath'] = $bundledWinws
        $settings['binDir'] = Join-Path $bundleDir 'bin'
        $settings['hostList'] = Join-Path $bundleDir ('lists\' + $hostListName)

        if (-not (Test-Path -LiteralPath $settings['hostList'])) {
            Write-Warning "Copied host list was not found at '$($settings['hostList'])'."
        }
    }
}
elseif (-not [string]::IsNullOrWhiteSpace($sourceWinws)) {
    Write-Warning "winws.exe was not found at '$sourceWinws'; the service will start in 'error' state."
}

$json = $settings | ConvertTo-Json -Depth 4
Set-Content -Path $SettingsPath -Value $json -Encoding UTF8
Write-Host "Wrote $SettingsPath"

# Restrict write access to SYSTEM/Administrators; users only need read/execute.
& icacls.exe $Root /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-32-545:(OI)(CI)RX' | Out-Null
if ($LASTEXITCODE -ne 0) {
    Fail 'icacls failed while hardening the ProgramData root ACL.'
}

# Files created before the ACL change keep their old inherited rights; reset them too.
& icacls.exe $Root /grant:r '*S-1-5-18:F' '*S-1-5-32-544:F' '*S-1-5-32-545:RX' /T /C | Out-Null
if ($LASTEXITCODE -ne 0) {
    Fail 'icacls failed while hardening the existing service files.'
}

# The owner can always rewrite a DACL. Keep ownership with Administrators.
& icacls.exe $Root /setowner '*S-1-5-32-544' /T /C | Out-Null
if ($LASTEXITCODE -ne 0) {
    Fail 'Could not set Administrators as the owner of the service folder.'
}

# icacls can report success without changing the owner (e.g. missing privilege).
# Verify the paths the SYSTEM service will execute/read; otherwise a standard
# user could replace winws.exe and gain SYSTEM.
function Get-OwnerSid([string]$Path) {
    try {
        $owner = (Get-Acl -LiteralPath $Path).Owner
        return (New-Object System.Security.Principal.NTAccount($owner)).Translate([System.Security.Principal.SecurityIdentifier]).Value
    }
    catch {
        return $null
    }
}

$protectedPaths = @(
    $Root,
    $ServiceDir,
    (Join-Path $ServiceDir 'YtUnblock.Service.exe'),
    $SettingsPath,
    [string]$settings['winwsPath'],
    [string]$settings['binDir'],
    [string]$settings['hostList']
)
foreach ($path in $protectedPaths) {
    if ([string]::IsNullOrWhiteSpace($path) -or -not (Test-Path -LiteralPath $path)) {
        continue
    }

    $ownerSid = Get-OwnerSid $path
    if ($ownerSid -notin @('S-1-5-18', 'S-1-5-32-544')) {
        Fail "Refusing to install: '$path' is owned by '$ownerSid', not SYSTEM or Administrators."
    }
}
Write-Host 'ACL hardening verified (owner: SYSTEM/Administrators).'

$exe = Join-Path $ServiceDir 'YtUnblock.Service.exe'
$binPath = '"{0}" --sid {1}' -f $exe, $Sid

Write-Host "Creating service $ServiceName ..."
$output = & sc.exe create $ServiceName binPath= $binPath start= auto obj= LocalSystem DisplayName= $DisplayName 2>&1
if ($LASTEXITCODE -ne 0) {
    Fail ('sc create failed: ' + ($output -join ' '))
}

& sc.exe description $ServiceName 'Keeps the winws DPI bypass running as SYSTEM and restarts it after a crash.' | Out-Null
& sc.exe failure $ServiceName reset= 86400 actions= restart/5000/restart/10000/restart/30000 | Out-Null

Write-Host "Starting $ServiceName ..."

$runningWinws = Get-Process -Name 'winws' -ErrorAction SilentlyContinue
if ($runningWinws) {
    Write-Warning ('winws is already running (PID: ' + (($runningWinws | Select-Object -ExpandProperty Id) -join ', ') + '). The service will report a conflict until it is closed.')
}

& sc.exe start $ServiceName | Out-Null

$deadline = (Get-Date).AddSeconds(40)
$svc = $null
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Milliseconds 500
    $svc = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
    if ($svc -and $svc.Status -eq 'Running') {
        break
    }
}

if (-not $svc -or $svc.Status -ne 'Running') {
    Write-Host ''
    Write-Host 'Service log tail:'
    $log = Get-ChildItem -Path $LogsDir -Filter 'service-*.log' -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if ($log) {
        Get-Content -Path $log.FullName -Tail 20
    }
    Fail "Service did not reach Running. See $LogsDir"
}

Start-Sleep -Seconds 3

Write-Host ''
Write-Host 'Service status:'
& sc.exe query $ServiceName

$winws = Get-Process -Name 'winws' -ErrorAction SilentlyContinue
if ($winws) {
    Write-Host ''
    Write-Host 'winws processes:'
    foreach ($process in $winws) {
        $ownerText = 'unknown'
        try {
            $cim = Get-CimInstance Win32_Process -Filter ("ProcessId=$($process.Id)") -ErrorAction Stop
            $owner = Invoke-CimMethod -InputObject $cim -MethodName GetOwner -ErrorAction Stop
            if ($owner.ReturnValue -eq 0) {
                $ownerText = "$($owner.Domain)\$($owner.User)"
            }
        }
        catch {
            # GetOwner may be denied even for an elevated admin; the PID is still useful.
        }

        Write-Host ("  PID {0}  owner {1}" -f $process.Id, $ownerText)
    }
}
else {
    Write-Warning 'No winws process found. Check service-settings.json and the service log.'
}

Write-Host ''
Write-Host 'Service log tail:'
$log = Get-ChildItem -Path $LogsDir -Filter 'service-*.log' -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending |
    Select-Object -First 1
if ($log) {
    Get-Content -Path $log.FullName -Tail 15
}

Write-Host ''
Write-Host "Installed. Start YtUnblock without administrator rights." -ForegroundColor Green
Write-Host "Service log: $(Join-Path $LogsDir ('service-' + (Get-Date -Format 'yyyyMMdd') + '.log'))"
exit 0
