$log = Join-Path $env:TEMP 'ytunblock-install.log'
Start-Transcript -Path $log -Force | Out-Null
try {
    Write-Host "=== YtUnblock service installer ==="
    Write-Host "Running: $PSScriptRoot\install-service.ps1"
    & (Join-Path $PSScriptRoot 'install-service.ps1')
    Write-Host ("=== exit code: " + $LASTEXITCODE)
}
catch {
    Write-Host ("=== FAILED: " + $_.Exception.Message)
    Write-Host ($_ | Out-String)
}
finally {
    Stop-Transcript | Out-Null
    Write-Host ""
    Write-Host ("Log saved to: " + $log)
    Read-Host "Press Enter to close"
}
