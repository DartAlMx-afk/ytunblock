$log = Join-Path $env:TEMP 'ytunblock-deploy-service.log'
Start-Transcript -Path $log -Force | Out-Null
try {
    Write-Host '=== stop app and service ==='
    Get-Process YtUnblock -ErrorAction SilentlyContinue | Stop-Process -Force
    if (Get-Service YtUnblockSvc -ErrorAction SilentlyContinue) {
        Stop-Service YtUnblockSvc -Force
        Start-Sleep -Seconds 2
    }

    Write-Host '=== copy service binaries ==='
    $repoRoot = Split-Path -Parent $PSScriptRoot
    $src = Join-Path $repoRoot 'src\YtUnblock.Service\bin\Release\net10.0-windows'
    $dst = Join-Path $env:ProgramData 'YtUnblock\service'
    New-Item -ItemType Directory -Force -Path $dst | Out-Null
    foreach ($f in @('YtUnblock.Service.exe','YtUnblock.Service.dll','YtUnblock.Service.deps.json','YtUnblock.Service.runtimeconfig.json','System.ServiceProcess.ServiceController.dll','System.Diagnostics.EventLog.dll')) {
        Copy-Item -LiteralPath (Join-Path $src $f) -Destination (Join-Path $dst $f) -Force
        Write-Host ('copied ' + $f)
    }

    Write-Host '=== start service ==='
    Start-Service YtUnblockSvc
    Start-Sleep -Seconds 3
    Get-Service YtUnblockSvc | Select-Object Name,Status,StartType | Format-Table | Out-String | Out-Host
}
catch { Write-Host ('FAILED: ' + $_.Exception.Message) }
finally {
    Stop-Transcript | Out-Null
    Write-Host ''
    Write-Host ('Log: ' + $log)
    Read-Host 'Press Enter to close'
}
