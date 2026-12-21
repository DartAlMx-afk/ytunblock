[CmdletBinding()]
param(
    [switch]$RemoveLogs,
    [switch]$KeepLogs,
    [switch]$KeepSettings,
    [switch]$KeepBundle
)

$ErrorActionPreference = 'Stop'

$ServiceName = 'YtUnblockSvc'
$Root = Join-Path $env:ProgramData 'YtUnblock'
$ServiceDir = Join-Path $Root 'service'
$BundleDir = Join-Path $Root 'bundle'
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

$existing = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
if ($existing) {
    Write-Host "Stopping $ServiceName ..."
    & sc.exe stop $ServiceName | Out-Null

    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        $svc = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
        if (-not $svc -or $svc.Status -eq 'Stopped') {
            break
        }
        Start-Sleep -Milliseconds 500
    }

    Write-Host "Deleting $ServiceName ..."
    & sc.exe delete $ServiceName | Out-Null

    $deadline = (Get-Date).AddSeconds(20)
    while ((Get-Date) -lt $deadline) {
        if (-not (Get-Service -Name $ServiceName -ErrorAction SilentlyContinue)) {
            break
        }
        Start-Sleep -Milliseconds 500
    }

    if (Get-Service -Name $ServiceName -ErrorAction SilentlyContinue) {
        Fail 'The service is still marked for deletion. Reboot or close the Services console and retry.'
    }

    Write-Host "Service $ServiceName removed."
}
else {
    Write-Host "Service $ServiceName is not installed."
}

$winws = Get-Process -Name 'winws' -ErrorAction SilentlyContinue
if ($winws) {
    Write-Warning ('winws is still running (PID: ' + (($winws | Select-Object -ExpandProperty Id) -join ', ') + '). The service only stops the process it owned; close it manually if it was yours.')
}

if (Test-Path $ServiceDir) {
    Write-Host "Removing $ServiceDir ..."
    Remove-Item -Path $ServiceDir -Recurse -Force
}

if ((Test-Path $BundleDir) -and -not $KeepBundle) {
    Write-Host "Removing $BundleDir ..."
    Remove-Item -Path $BundleDir -Recurse -Force
}

if ((Test-Path $SettingsPath) -and -not $KeepSettings) {
    Remove-Item -Path $SettingsPath -Force
    Write-Host "Removed $SettingsPath"
}

# Logs are removed by default on uninstall; -KeepLogs preserves them and
# -RemoveLogs stays accepted for backwards compatibility.
if (-not $KeepLogs -and (Test-Path $LogsDir)) {
    Remove-Item -Path $LogsDir -Recurse -Force
    Write-Host "Removed $LogsDir"
}

if (Test-Path $Root) {
    $remaining = Get-ChildItem -Path $Root -Force -ErrorAction SilentlyContinue
    if (-not $remaining) {
        Remove-Item -Path $Root -Force
        Write-Host "Removed empty $Root"
    }
    else {
        Write-Host "Kept under ${Root}:"
        $remaining | Select-Object -ExpandProperty Name
    }
}

Write-Host ''
Write-Host 'Uninstalled. No system DNS, hosts or registry settings were changed.' -ForegroundColor Green
exit 0
