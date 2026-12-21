$ErrorActionPreference = 'Continue'
$repoRoot = Split-Path -Parent $PSScriptRoot
$work = Join-Path $env:LOCALAPPDATA 'YtUnblock\android\work\21.46.522'
$apktool = Join-Path $repoRoot 'tools\android\apktool.jar'
$bt = Join-Path $env:LOCALAPPDATA 'Android\Sdk\build-tools\36.0.0'
$ks = Join-Path $repoRoot 'tools\android\ytunblock.keystore'
$pass = (Get-Content (Join-Path $env:LOCALAPPDATA 'YtUnblock\android-keystore.txt') -Raw).Trim()

Push-Location $work

if (Test-Path 'decoded-gms') { Remove-Item 'decoded-gms' -Recurse -Force }
robocopy 'decoded-r' 'decoded-gms' /E /NFL /NDL /NJH /NJS /NP | Out-Null

Write-Host '=== replace all gms references ==='
$root = Join-Path $work 'decoded-gms'
$old = 'com.google.android.gms'
$new = 'app.revanced.android.gms'
$utf8 = New-Object System.Text.UTF8Encoding($false)
$changed = 0
$scanned = 0
foreach ($f in [System.IO.Directory]::EnumerateFiles($root, '*.smali', [System.IO.SearchOption]::AllDirectories)) {
    $scanned++
    $text = [System.IO.File]::ReadAllText($f)
    if ($text.Contains($old)) {
        [System.IO.File]::WriteAllText($f, $text.Replace($old, $new), $utf8)
        $changed++
    }
}
Write-Host ("scanned=$scanned changed=$changed")

Write-Host '=== rebuild ==='
java -Xmx4g -jar $apktool b 'decoded-gms' -o 'base-gms2-unsigned.apk' 2>&1 | Select-Object -Last 5

Write-Host '=== merge dex ==='
Add-Type -AssemblyName System.IO.Compression.FileSystem
Copy-Item 'base.apk' 'base-gms2-merged.apk' -Force
$merged = [System.IO.Compression.ZipFile]::Open((Join-Path $work 'base-gms2-merged.apk'), 'Update')
try {
    foreach ($e in @($merged.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })) { $e.Delete() }
    $built = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $work 'base-gms2-unsigned.apk'))
    try {
        foreach ($e in @($built.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })) {
            $t = $merged.CreateEntry($e.FullName, [System.IO.Compression.CompressionLevel]::Optimal)
            $s = $e.Open(); $d = $t.Open(); $s.CopyTo($d); $d.Dispose(); $s.Dispose()
        }
    } finally { $built.Dispose() }
} finally { $merged.Dispose() }

Write-Host '=== sign ==='
& (Join-Path $bt 'zipalign.exe') -p -f 4 'base-gms2-merged.apk' 'base-gms2-aligned.apk'
& (Join-Path $bt 'apksigner.bat') sign --ks $ks --ks-pass "pass:$pass" --key-pass "pass:$pass" --out 'base-gms2-signed.apk' 'base-gms2-aligned.apk' 2>&1 | Select-Object -Last 3
Get-ChildItem 'base-gms2-signed.apk' | Select-Object Name,@{n='MB';e={[math]::Round($_.Length/1MB,1)}} | Format-Table -AutoSize

Pop-Location
