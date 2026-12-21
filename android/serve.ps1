<#
.SYNOPSIS
    Starts the local YtUnblock APK server from the repository root.

.DESCRIPTION
    Serves the mobile download page, the newest APK from android\dist and
    update.json for the in-app updater. The server listens on 0.0.0.0.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\android\serve.ps1
    powershell -ExecutionPolicy Bypass -File .\android\serve.ps1 -Port 8081
#>
[CmdletBinding()]
param(
    [ValidateRange(1, 65535)]
    [int]$Port = 8080
)

$ErrorActionPreference = 'Stop'

# Node writes UTF-8. On Windows PowerShell 5.1 switch the console to UTF-8 so
# Russian server messages are not turned into mojibake. Safe to skip if redirected.
try { [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false) } catch { }
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)

# This script lives in <repo>\android, so the repository root is one level up.
# Resolve paths from the script location so it works from any current directory.
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = Split-Path -Parent $scriptDir
$server = Join-Path $root 'android\server\server.mjs'

if (-not (Test-Path -LiteralPath $server)) {
    Write-Error "Не найден файл сервера: $server"
    exit 1
}

if (-not (Get-Command node -ErrorAction SilentlyContinue)) {
    Write-Error 'Node.js не найден в PATH. Установите Node.js (проверено на v24) и повторите запуск.'
    exit 1
}

# Адрес ПК в локальной сети: LAN_IP из окружения имеет приоритет, иначе ищем
# подходящий IPv4 автоматически. Запасной вариант 192.168.1.100 — замените на
# IP вашего ПК, если автоопределение не сработало.
function Get-LanIPv4 {
    $candidates = @()
    try {
        foreach ($ni in [System.Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) {
            if ($ni.OperationalStatus -ne [System.Net.NetworkInformation.OperationalStatus]::Up) { continue }
            if ($ni.NetworkInterfaceType -eq [System.Net.NetworkInformation.NetworkInterfaceType]::Loopback) { continue }
            foreach ($ua in $ni.GetIPProperties().UnicastAddresses) {
                $addr = $ua.Address
                if ($addr.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork) { continue }
                $ip = $addr.ToString()
                if ($ip.StartsWith('169.254.')) { continue }
                $candidates += $ip
            }
        }
    } catch { }
    $pick = $candidates | Where-Object { $_ -like '192.168.*' } | Select-Object -First 1
    if (-not $pick) { $pick = $candidates | Where-Object { $_ -like '10.*' } | Select-Object -First 1 }
    if (-not $pick) { $pick = $candidates | Where-Object { $_ -like '172.1[6-9].*' -or $_ -like '172.2[0-9].*' -or $_ -like '172.3[01].*' } | Select-Object -First 1 }
    if (-not $pick) { $pick = $candidates | Select-Object -First 1 }
    if ($pick) { return $pick }
    return '192.168.1.100'
}

if ($env:LAN_IP -and $env:LAN_IP.Trim()) {
    $lanHost = $env:LAN_IP.Trim()
} else {
    $lanHost = Get-LanIPv4
}

$env:PORT = [string]$Port
if (-not $env:LAN_IP) { $env:LAN_IP = $lanHost }

Write-Host ''
Write-Host 'YtUnblock — локальный сервер APK'
Write-Host ("  Телефон (та же Wi-Fi): http://{0}:{1}/" -f $lanHost, $Port)
Write-Host ("  Этот компьютер:        http://127.0.0.1:{0}/" -f $Port)
Write-Host '  Брандмауэр Windows: если телефон не открывает страницу, разрешите'
Write-Host '  Node.js в брандмауэре для частной сети (Private).'
Write-Host '  Остановить: Ctrl+C'
Write-Host ''

Push-Location -LiteralPath $root
try {
    & node $server
    $exitCode = $LASTEXITCODE
} finally {
    Pop-Location
}

exit $exitCode
