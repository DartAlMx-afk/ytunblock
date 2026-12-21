# Build ciadpi (byedpi) for Android ABIs with the NDK clang driver.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$src  = Join-Path $root 'third_party\byedpi-main'
$out  = Join-Path $root 'YtUnblockVpn\app\src\main\jniLibs'
$ndk  = Join-Path $env:LOCALAPPDATA 'Android\Sdk\ndk\27.2.12479018'
$clang = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
$strip = Join-Path $ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe'

$sources = @('packets.c','main.c','conev.c','proxy.c','desync.c','mpool.c','extend.c')

$targets = @{
  'arm64-v8a' = 'aarch64-linux-android26'
  'x86_64'    = 'x86_64-linux-android26'
}

foreach ($abi in $targets.Keys) {
  $triple = $targets[$abi]
  $dest = Join-Path $out "$abi\libciadpi.so"
  New-Item -ItemType Directory -Force -Path (Split-Path $dest) | Out-Null
  $args = @()
  $args += "--target=$triple"
  $args += '-std=c99'; $args += '-O2'; $args += '-fPIE'; $args += '-pie'
  $args += '-D_DEFAULT_SOURCE'
  $args += '-Wall'; $args += '-Wno-unused'; $args += '-Wno-unused-parameter'
  $args += '-I' + $src
  $args += '-o'; $args += $dest
  foreach ($s in $sources) { $args += (Join-Path $src $s) }
  $args += '-Wl,-z,max-page-size=16384'
  Write-Host "BUILD $abi -> $dest"
  Push-Location $src
  try {
    & $clang @args
    if ($LASTEXITCODE -ne 0) { throw "clang failed for $abi ($LASTEXITCODE)" }
  } finally { Pop-Location }
  & $strip '--strip-all' $dest
  $size = (Get-Item $dest).Length
  Write-Host "OK $abi $size bytes"
}
