param(
    [switch]$SkipBuild,
    [switch]$AudioFocus
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem

# Background playback patch for YouTube 21.46.522
#
# Confirmed screen-off pause path:
#   aszj (BroadcastReceiver inside PlaybackService) registers for
#   android.intent.action.SCREEN_OFF and, when a playback position exists,
#   posts a delayed runnable (180000 ms) -> aspd.run() with cid=9 ->
#   Laszl.aO(false, 18)  == pause with reason 18.
#
# Patch:
#   1) aszj.a()            -> return-void (do not register SCREEN_OFF receiver)
#   2) aspd.run() cid 9    -> return-void (no-op the delayed pause, defense in depth)
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File scripts\android-bg-playback-patch.ps1
#
# Optional switches:
#   -SkipBuild      only patch smali, do not rebuild
#   -AudioFocus     additionally no-op the app audio-focus loss handler (arnz)

$repoRoot = Split-Path -Parent $PSScriptRoot
$work = Join-Path $env:LOCALAPPDATA 'YtUnblock\android\work\21.46.522'
$decoded = Join-Path $work 'decoded-gms'
$apktool = Join-Path $repoRoot 'tools\android\apktool.jar'
$bt = Join-Path $env:LOCALAPPDATA 'Android\Sdk\build-tools\36.0.0'
$ks = Join-Path $repoRoot 'tools\android\ytunblock.keystore'
$pass = (Get-Content (Join-Path $env:LOCALAPPDATA 'YtUnblock\android-keystore.txt') -Raw).Trim()

$utf8 = New-Object System.Text.UTF8Encoding($false)

function Patch-Smali {
    param(
        [string]$Path,
        [string]$Old,
        [string]$New,
        [string]$Marker
    )
    if (-not (Test-Path $Path)) { throw "missing file: $Path" }
    $text = [System.IO.File]::ReadAllText($Path).Replace("`r`n", "`n")
    if ($text.Contains($Marker)) {
        Write-Host "  already patched: $([System.IO.Path]::GetFileName($Path))"
        return
    }
    if (-not $text.Contains($Old)) {
        throw "anchor not found in $Path"
    }
    $text = $text.Replace($Old, $New)
    [System.IO.File]::WriteAllText($Path, $text, $utf8)
    Write-Host "  patched: $([System.IO.Path]::GetFileName($Path))"
}

Write-Host '=== patch decoded-gms ==='

# 1) do not register the SCREEN_OFF receiver at all
$aszj = Join-Path $decoded 'smali_classes2\aszj.smali'
$oldAszj = @'
.method public final a()V
    .locals 3

    .line 1
    iget-object v0, p0, Laszj;->b:Laszl;
'@
$newAszj = @'
.method public final a()V
    .locals 3

    # [bg-playback patch] do not register SCREEN_OFF receiver
    return-void

    .line 1
    iget-object v0, p0, Laszj;->b:Laszl;
'@
Patch-Smali -Path $aszj -Old $oldAszj -New $newAszj -Marker '[bg-playback patch]'

# 2) neutralize the delayed screen-off pause runnable (cid 9)
$aspd = Join-Path $decoded 'smali_classes2\aspd.smali'
$oldAspd = @'
    .line 786
    :pswitch_a
    iget-object p0, p0, Laspd;->a:Ljava/lang/Object;
'@
$newAspd = @'
    .line 786
    :pswitch_a
    # [bg-playback patch] screen-off delayed pause -> no-op
    return-void

    iget-object p0, p0, Laspd;->a:Ljava/lang/Object;
'@
Patch-Smali -Path $aspd -Old $oldAspd -New $newAspd -Marker '[bg-playback patch]'

if ($AudioFocus) {
    # 3) optional: never pause/duck on audio-focus loss
    $arnz = Join-Path $decoded 'smali_classes2\arnz.smali'
    $oldArnz = @'
.method public final onAudioFocusChange(I)V
    .locals 16

    .line 1
    move-object/from16 v0, p0
'@
    $newArnz = @'
.method public final onAudioFocusChange(I)V
    .locals 16

    # [bg-playback patch] ignore audio-focus loss
    return-void

    .line 1
    move-object/from16 v0, p0
'@
    Patch-Smali -Path $arnz -Old $oldArnz -New $newArnz -Marker '[bg-playback patch]'
}

if ($SkipBuild) {
    Write-Host '=== skip build ==='
    exit 0
}

Push-Location $work
try {
    Write-Host '=== rebuild (apktool b) ==='
    java -Xmx4g -jar $apktool b 'decoded-gms' -o 'base-bg-unsigned.apk' 2>&1 | Select-Object -Last 8
    if (-not (Test-Path 'base-bg-unsigned.apk')) { throw 'apktool build failed' }

    Write-Host '=== merge dex into original base.apk ==='
    Copy-Item 'base.apk' 'base-bg-merged.apk' -Force
    $merged = [System.IO.Compression.ZipFile]::Open((Join-Path $work 'base-bg-merged.apk'), 'Update')
    try {
        foreach ($e in @($merged.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })) { $e.Delete() }
        $built = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $work 'base-bg-unsigned.apk'))
        try {
            $newDex = @($built.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })
            Write-Host ('rebuilt dex entries: ' + $newDex.Count)
            foreach ($e in $newDex) {
                $t = $merged.CreateEntry($e.FullName, [System.IO.Compression.CompressionLevel]::Optimal)
                $s = $e.Open(); $d = $t.Open(); $s.CopyTo($d); $d.Dispose(); $s.Dispose()
            }
        } finally { $built.Dispose() }
    } finally { $merged.Dispose() }

    Write-Host '=== align + sign ==='
    & (Join-Path $bt 'zipalign.exe') -p -f 4 'base-bg-merged.apk' 'base-bg-aligned.apk'
    & (Join-Path $bt 'apksigner.bat') sign --ks $ks --ks-pass "pass:$pass" --key-pass "pass:$pass" --out 'base-bg-signed.apk' 'base-bg-aligned.apk' 2>&1 | Select-Object -Last 3

    Write-Host '=== verify ==='
    & (Join-Path $bt 'apksigner.bat') verify --verbose 'base-bg-signed.apk' 2>&1 | Select-Object -First 8

    $zip = [System.IO.Compression.ZipFile]::OpenRead((Join-Path $work 'base-bg-signed.apk'))
    try {
        $dex = @($zip.Entries | Where-Object { $_.FullName -match '^classes\d*\.dex$' })
        $res = @($zip.Entries | Where-Object { $_.FullName -like 'res/*' })
        $arsc = @($zip.Entries | Where-Object { $_.FullName -eq 'resources.arsc' })
        $manifest = @($zip.Entries | Where-Object { $_.FullName -eq 'AndroidManifest.xml' })
        Write-Host ("dex={0} res={1} resources.arsc={2} manifest={3}" -f $dex.Count, $res.Count, $arsc.Count, $manifest.Count)
    } finally { $zip.Dispose() }

    Get-ChildItem 'base-bg-signed.apk' | Select-Object Name, Length, @{n='MB';e={[math]::Round($_.Length/1MB,1)}} | Format-Table -AutoSize
} finally {
    Pop-Location
}
