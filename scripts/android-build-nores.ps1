$ErrorActionPreference = 'Continue'
$repoRoot = Split-Path -Parent $PSScriptRoot
$work = Join-Path $env:LOCALAPPDATA 'YtUnblock\android\work\21.46.522'
$apktool = Join-Path $repoRoot 'tools\android\apktool.jar'
$bt = Join-Path $env:LOCALAPPDATA 'Android\Sdk\build-tools\36.0.0'
$ks = Join-Path $repoRoot 'tools\android\ytunblock.keystore'
$pass = (Get-Content (Join-Path $env:LOCALAPPDATA 'YtUnblock\android-keystore.txt') -Raw).Trim()
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'

Push-Location $work

Write-Host '=== decode without resources ==='
java -Xmx4g -jar $apktool d -r -f base.apk -o decoded-r 2>&1 | Select-Object -Last 6

Write-Host '=== rebuild ==='
java -Xmx4g -jar $apktool b decoded-r -o base-r-unsigned.apk 2>&1 | Select-Object -Last 6
if (-not (Test-Path 'base-r-unsigned.apk')) { Write-Host 'BUILD FAILED'; Pop-Location; exit 1 }

Write-Host '=== sign ==='
& (Join-Path $bt 'zipalign.exe') -p -f 4 base-r-unsigned.apk base-r-aligned.apk
& (Join-Path $bt 'apksigner.bat') sign --ks $ks --ks-pass "pass:$pass" --key-pass "pass:$pass" --out base-r-signed.apk base-r-aligned.apk 2>&1 | Select-Object -Last 3

Write-Host '=== reinstall ==='
& $adb install-multiple --no-incremental -r 'base-r-signed.apk' 'split_config.arm64_v8a-signed.apk' 'split_config.ru-signed.apk' 'split_config.xxxhdpi-signed.apk' 2>&1

Write-Host '=== launch ==='
& $adb logcat -c | Out-Null
& $adb shell monkey -p com.google.android.youtube -c android.intent.category.LAUNCHER 1 2>&1 | Select-Object -Last 1
Start-Sleep -Seconds 10
& $adb shell dumpsys activity activities 2>&1 | Select-String 'topResumedActivity' | Select-Object -First 1
Write-Host '=== crash ==='
& $adb logcat -d -b crash 2>&1 | Select-String 'FATAL EXCEPTION|UnsupportedOperation|Caused by' | Select-Object -First 6 | ForEach-Object { $_.Line }

Pop-Location
