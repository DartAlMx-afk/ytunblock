$log = Join-Path $env:TEMP 'ytunblock-killtest.log'
Start-Transcript -Path $log -Force | Out-Null
try {
    $p = Get-CimInstance Win32_Process -Filter "Name='winws.exe'"
    if (-not $p) { Write-Host "NO_WINWS"; return }
    $o = Invoke-CimMethod -InputObject $p -MethodName GetOwner
    Write-Host ("owner=" + $o.Domain + "\" + $o.User)
    Write-Host ("pid_before=" + $p.ProcessId)

    Stop-Process -Id $p.ProcessId -Force
    Write-Host "killed"

    $newPid = 0
    for ($i = 0; $i -lt 20; $i++) {
        Start-Sleep -Milliseconds 500
        $q = Get-Process winws -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($q -and $q.Id -ne $p.ProcessId) { $newPid = $q.Id; break }
    }
    Write-Host ("pid_after=" + $newPid)
    if ($newPid -ne 0) {
        $q = Get-CimInstance Win32_Process -Filter "ProcessId=$newPid"
        $o2 = Invoke-CimMethod -InputObject $q -MethodName GetOwner
        Write-Host ("owner_after=" + $o2.Domain + "\" + $o2.User)
        Write-Host "WATCHDOG_OK"
    } else {
        Write-Host "WATCHDOG_FAILED"
    }
}
catch { Write-Host ("FAILED: " + $_.Exception.Message) }
finally {
    Stop-Transcript | Out-Null
    Write-Host ""
    Write-Host ("Log: " + $log)
    Read-Host "Press Enter to close"
}
