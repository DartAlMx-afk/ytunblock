$ErrorActionPreference = 'Continue'
$adb = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe'
$dir = Join-Path $PSScriptRoot '..\android\dist\YouTube-21.46.522-patched'
$dir = (Resolve-Path $dir).Path

Write-Host '=== device ==='
& $adb devices

Write-Host '=== uninstall current YouTube ==='
& $adb uninstall com.google.android.youtube

Write-Host '=== install patched build ==='
Push-Location $dir
& $adb install-multiple --no-incremental 'base.apk' 'split_config.arm64_v8a.apk' 'split_config.ru.apk' 'split_config.xxxhdpi.apk'
Pop-Location

Write-Host '=== verify ==='
& $adb shell dumpsys package com.google.android.youtube | Select-String 'versionName=' | Select-Object -First 1

Write-Host '=== launch ==='
& $adb shell monkey -p com.google.android.youtube -c android.intent.category.LAUNCHER 1
Start-Sleep -Seconds 10
& $adb shell dumpsys activity activities | Select-String 'topResumedActivity' | Select-Object -First 1

Write-Host '=== crash buffer ==='
& $adb logcat -d -b crash | Select-String 'FATAL EXCEPTION|SecurityException|not allowed' | Select-Object -Last 6
