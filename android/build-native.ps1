# Build ciadpi (byedpi) for Android ABIs with the NDK clang driver.
param(
  [string[]]$Abis = @('arm64-v8a', 'x86_64', 'armeabi-v7a')
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$src  = Join-Path $root 'third_party\byedpi-main'
$out  = Join-Path $root 'YtUnblock\app\src\main\jniLibs'
$ndk  = Join-Path $env:LOCALAPPDATA 'Android\Sdk\ndk\27.2.12479018'
$clang = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
$strip = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe'

$sources = @('packets.c','main.c','conev.c','proxy.c','desync.c','mpool.c','extend.c')

$targets = [ordered]@{
  'arm64-v8a'   = 'aarch64-linux-android26'
  'x86_64'      = 'x86_64-linux-android26'
  'armeabi-v7a' = 'armv7a-linux-androideabi26'
}

foreach ($abi in $Abis) {
  if (-not $targets.Contains($abi)) {
    throw "Unknown ABI '$abi' (supported: $($targets.Keys -join ', '))"
  }
  $triple = $targets[$abi]
  $dest = Join-Path $out "$abi\libciadpi.so"
  New-Item -ItemType Directory -Force -Path (Split-Path $dest) | Out-Null
  $clangArgs = @()
  $clangArgs += "--target=$triple"
  if ($abi -eq 'armeabi-v7a') {
    $clangArgs += '-march=armv7-a'; $clangArgs += '-mfloat-abi=softfp'; $clangArgs += '-mfpu=neon'
  }
  $clangArgs += '-std=c99'; $clangArgs += '-O2'; $clangArgs += '-fPIE'; $clangArgs += '-pie'
  $clangArgs += '-D_DEFAULT_SOURCE'
  $clangArgs += '-Wall'; $clangArgs += '-Wno-unused'; $clangArgs += '-Wno-unused-parameter'
  $clangArgs += '-I' + $src
  $clangArgs += '-o'; $clangArgs += $dest
  foreach ($s in $sources) { $clangArgs += (Join-Path $src $s) }
  $clangArgs += '-Wl,-z,max-page-size=16384'
  Write-Host "BUILD $abi -> $dest"
  Push-Location $src
  try {
    & $clang @clangArgs
    if ($LASTEXITCODE -ne 0) { throw "clang failed for $abi ($LASTEXITCODE)" }
  } finally { Pop-Location }
  & $strip '--strip-all' $dest
  $size = (Get-Item $dest).Length
  Write-Host "OK $abi $size bytes"
}
