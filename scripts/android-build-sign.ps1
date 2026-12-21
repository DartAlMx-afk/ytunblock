$ErrorActionPreference = 'Continue'
$repoRoot = Split-Path -Parent $PSScriptRoot
$work = Join-Path $env:LOCALAPPDATA 'YtUnblock\android\work\21.46.522'
$apktool = Join-Path $repoRoot 'tools\android\apktool.jar'
$bt = Join-Path $env:LOCALAPPDATA 'Android\Sdk\build-tools\36.0.0'
$ks = Join-Path $repoRoot 'tools\android\ytunblock.keystore'
$pass = (Get-Content (Join-Path $env:LOCALAPPDATA 'YtUnblock\android-keystore.txt') -Raw).Trim()

Push-Location $work

Write-Host '=== rebuild base ==='
java -Xmx4g -jar $apktool b decoded -o base-unsigned.apk 2>&1 | Select-Object -Last 8
if (-not (Test-Path 'base-unsigned.apk')) { Write-Host 'BUILD FAILED'; Pop-Location; exit 1 }

Write-Host '=== align and sign base ==='
& (Join-Path $bt 'zipalign.exe') -p -f 4 base-unsigned.apk base-aligned.apk
& (Join-Path $bt 'apksigner.bat') sign --ks $ks --ks-pass "pass:$pass" --key-pass "pass:$pass" --out base-signed.apk base-aligned.apk 2>&1 | Select-Object -Last 4

Write-Host '=== sign splits ==='
foreach ($s in @('split_config.arm64_v8a','split_config.ru','split_config.xxxhdpi')) {
    & (Join-Path $bt 'zipalign.exe') -p -f 4 "$s.apk" "$s-aligned.apk"
    & (Join-Path $bt 'apksigner.bat') sign --ks $ks --ks-pass "pass:$pass" --key-pass "pass:$pass" --out "$s-signed.apk" "$s-aligned.apk" 2>&1 | Select-Object -Last 2
}

Write-Host '=== verify ==='
& (Join-Path $bt 'apksigner.bat') verify --print-certs base-signed.apk 2>&1 | Select-Object -First 4
Get-ChildItem *-signed.apk | Select-Object Name,@{n='MB';e={[math]::Round($_.Length/1MB,1)}} | Format-Table -AutoSize
Pop-Location
