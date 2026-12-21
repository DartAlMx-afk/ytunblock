$log = Join-Path $env:TEMP 'ytunblock-force-112.log'
Start-Transcript -Path $log -Force | Out-Null
try {
    Write-Host '=== stop app/service ==='
    Get-Process YtUnblock -ErrorAction SilentlyContinue | Stop-Process -Force
    if (Get-Service YtUnblockSvc -ErrorAction SilentlyContinue) {
        & sc.exe stop YtUnblockSvc | Out-Host
        Start-Sleep -Seconds 2
        & sc.exe delete YtUnblockSvc | Out-Host
    }
    Start-Sleep -Seconds 1

    Write-Host '=== remove 1.1.1 registration ==='
    $packed = '25E9A130BCAE1FF4FA9403C55B1ACCDD'
    $keys = @(
        "HKLM:\SOFTWARE\Classes\Installer\Products\$packed",
        'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{031A9E52-EACB-4FF1-AF49-305CB5A1CCDD}'
    )
    Get-ChildItem 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Installer\UserData' -ErrorAction SilentlyContinue | ForEach-Object {
        $k = Join-Path $_.PSPath "Products\$packed"
        if (Test-Path $k) { $keys += $k }
    }
    foreach ($k in $keys) {
        if (Test-Path $k) {
            try { Remove-Item -LiteralPath $k -Recurse -Force -ErrorAction Stop; Write-Host ('removed ' + $k) }
            catch { Write-Host ('could not remove ' + $k + ': ' + $_.Exception.Message) }
        } else { Write-Host ('absent ' + $k) }
    }

    Write-Host '=== remove leftovers ==='
    foreach ($d in @('C:\Program Files\YtUnblock','C:\ProgramData\YtUnblock')) {
        if (Test-Path $d) {
            try { Remove-Item -LiteralPath $d -Recurse -Force -ErrorAction Stop; Write-Host ('removed ' + $d) }
            catch { Write-Host ('could not remove ' + $d + ': ' + $_.Exception.Message) }
        }
    }

    Write-Host '=== install 1.1.2 ==='
    $msi = Join-Path $PSScriptRoot '..\installer\dist\YtUnblock-Setup.msi'
    $p = Start-Process msiexec.exe -ArgumentList '/i',"`"$msi`"",'/qn','/l*v',(Join-Path $env:TEMP 'ytunblock-install-112-quiet.log') -Wait -PassThru
    Write-Host ('install exit=' + $p.ExitCode)

    Write-Host '=== state ==='
    if (Test-Path 'C:\Program Files\YtUnblock\YtUnblock.exe') { Write-Host ('version: ' + (Get-Item 'C:\Program Files\YtUnblock\YtUnblock.exe').VersionInfo.FileVersion) }
    Get-Service YtUnblockSvc -ErrorAction SilentlyContinue | Select-Object Name,Status,StartType | Format-Table | Out-String | Out-Host
}
catch { Write-Host ('FAILED: ' + $_.Exception.Message) }
finally {
    Stop-Transcript | Out-Null
    Write-Host ''
    Write-Host ('Log: ' + $log)
    Read-Host 'Press Enter to close'
}
