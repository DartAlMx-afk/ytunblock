$log = Join-Path $env:TEMP 'ytunblock-cleanup-install.log'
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

    Write-Host '=== remove broken 1.0.0 registration ==='
    $packed = '9ECEDB77CF9150C4086B322FB5ECCAA5'
    $keys = @(
        "HKLM:\SOFTWARE\Classes\Installer\Products\$packed",
        'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{77BDECE9-19FC-4C05-80B6-23F25BCEAC5A}'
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

    Write-Host '=== remove leftover folders ==='
    foreach ($d in @('C:\Program Files\YtUnblock','C:\ProgramData\YtUnblock')) {
        if (Test-Path $d) {
            try { Remove-Item -LiteralPath $d -Recurse -Force -ErrorAction Stop; Write-Host ('removed ' + $d) }
            catch { Write-Host ('could not remove ' + $d + ': ' + $_.Exception.Message) }
        }
    }

    Write-Host '=== install 1.1.1 ==='
    $msi = Join-Path $PSScriptRoot '..\installer\dist\YtUnblock-Setup.msi'
    $p = Start-Process msiexec.exe -ArgumentList '/i',"`"$msi`"",'/qn','/l*v',(Join-Path $env:TEMP 'ytunblock-install-111.log') -Wait -PassThru
    Write-Host ('install exit=' + $p.ExitCode)

    Write-Host '=== state ==='
    Write-Host ('program files: ' + (Test-Path 'C:\Program Files\YtUnblock\YtUnblock.exe'))
    if (Test-Path 'C:\Program Files\YtUnblock\YtUnblock.exe') { Write-Host ('version: ' + (Get-Item 'C:\Program Files\YtUnblock\YtUnblock.exe').VersionInfo.FileVersion) }
    Get-Service YtUnblockSvc -ErrorAction SilentlyContinue | Select-Object Name,Status,StartType | Format-Table | Out-String | Out-Host
    if (Test-Path 'C:\Users\Public\Desktop\YtUnblock.lnk') { Write-Host 'desktop shortcut: yes' } else { Write-Host 'desktop shortcut: no' }
}
catch { Write-Host ('FAILED: ' + $_.Exception.Message) }
finally {
    Stop-Transcript | Out-Null
    Write-Host ''
    Write-Host ('Log: ' + $log)
    Read-Host 'Press Enter to close'
}
