$ErrorActionPreference = 'Continue'
$repoRoot = Split-Path -Parent $PSScriptRoot
$work = Join-Path $env:LOCALAPPDATA 'YtUnblock\android\work\21.46.522'
$apktool = Join-Path $repoRoot 'tools\android\apktool.jar'
$bt = Join-Path $env:LOCALAPPDATA 'Android\Sdk\build-tools\36.0.0'
$ks = Join-Path $repoRoot 'tools\android\ytunblock.keystore'
$pass = (Get-Content (Join-Path $env:LOCALAPPDATA 'YtUnblock\android-keystore.txt') -Raw).Trim()

Push-Location $work

Write-Host '=== copy decoded tree ==='
if (Test-Path 'decoded-gms') { Remove-Item 'decoded-gms' -Recurse -Force }
robocopy 'decoded-r' 'decoded-gms' /E /NFL /NDL /NJH /NJS /NP | Out-Null

Write-Host '=== replace gms package references ==='
Push-Location 'decoded-gms'
$files = cmd /c 'findstr /s /m /c:"com.google.android.gms" *.smali' 2>&1
$changed = 0
foreach ($f in $files) {
    $p = Join-Path (Get-Location) $f
    if (-not (Test-Path $p)) { continue }
    $text = [System.IO.File]::ReadAllText($p)
    if ($text.Contains('com.google.android.gms')) {
        $new = $text.Replace('com.google.android.gms', 'app.revanced.android.gms')
        [System.IO.File]::WriteAllText($p, $new, (New-Object System.Text.UTF8Encoding($false)))
        $changed++
    }
}
Pop-Location
Write-Host ('files changed: ' + $changed)

Write-Host '=== rebuild ==='
java -Xmx4g -jar $apktool b 'decoded-gms' -o 'base-gms-unsigned.apk' 2>&1 | Select-Object -Last 5

Write-Host '=== merge dex into original ==='
Add-Type -AssemblyName System.IO.Compression.FileSystem
Copy-Item 'base.apk' 'base-gms-merged.apk' -Force
$merged = [System.IO.Compression.ZipFile]::Open((Join-Path $work 'base-gms-merged.apk'), 'Update')
try {
    foreach ($e in @($merged.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })) { $e.Delete() }
    $built = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $work 'base-gms-unsigned.apk'))
    try {
        foreach ($e in @($built.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })) {
            $t = $merged.CreateEntry($e.FullName, [System.IO.Compression.CompressionLevel]::Optimal)
            $s = $e.Open(); $d = $t.Open(); $s.CopyTo($d); $d.Dispose(); $s.Dispose()
        }
    } finally { $built.Dispose() }
} finally { $merged.Dispose() }

Write-Host '=== align and sign ==='
& (Join-Path $bt 'zipalign.exe') -p -f 4 'base-gms-merged.apk' 'base-gms-aligned.apk'
& (Join-Path $bt 'apksigner.bat') sign --ks $ks --ks-pass "pass:$pass" --key-pass "pass:$pass" --out 'base-gms-signed.apk' 'base-gms-aligned.apk' 2>&1 | Select-Object -Last 3

Get-ChildItem 'base-gms-signed.apk' | Select-Object Name,@{n='MB';e={[math]::Round($_.Length/1MB,1)}} | Format-Table -AutoSize
Pop-Location
