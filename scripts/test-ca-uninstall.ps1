$log = Join-Path $env:TEMP 'ytunblock-ca-uninstall.log'
Start-Transcript -Path $log -Force | Out-Null
try {
    $ca = 'C:\ProgramData\YtUnblock\setup\service-ca.ps1'
    Write-Host ('CA exists: ' + (Test-Path $ca))
    & powershell -NoProfile -ExecutionPolicy Bypass -File $ca -Action Uninstall -RemoveUserData 0
    Write-Host ('exit=' + $LASTEXITCODE)
}
catch {
    Write-Host ('FAILED: ' + $_.Exception.Message)
    Write-Host ($_ | Out-String)
}
finally {
    Stop-Transcript | Out-Null
    Write-Host ''
    Write-Host ('Log: ' + $log)
    Read-Host 'Press Enter to close'
}
