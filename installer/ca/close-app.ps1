<#
    Closes a running YtUnblock before MSI replaces or removes its files (BUG-41).

    Called three times from the package:

      * immediate, before InstallValidate/RemoveExistingProducts (upgrade only,
        runs before the old package is removed and before elevation);
      * deferred as LocalSystem before InstallFiles (silent installs, repair);
      * deferred as LocalSystem before RemoveFiles (uninstall).

      1. send WM_CLOSE (CloseMainWindow) and give the app 5 seconds to save
         settings and exit;
      2. if it is still alive, terminate it with taskkill;
      3. append the outcome to install-*.log. The immediate upgrade call runs
         before elevation, so ProgramData may be read-only: fall back to
         %LOCALAPPDATA%\YtUnblock\logs and then %TEMP%.

    The script is embedded in the MSI as an -EncodedCommand payload: an
    upgraded machine only has the previous version's setup folder, so the
    package cannot rely on an installed copy of this file.
#>
$ErrorActionPreference = 'SilentlyContinue'

$LogCandidates = @(
    (Join-Path $env:ProgramData 'YtUnblock\logs'),
    (Join-Path $env:LOCALAPPDATA 'YtUnblock\logs'),
    $env:TEMP
)

function Write-CloseLog([string]$Message) {
    $line = '{0} [CloseApp] {1}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $Message
    foreach ($dir in $LogCandidates) {
        if ([string]::IsNullOrWhiteSpace($dir)) {
            continue
        }

        try {
            New-Item -ItemType Directory -Force -Path $dir -ErrorAction Stop | Out-Null
            $file = Join-Path $dir ('install-' + (Get-Date -Format 'yyyyMMdd') + '.log')
            Add-Content -LiteralPath $file -Value $line -Encoding UTF8 -ErrorAction Stop
            return
        }
        catch {
            # Try the next writable location.
        }
    }
}

$processes = @(Get-Process -Name 'YtUnblock' -ErrorAction SilentlyContinue)
if ($processes.Count -eq 0) {
    Write-CloseLog 'YtUnblock.exe is not running at the close step (already closed by the installer, or was not started)'
    exit 0
}

$ids = ($processes | ForEach-Object { $_.Id }) -join ', '
Write-CloseLog ('closing YtUnblock.exe (PID ' + $ids + ') with WM_CLOSE, 5 s timeout')

foreach ($process in $processes) {
    $null = $process.CloseMainWindow()
}

$deadline = (Get-Date).AddSeconds(5)
while ((Get-Date) -lt $deadline) {
    if (@(Get-Process -Name 'YtUnblock' -ErrorAction SilentlyContinue).Count -eq 0) {
        break
    }

    Start-Sleep -Milliseconds 250
}

$remaining = @(Get-Process -Name 'YtUnblock' -ErrorAction SilentlyContinue)
if ($remaining.Count -eq 0) {
    Write-CloseLog 'YtUnblock.exe was closed by the installer after WM_CLOSE'
    exit 0
}

$leftIds = ($remaining | ForEach-Object { $_.Id }) -join ', '
Write-CloseLog ('YtUnblock.exe did not exit in 5 s (PID ' + $leftIds + '), terminating with taskkill')
& taskkill.exe /IM YtUnblock.exe /F | Out-Null
Start-Sleep -Milliseconds 800

if (@(Get-Process -Name 'YtUnblock' -ErrorAction SilentlyContinue).Count -gt 0) {
    Write-CloseLog 'WARNING: YtUnblock.exe is still running after taskkill'
    exit 1
}

Write-CloseLog 'YtUnblock.exe was terminated by the installer after the 5 s timeout'
exit 0
