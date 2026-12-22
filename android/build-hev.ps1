# Build hev-socks5-tunnel (tun2socks) for Android with ndk-build.
param(
  [string[]]$Abis = @('arm64-v8a', 'x86_64', 'armeabi-v7a')
)
#
# ndk-build refuses project paths that contain spaces (and Cyrillic paths can
# break it too), so the sources are mirrored into a space-free temp directory
# and the resulting .so files are copied back into jniLibs.
#
# Prerequisites (already done once, see README):
#   third_party/hev-socks5-tunnel-main/third-part/{yaml,lwip,hev-task-system}
#   third_party/hev-socks5-tunnel-main/src/core            (hev-socks5-core)
# These are git submodules upstream and are not part of the codeload zip.

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$src  = Join-Path $root 'third_party\hev-socks5-tunnel-main'
$out  = Join-Path $root 'YtUnblock\app\src\main\jniLibs'
$tmp  = Join-Path $env:LOCALAPPDATA 'Temp\opencode\hevbuild'
$ndk  = Join-Path $env:LOCALAPPDATA 'Android\Sdk\ndk\27.2.12479018'

$supported = @('arm64-v8a', 'x86_64', 'armeabi-v7a')
foreach ($abi in $Abis) {
    if ($supported -notcontains $abi) {
        throw "Unknown ABI '$abi' (supported: $($supported -join ', '))"
    }
}

if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
Copy-Item "$src\*" $tmp -Recurse -Force

$abiArg = $Abis -join ' '
Push-Location $tmp
try {
    & "$ndk\ndk-build.cmd" `
        NDK_PROJECT_PATH=$tmp `
        APP_BUILD_SCRIPT="$tmp\Android.mk" `
        APP_ABI="$abiArg" `
        APP_PLATFORM=android-26 `
        APP_CFLAGS="-O3 -DANDROID" `
        NDK_OUT="$tmp\obj" `
        NDK_LIBS_OUT="$tmp\libs"
    if ($LASTEXITCODE -ne 0) { throw "ndk-build failed ($LASTEXITCODE)" }
} finally { Pop-Location }

foreach ($abi in $Abis) {
    $dest = Join-Path $out "$abi\libhev-socks5-tunnel.so"
    New-Item -ItemType Directory -Force -Path (Split-Path $dest) | Out-Null
    Copy-Item "$tmp\libs\$abi\libhev-socks5-tunnel.so" $dest -Force
    Write-Host ("OK {0} {1} bytes" -f $abi, (Get-Item $dest).Length)
}
