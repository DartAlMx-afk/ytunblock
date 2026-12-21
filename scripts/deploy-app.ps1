$log = Join-Path $env:TEMP 'ytunblock-deploy-app.log'
Start-Transcript -Path $log -Force | Out-Null
try {
    Write-Host '=== stop app ==='
    Get-Process YtUnblock -ErrorAction SilentlyContinue | Stop-Process -Force
    Start-Sleep -Seconds 2

    Write-Host '=== copy app files ==='
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $src = Join-Path $repoRoot 'src\YtUnblock.App\bin\Release\net10.0-windows'
    $dst = 'C:\Program Files\YtUnblock'
    Copy-Item -Path (Join-Path $src '*') -Destination $dst -Recurse -Force
    Write-Host 'copied'

    Write-Host '=== version ==='
    (Get-Item (Join-Path $dst 'YtUnblock.exe')).VersionInfo.FileVersion | Out-Host
    Write-Host ('exe modified: ' + (Get-Item (Join-Path $dst 'YtUnblock.exe')).LastWriteTime)

    Write-Host '=== start app ==='
    Start-Process (Join-Path $dst 'YtUnblock.exe')
    Start-Sleep -Seconds 8
    Get-Process YtUnblock -ErrorAction SilentlyContinue | Select-Object Id,StartTime | Format-Table | Out-String | Out-Host
}
catch { Write-Host ('FAILED: ' + $_.Exception.Message) }
finally {
    Stop-Transcript | Out-Null
    Write-Host ''
    Write-Host ('Log: ' + $log)
    Read-Host 'Press Enter to close'
}
