$log = Join-Path $env:TEMP 'ytunblock-uninstall.log'
Start-Transcript -Path $log -Force | Out-Null
try {
    Write-Host '=== stop app ==='
    Get-Process YtUnblock -ErrorAction SilentlyContinue | Stop-Process -Force
    Start-Sleep -Seconds 2

    Write-Host '=== stop and delete service ==='
    & sc.exe stop YtUnblockSvc | Out-Host
    Start-Sleep -Seconds 2
    & sc.exe delete YtUnblockSvc | Out-Host
    Start-Sleep -Seconds 2

    Write-Host '=== uninstall 1.0.0 ==='
    $p = Start-Process msiexec.exe -ArgumentList '/x','{77BDECE9-19FC-4C05-80B6-23F25BCEAC5A}','/qn','/l*v',(Join-Path $env:TEMP 'ytunblock-remove-msi.log') -Wait -PassThru
    Write-Host ('uninstall exit=' + $p.ExitCode)

    Write-Host '=== state ==='
    Write-Host ('program files exists: ' + (Test-Path 'C:\Program Files\YtUnblock'))
    & sc.exe query YtUnblockSvc | Out-Host
}
catch { Write-Host ('FAILED: ' + $_.Exception.Message) }
finally {
    Stop-Transcript | Out-Null
    Write-Host ''
    Write-Host ('Log: ' + $log)
    Read-Host 'Press Enter to close'
}
