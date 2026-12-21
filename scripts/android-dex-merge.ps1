$ErrorActionPreference = 'Continue'
Add-Type -AssemblyName System.IO.Compression.FileSystem

$repoRoot = Split-Path -Parent $PSScriptRoot
$work = Join-Path $env:LOCALAPPDATA 'YtUnblock\android\work\21.46.522'
$bt = Join-Path $env:LOCALAPPDATA 'Android\Sdk\build-tools\36.0.0'
$ks = Join-Path $repoRoot 'tools\android\ytunblock.keystore'
$pass = (Get-Content (Join-Path $env:LOCALAPPDATA 'YtUnblock\android-keystore.txt') -Raw).Trim()
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'

Push-Location $work

Write-Host '=== merge dex into original apk ==='
Copy-Item 'base.apk' 'base-merged.apk' -Force

$merged = [System.IO.Compression.ZipFile]::Open((Join-Path $work 'base-merged.apk'), 'Update')
try {
    $dexEntries = @($merged.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })
    Write-Host ('original dex entries: ' + $dexEntries.Count)
    foreach ($e in $dexEntries) { $e.Delete() }

    $built = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $work 'base-r-unsigned.apk'))
    try {
        $newDex = @($built.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })
        Write-Host ('rebuilt dex entries: ' + $newDex.Count)
        foreach ($e in $newDex) {
            $target = $merged.CreateEntry($e.FullName, [System.IO.Compression.CompressionLevel]::Optimal)
            $src = $e.Open()
            $dst = $target.Open()
            $src.CopyTo($dst)
            $dst.Dispose(); $src.Dispose()
            Write-Host ('  replaced ' + $e.FullName)
        }
    }
    finally { $built.Dispose() }
}
finally { $merged.Dispose() }

Write-Host '=== align and sign ==='
& (Join-Path $bt 'zipalign.exe') -p -f 4 'base-merged.apk' 'base-merged-aligned.apk'
& (Join-Path $bt 'apksigner.bat') sign --ks $ks --ks-pass "pass:$pass" --key-pass "pass:$pass" --out 'base-merged-signed.apk' 'base-merged-aligned.apk' 2>&1 | Select-Object -Last 3

Write-Host '=== reinstall ==='
& $adb install-multiple --no-incremental -r 'base-merged-signed.apk' 'split_config.arm64_v8a-signed.apk' 'split_config.ru-signed.apk' 'split_config.xxxhdpi-signed.apk' 2>&1 | Select-Object -Last 3

Write-Host '=== launch ==='
& $adb logcat -c | Out-Null
& $adb shell monkey -p com.google.android.youtube -c android.intent.category.LAUNCHER 1 2>&1 | Select-Object -Last 1
Start-Sleep -Seconds 12
& $adb shell dumpsys activity activities 2>&1 | Select-String 'topResumedActivity' | Select-Object -First 1
Write-Host '=== crash ==='
& $adb logcat -d -b crash 2>&1 | Select-String 'FATAL EXCEPTION|NotFoundException|Caused by' | Select-Object -First 8 | ForEach-Object { $_.Line }

Pop-Location
