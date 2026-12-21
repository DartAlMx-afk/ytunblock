<#
    Builds installer\dist\YtUnblock-Setup.msi from scratch:

      1. self-contained dotnet publish (win-x64) of the app and the service into
         installer\payload (never into src\...\bin); .NET 10 ships inside the MSI;
      2. copies the CA scripts (service-ca.ps1, webview2-prereq.ps1), yt-dlp,
         ffmpeg, the WebView2 Evergreen Standalone Installer and the zapret
         bundle into the payload;
      3. generates the license RTF (WixUI_FeatureTree requires one);
      4. compiles the MSI with WiX v5.

    Requirements: .NET 10 SDK, WiX v5 (dotnet tool install --global wix --version 5.0.2)
    and the UI/Util extensions:
      wix extension add -g WixToolset.UI.wixext/5.0.2
      wix extension add -g WixToolset.Util.wixext/5.0.2
#>
[CmdletBinding()]
param(
    [string]$Version = '1.2.1',
    [string]$Configuration = 'Release',
    [string]$BundleSource = '',
    [switch]$ReuseStagedBundle,
    [switch]$SkipPublish,
    [string]$OutputDir = '',
    # URL of update-windows.json embedded into the app (AssemblyMetadata
    # UpdateFeedUrl). Empty = no feed URL baked in (public build). Falls back to
    # $env:YTUNBLOCK_UPDATE_URL when the parameter is omitted.
    [string]$UpdateFeedUrl = '',
    # Release notes written to installer\dist\update-windows.json.
    [string]$Notes = ''
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($UpdateFeedUrl) -and -not [string]::IsNullOrWhiteSpace($env:YTUNBLOCK_UPDATE_URL)) {
    $UpdateFeedUrl = $env:YTUNBLOCK_UPDATE_URL
}
$UpdateFeedUrl = ([string]$UpdateFeedUrl).Trim()
if (-not [string]::IsNullOrWhiteSpace($UpdateFeedUrl)) {
    if ($UpdateFeedUrl -notmatch '^https?://[^\s"''<>]+$') {
        throw "UpdateFeedUrl '$UpdateFeedUrl' must be an http(s) URL without spaces or quotes, e.g. http://127.0.0.1:8080/update-windows.json."
    }
}

if ([string]::IsNullOrWhiteSpace($Notes)) {
    if ($Version -eq '1.2.2') {
        $Notes = 'Проверка обновлений в Windows, исправления стабильности и безопасности'
    }
    else {
        $Notes = "YtUnblock $Version для Windows."
    }
}
$Notes = ([string]$Notes).Trim()

$Here = Split-Path -Parent $PSCommandPath
$Repo = Split-Path -Parent $Here
$Payload = Join-Path $Here 'payload'
$AppPayload = Join-Path $Payload 'app'
$BundlePayload = Join-Path $Payload 'bundle'
$Dist = if ([string]::IsNullOrWhiteSpace($OutputDir)) { Join-Path $Here 'dist' } else { [System.IO.Path]::GetFullPath($OutputDir) }
$MsiPath = Join-Path $Dist 'YtUnblock-Setup.msi'

if ($Version -notmatch '^\d+\.\d+\.\d+$') {
    throw "Version '$Version' must be a three-part numeric version like 1.2.1."
}

$HistoricalProductCodes = [ordered]@{
    '1.2.1' = '5FEF9ADB-FC20-4C9E-AA9C-4F40E8D2A104'
    '1.2.0' = '30840201-2F40-4D70-AA92-F38C48E9CC5D'
    '1.1.2' = 'CE104D94-3A62-4982-87F5-8ECF9E2ECA9C'
    '1.1.1' = '031A9E52-EACB-4FF1-AF49-305CB5A1CCDD'
}

function Get-ProductCodeForVersion([string]$TargetVersion) {
    # 1.2.1 keeps the ProductCode it was released with. Every other version
    # gets a deterministic RFC 4122 UUIDv5 derived from the UpgradeCode and the
    # version string, so a new version can never reuse an old ProductCode and
    # no manual GUID regeneration is required. verify.ps1 uses the same
    # algorithm.
    if ($HistoricalProductCodes.Contains($TargetVersion)) {
        return $HistoricalProductCodes[$TargetVersion]
    }

    $namespace = [guid]'9BEAD1B7-090D-445C-B3CC-375064D2A46F'
    $nsBytes = $namespace.ToByteArray()
    $rfcBytes = [byte[]]@(
        $nsBytes[3], $nsBytes[2], $nsBytes[1], $nsBytes[0],
        $nsBytes[5], $nsBytes[4], $nsBytes[7], $nsBytes[6],
        $nsBytes[8], $nsBytes[9], $nsBytes[10], $nsBytes[11],
        $nsBytes[12], $nsBytes[13], $nsBytes[14], $nsBytes[15]
    )
    $nameBytes = [System.Text.Encoding]::UTF8.GetBytes('YtUnblock/' + $TargetVersion)
    $data = New-Object byte[] ($rfcBytes.Length + $nameBytes.Length)
    [Array]::Copy($rfcBytes, 0, $data, 0, $rfcBytes.Length)
    [Array]::Copy($nameBytes, 0, $data, $rfcBytes.Length, $nameBytes.Length)

    $sha1 = [System.Security.Cryptography.SHA1]::Create()
    try {
        $hash = $sha1.ComputeHash($data)
    }
    finally {
        $sha1.Dispose()
    }

    $bytes = New-Object byte[] 16
    [Array]::Copy($hash, 0, $bytes, 0, 16)
    $bytes[6] = [byte](($bytes[6] -band 0x0F) -bor 0x50)
    $bytes[8] = [byte](($bytes[8] -band 0x3F) -bor 0x80)
    $hex = -join ($bytes | ForEach-Object { $_.ToString('X2') })
    return ('{0}-{1}-{2}-{3}-{4}' -f $hex.Substring(0, 8), $hex.Substring(8, 4), $hex.Substring(12, 4), $hex.Substring(16, 4), $hex.Substring(20, 12))
}

$ProductCode = Get-ProductCodeForVersion -TargetVersion $Version
foreach ($item in $HistoricalProductCodes.GetEnumerator()) {
    if ($item.Key -ne $Version -and $item.Value -eq $ProductCode) {
        throw ("Deterministic ProductCode for {0} collides with the {1} package code." -f $Version, $item.Key)
    }
}

$DotNetExe = $null
$dotnetCommand = Get-Command dotnet -ErrorAction SilentlyContinue
if ($dotnetCommand) {
    $DotNetExe = $dotnetCommand.Source
}
else {
    foreach ($candidate in @(
            (Join-Path $env:LOCALAPPDATA 'Microsoft\dotnet\dotnet.exe'),
            (Join-Path $env:ProgramFiles 'dotnet\dotnet.exe'))) {
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            $DotNetExe = $candidate
            break
        }
    }
}

$WixExe = $null
$wixCommand = Get-Command wix -ErrorAction SilentlyContinue
if ($wixCommand) {
    $WixExe = $wixCommand.Source
}
else {
    foreach ($candidate in @(
            (Join-Path $env:USERPROFILE '.dotnet\tools\wix.exe'),
            (Join-Path $env:ProgramFiles 'WiX Toolset v5.0\bin\wix.exe'))) {
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            $WixExe = $candidate
            break
        }
    }
}

if (-not $SkipPublish -and [string]::IsNullOrWhiteSpace($DotNetExe)) {
    throw 'dotnet SDK was not found in PATH or in the default install locations.'
}
if ([string]::IsNullOrWhiteSpace($WixExe)) {
    throw 'wix.exe (WiX v5) was not found in PATH or in the default tool locations.'
}
if (-not (Get-Command wix -ErrorAction SilentlyContinue) -and -not $env:DOTNET_ROOT) {
    $dotnetRootCandidate = Split-Path -Parent $DotNetExe
    if ($dotnetRootCandidate -and (Test-Path -LiteralPath (Join-Path $dotnetRootCandidate 'shared'))) {
        $env:DOTNET_ROOT = $dotnetRootCandidate
    }
}

$DependenciesPath = Join-Path $Here 'dependencies.json'

function Get-Dependency([string]$Key) {
    if (-not (Test-Path -LiteralPath $DependenciesPath -PathType Leaf)) {
        return $null
    }
    $deps = Get-Content -LiteralPath $DependenciesPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $property = $deps.PSObject.Properties[$Key]
    if ($null -eq $property) {
        return $null
    }
    return $property.Value
}

function Assert-BundledBinary {
    param(
        [string]$Key,
        [string]$Path,
        [long]$MinBytes
    )

    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw ("Bundled binary not found: {0}" -f $Path)
    }

    $item = Get-Item -LiteralPath $Path
    $entry = Get-Dependency -Key $Key
    $requiredBytes = $MinBytes
    if ($null -ne $entry -and $entry.minBytes) {
        $entryMin = [long]$entry.minBytes
        if ($entryMin -gt $requiredBytes) {
            $requiredBytes = $entryMin
        }
    }

    if ($item.Length -lt $requiredBytes) {
        throw ("{0} looks truncated: {1} bytes (expected at least {2})" -f $item.Name, $item.Length, $requiredBytes)
    }

    $sha256 = (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash
    if ($null -ne $entry) {
        if ($entry.sha256) {
            $expected = ([string]$entry.sha256).ToUpperInvariant()
            if ($sha256 -ne $expected) {
                throw ("{0} SHA-256 mismatch: expected {1}, got {2}. If the tool was upgraded intentionally, update installer\dependencies.json." -f $item.Name, $expected, $sha256)
            }
        }
        else {
            Write-Host ("WARNING: dependencies.json has no sha256 for '{0}'; only size was verified." -f $Key) -ForegroundColor Yellow
        }

        if ($entry.productVersion) {
            $expectedVersion = [string]$entry.productVersion
            $info = $item.VersionInfo
            $productVersion = [string]$info.ProductVersion
            $fileVersion = [string]$info.FileVersion
            # Some tools append environment details ("<version> on Python X"),
            # so accept an exact FileVersion as well as ProductVersion equality
            # or a ProductVersion that starts with the expected version.
            $versionOk = ($productVersion -eq $expectedVersion) -or
                ($fileVersion -eq $expectedVersion) -or
                ($productVersion -match ('^' + [regex]::Escape($expectedVersion) + '(\s|$)'))
            if (-not $versionOk) {
                throw ("{0} version mismatch: expected '{1}', got ProductVersion '{2}' / FileVersion '{3}'." -f $item.Name, $expectedVersion, $productVersion, $fileVersion)
            }
        }

        if ($entry.versionPrefix) {
            # Tools without PE version resources (ffmpeg) are asked for their
            # version banner instead.
            $versionOutput = @(& $Path -hide_banner -version 2>&1)
            $firstLine = if ($versionOutput.Count -gt 0) { [string]$versionOutput[0] } else { '' }
            if (-not $firstLine.StartsWith([string]$entry.versionPrefix, [StringComparison]::OrdinalIgnoreCase)) {
                throw ("{0} version banner mismatch: expected prefix '{1}', got '{2}'." -f $item.Name, $entry.versionPrefix, $firstLine)
            }
            Write-Host ("{0} version: {1}" -f $item.Name, $firstLine)
        }
    }
    else {
        Write-Host ("WARNING: no entry '{0}' in dependencies.json; only the minimum size was verified." -f $Key) -ForegroundColor Yellow
    }

    Write-Host ("{0}: {1:N1} MB, SHA-256 {2}" -f $item.Name, ($item.Length / 1MB), $sha256)
}

function Test-BundleJunkFile([System.IO.FileInfo]$File) {
    $name = $File.Name
    if ($name -match '(?i)\.(bak|backup)$') { return $true }
    if ($name -match '(?i)-user\.txt$') { return $true }
    if ($name -match '(?i)\.txt$' -and $File.Length -eq 0) { return $true }
    return $false
}

function Invoke-Step([string]$Name, [scriptblock]$Action) {
    Write-Host ''
    Write-Host "== $Name" -ForegroundColor Cyan
    & $Action
}

function New-Rtf([string]$Text, [string]$Path) {
    $builder = New-Object System.Text.StringBuilder
    [void]$builder.Append('{\rtf1\ansi\deff0{\fonttbl{\f0\fswiss Segoe UI;}}')
    [void]$builder.Append('\f0\fs18 ')
    foreach ($line in ($Text -split "`r?`n")) {
        foreach ($char in $line.ToCharArray()) {
            $code = [int]$char
            if ($code -eq 92) { [void]$builder.Append('\\') }
            elseif ($code -eq 123) { [void]$builder.Append('\{') }
            elseif ($code -eq 125) { [void]$builder.Append('\}') }
            elseif ($code -gt 127) { [void]$builder.Append(('\u{0}?' -f $code)) }
            else { [void]$builder.Append($char) }
        }

        [void]$builder.Append('\par ')
    }

    [void]$builder.Append('}')
    Set-Content -LiteralPath $Path -Value $builder.ToString() -Encoding ASCII
}

if (-not $SkipPublish) {
    Invoke-Step 'Publish app (self-contained, win-x64)' {
        if (Test-Path -LiteralPath $AppPayload) {
            Remove-Item -LiteralPath $AppPayload -Recurse -Force
        }

        if (-not [string]::IsNullOrWhiteSpace($UpdateFeedUrl)) {
            Write-Host "UpdateFeedUrl: $UpdateFeedUrl"
        }

        & $DotNetExe publish (Join-Path $Repo 'src\YtUnblock.App\YtUnblock.App.csproj') `
            -c $Configuration -r win-x64 --self-contained true -p:PublishSingleFile=false `
            "-p:Version=$Version" "-p:UpdateFeedUrl=$UpdateFeedUrl" -p:DebugType=None -p:DebugSymbols=false `
            -o $AppPayload --nologo
        if ($LASTEXITCODE -ne 0) { throw 'dotnet publish (app) failed.' }

        Get-ChildItem -LiteralPath $AppPayload -Recurse -Filter '*.pdb' -File -ErrorAction SilentlyContinue |
            Remove-Item -Force
    }

    Invoke-Step 'Publish service (self-contained, win-x64)' {
        $serviceOut = Join-Path $AppPayload 'service'
        if (Test-Path -LiteralPath $serviceOut) {
            Remove-Item -LiteralPath $serviceOut -Recurse -Force
        }

        & $DotNetExe publish (Join-Path $Repo 'src\YtUnblock.Service\YtUnblock.Service.csproj') `
            -c $Configuration -r win-x64 --self-contained true -p:PublishSingleFile=false `
            "-p:Version=$Version" -p:DebugType=None -p:DebugSymbols=false `
            -o $serviceOut --nologo
        if ($LASTEXITCODE -ne 0) { throw 'dotnet publish (service) failed.' }

        # A RID-specific publish (self-contained too) flattens the Windows-only
        # package assets to the root, while the generated deps.json keeps
        # pointing at runtimes\win\lib\net10.0. 1.1.0 shipped that deps.json
        # without the folder and the service died on startup. Publish once more
        # without a RID, which produces the exact runtimes\win\lib tree, and copy
        # it over; this workaround is still required for self-contained builds.
        $portableOut = Join-Path $env:TEMP ('ytunblock-service-portable-' + [guid]::NewGuid().ToString('N'))
        try {
            & $DotNetExe publish (Join-Path $Repo 'src\YtUnblock.Service\YtUnblock.Service.csproj') `
                -c $Configuration --self-contained false "-p:Version=$Version" `
                -o $portableOut --nologo
            if ($LASTEXITCODE -ne 0) { throw 'dotnet publish (service, portable layout) failed.' }

            $portableRuntimes = Join-Path $portableOut 'runtimes\win\lib'
            if (-not (Test-Path -LiteralPath $portableRuntimes)) {
                throw "Portable service publish has no runtimes\win\lib: $portableRuntimes"
            }

            Copy-Item -LiteralPath (Join-Path $portableOut 'runtimes') -Destination $serviceOut -Recurse -Force
        }
        finally {
            if (Test-Path -LiteralPath $portableOut) {
                Remove-Item -LiteralPath $portableOut -Recurse -Force -ErrorAction SilentlyContinue
            }
        }
    }
}

Invoke-Step 'Verify app/service payload (self-contained + runtimes + deps.json)' {
    $serviceOut = Join-Path $AppPayload 'service'
    foreach ($required in @(
            'YtUnblock.exe',
            'YtUnblock.dll',
            'YtUnblock.deps.json',
            'YtUnblock.runtimeconfig.json',
            'coreclr.dll',
            'hostfxr.dll',
            'hostpolicy.dll')) {
        $path = Join-Path $AppPayload $required
        if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
            throw "The self-contained app payload is missing '$required'."
        }
    }

    foreach ($required in @(
            'YtUnblock.Service.exe',
            'YtUnblock.Service.dll',
            'YtUnblock.Service.deps.json',
            'YtUnblock.Service.runtimeconfig.json',
            'coreclr.dll',
            'hostfxr.dll',
            'hostpolicy.dll',
            'runtimes\win\lib\net10.0\System.Diagnostics.EventLog.dll',
            'runtimes\win\lib\net10.0\System.Diagnostics.EventLog.Messages.dll',
            'runtimes\win\lib\net10.0\System.ServiceProcess.ServiceController.dll')) {
        $path = Join-Path $serviceOut $required
        if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
            throw "The service payload is missing '$required' (BUG from 1.1.0 could regress)."
        }
    }

    $appRuntimeConfig = Get-Content -LiteralPath (Join-Path $AppPayload 'YtUnblock.runtimeconfig.json') -Raw | ConvertFrom-Json
    if (-not $appRuntimeConfig.runtimeOptions.includedFrameworks) {
        throw 'YtUnblock.runtimeconfig.json has no includedFrameworks: the app is not self-contained.'
    }

    $serviceRuntimeConfig = Get-Content -LiteralPath (Join-Path $serviceOut 'YtUnblock.Service.runtimeconfig.json') -Raw | ConvertFrom-Json
    if (-not $serviceRuntimeConfig.runtimeOptions.includedFrameworks) {
        throw 'YtUnblock.Service.runtimeconfig.json has no includedFrameworks: the service is not self-contained.'
    }

    $pdbs = @(Get-ChildItem -LiteralPath $AppPayload -Recurse -Filter '*.pdb' -File -ErrorAction SilentlyContinue)
    if ($pdbs.Count -gt 0) {
        throw ('Debug symbols leaked into the payload: ' + (($pdbs | ForEach-Object { $_.FullName }) -join ', '))
    }

    # Every runtime/native asset named in deps.json must exist next to the exe.
    foreach ($pair in @(
            @{ Dir = $AppPayload; Name = 'YtUnblock.deps.json'; Label = 'app' },
            @{ Dir = $serviceOut; Name = 'YtUnblock.Service.deps.json'; Label = 'service' })) {
        $deps = Get-Content -LiteralPath (Join-Path $pair.Dir $pair.Name) -Raw | ConvertFrom-Json
        $missing = @()
        foreach ($target in $deps.targets.PSObject.Properties) {
            foreach ($library in $target.Value.PSObject.Properties) {
                if ($library.Value.runtime) {
                    foreach ($asset in $library.Value.runtime.PSObject.Properties.Name) {
                        if ($asset -match '/$') { continue }
                        if (-not (Test-Path -LiteralPath (Join-Path $pair.Dir ($asset -replace '/', '\')))) {
                            $missing += $asset
                        }
                    }
                }

                if ($library.Value.native) {
                    foreach ($asset in $library.Value.native.PSObject.Properties.Name) {
                        if (-not (Test-Path -LiteralPath (Join-Path $pair.Dir ($asset -replace '/', '\')))) {
                            $missing += $asset
                        }
                    }
                }
            }
        }

        if ($missing.Count -gt 0) {
            throw ($pair.Label + ' deps.json references files that are not in the payload: ' + ($missing -join ', '))
        }
    }

    Write-Host 'App and service payloads are self-contained, contain runtimes\win\lib and every deps.json asset, with no PDB files.'
}

Invoke-Step 'Stage installer helpers and license files' {
    $setupDir = Join-Path $AppPayload 'setup'
    New-Item -ItemType Directory -Force -Path $setupDir | Out-Null
    foreach ($scriptName in @('service-ca.ps1', 'webview2-prereq.ps1')) {
        Copy-Item -LiteralPath (Join-Path $Here "ca\$scriptName") -Destination (Join-Path $setupDir $scriptName) -Force
    }

    # LICENSE and THIRD_PARTY_NOTICES.txt are installed with the application as
    # [INSTALLDIR]\licenses\* by the existing payload\app\** File harvest.
    $licensesDir = Join-Path $AppPayload 'licenses'
    if (Test-Path -LiteralPath $licensesDir) {
        Remove-Item -LiteralPath $licensesDir -Recurse -Force
    }
    New-Item -ItemType Directory -Force -Path $licensesDir | Out-Null
    foreach ($licenseName in @('LICENSE', 'THIRD_PARTY_NOTICES.txt')) {
        $source = Join-Path $Repo $licenseName
        if (-not (Test-Path -LiteralPath $source -PathType Leaf)) {
            throw "Required license file is missing: $source"
        }
        Copy-Item -LiteralPath $source -Destination (Join-Path $licensesDir $licenseName) -Force
    }
}

Invoke-Step 'Stage ffmpeg' {
    $ffmpegSource = Join-Path $Repo 'tools\ffmpeg.exe'
    if (-not (Test-Path -LiteralPath $ffmpegSource -PathType Leaf)) {
        throw "tools\ffmpeg.exe not found: $ffmpegSource"
    }

    $toolsDir = Join-Path $AppPayload 'tools'
    New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
    $ffmpegDest = Join-Path $toolsDir 'ffmpeg.exe'
    Copy-Item -LiteralPath $ffmpegSource -Destination $ffmpegDest -Force
    Assert-BundledBinary -Key 'ffmpeg' -Path $ffmpegDest -MinBytes 50MB
}

Invoke-Step 'Stage WebView2 Evergreen Standalone Installer x64' {
    $webView2Source = Join-Path $Here 'prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe'
    if (-not (Test-Path -LiteralPath $webView2Source -PathType Leaf)) {
        throw "WebView2 Evergreen Standalone Installer not found: $webView2Source"
    }

    $prereqDir = Join-Path $AppPayload 'prereq'
    New-Item -ItemType Directory -Force -Path $prereqDir | Out-Null
    $webView2Dest = Join-Path $prereqDir 'MicrosoftEdgeWebView2RuntimeInstallerX64.exe'
    Copy-Item -LiteralPath $webView2Source -Destination $webView2Dest -Force
    Assert-BundledBinary -Key 'webview2' -Path $webView2Dest -MinBytes 100MB
}

Invoke-Step 'Stage yt-dlp' {
    $ytDlpSource = Join-Path $Repo 'tools\yt-dlp.exe'
    if (-not (Test-Path -LiteralPath $ytDlpSource -PathType Leaf)) {
        throw "tools\yt-dlp.exe not found: $ytDlpSource"
    }

    $toolsDir = Join-Path $AppPayload 'tools'
    New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
    $ytDlpDest = Join-Path $toolsDir 'yt-dlp.exe'
    Copy-Item -LiteralPath $ytDlpSource -Destination $ytDlpDest -Force
    Assert-BundledBinary -Key 'yt-dlp' -Path $ytDlpDest -MinBytes 1MB
}

Invoke-Step 'Stage zapret bundle' {
    $bundlePayloadFull = [System.IO.Path]::GetFullPath($BundlePayload).TrimEnd('\')
    $stagedWinws = Join-Path $BundlePayload 'bin\winws.exe'

    if (-not [string]::IsNullOrWhiteSpace($BundleSource)) {
        $resolvedSource = [System.IO.Path]::GetFullPath($BundleSource).TrimEnd('\')
        if ($resolvedSource -ieq $bundlePayloadFull) {
            if (-not $ReuseStagedBundle) {
                throw 'BundleSource points at installer\payload\bundle. Pass -ReuseStagedBundle explicitly to reuse the staged bundle, or pass the original bundle folder.'
            }
            $BundleSource = ''
        }
        else {
            $BundleSource = $resolvedSource
        }
    }

    if ([string]::IsNullOrWhiteSpace($BundleSource)) {
        if (-not $ReuseStagedBundle) {
            # Only real bundle sources are auto-detected. installer\payload\bundle
            # is never reused implicitly: it may contain stale or dirty files.
            $candidates = @(
                (Join-Path $env:ProgramData 'YtUnblock\bundle'),
                (Join-Path ([Environment]::GetFolderPath('UserProfile')) 'Downloads\zapret-discord-youtube-1.10.4\zapret-discord-youtube-1.10.4')
            )

            foreach ($candidate in $candidates) {
                if (Test-Path -LiteralPath (Join-Path $candidate 'bin\winws.exe')) {
                    $BundleSource = $candidate
                    break
                }
            }
        }

        if ([string]::IsNullOrWhiteSpace($BundleSource) -and $ReuseStagedBundle) {
            foreach ($sub in @('bin', 'lists')) {
                if (-not (Test-Path -LiteralPath (Join-Path $BundlePayload $sub))) {
                    throw "Cannot reuse staged bundle: installer\payload\bundle\$sub is missing. Pass -BundleSource <folder with bin\winws.exe>."
                }
            }
            if (-not (Test-Path -LiteralPath $stagedWinws -PathType Leaf)) {
                throw 'Cannot reuse staged bundle: installer\payload\bundle\bin\winws.exe is missing. Pass -BundleSource.'
            }
            Write-Host ('Reusing staged bundle in ' + $BundlePayload + ' (-ReuseStagedBundle).')
        }
        elseif ([string]::IsNullOrWhiteSpace($BundleSource)) {
            $existingHint = if (Test-Path -LiteralPath $stagedWinws) {
                ' A staged bundle exists in installer\payload\bundle; pass -ReuseStagedBundle to reuse it explicitly.'
            } else { '' }
            throw ('zapret bundle not found. Pass -BundleSource <folder with bin\winws.exe>.' + $existingHint)
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($BundleSource)) {
        $bundleSourceFull = [System.IO.Path]::GetFullPath($BundleSource).TrimEnd('\')
        if (-not (Test-Path -LiteralPath (Join-Path $bundleSourceFull 'bin\winws.exe') -PathType Leaf)) {
            throw "Bundle source has no bin\winws.exe: $bundleSourceFull"
        }
        Write-Host "Bundle source: $bundleSourceFull"

        if (Test-Path -LiteralPath $BundlePayload) {
            Remove-Item -LiteralPath $BundlePayload -Recurse -Force
        }
        New-Item -ItemType Directory -Force -Path $BundlePayload | Out-Null

        foreach ($sub in @('bin', 'lists')) {
            $sourceSub = Join-Path $bundleSourceFull $sub
            if (-not (Test-Path -LiteralPath $sourceSub -PathType Container)) {
                throw "The bundle is missing '$sub'."
            }
            $destSub = Join-Path $BundlePayload $sub
            New-Item -ItemType Directory -Force -Path $destSub | Out-Null
            foreach ($file in @(Get-ChildItem -LiteralPath $sourceSub -Recurse -Force -File)) {
                $relative = $file.FullName.Substring($sourceSub.Length).TrimStart('\')
                if (Test-BundleJunkFile -File $file) {
                    Write-Host ("  skipped junk from bundle: {0}\\{1}" -f $sub, $relative)
                    continue
                }
                $dest = Join-Path $destSub $relative
                $destParent = Split-Path -Parent $dest
                if (-not (Test-Path -LiteralPath $destParent)) {
                    New-Item -ItemType Directory -Force -Path $destParent | Out-Null
                }
                Copy-Item -LiteralPath $file.FullName -Destination $dest -Force
            }
        }
    }

    if (-not (Test-Path -LiteralPath $stagedWinws -PathType Leaf)) {
        throw 'The staged bundle is missing bin\winws.exe.'
    }
    if (-not (Test-Path -LiteralPath (Join-Path $BundlePayload 'lists\list-google.txt') -PathType Leaf)) {
        throw 'The staged bundle is missing lists\list-google.txt.'
    }

    $junk = @(Get-ChildItem -LiteralPath $BundlePayload -Recurse -Force -File |
        Where-Object { Test-BundleJunkFile -File $_ })
    if ($junk.Count -gt 0) {
        $names = ($junk | ForEach-Object { $_.FullName.Substring($BundlePayload.Length + 1) }) -join ', '
        throw ("The staged bundle still contains junk files: {0}. Remove them from the source or rebuild the staged bundle." -f $names)
    }
    Write-Host 'Bundle staged without *.bak/*.backup/*-user.txt/empty *.txt files.'
}

Invoke-Step 'Generate license RTF' {
    $licenseText = @'
YtUnblock - лицензия MIT

Copyright (c) 2026 YtUnblock contributors

Программа распространяется по лицензии MIT: разрешено использование,
копирование, изменение и распространение при сохранении уведомления об
авторских правах и текста лицензии. Полный текст — в файле licenses\LICENSE
и в корне репозитория.

YtUnblock - инструмент личного доступа к контенту на своём устройстве.
Он не является средством обхода блокировок для распространения, не обещает
анонимности и не заменяет VPN. Используя приложение, соблюдайте условия
сервисов, к которым обращаетесь, и законодательство своей страны.

Программа поставляется "как есть", без каких-либо гарантий. Автор не несёт
ответственности за последствия использования, включая блокировки аккаунтов
или претензии третьих лиц.

В составе установки используются компоненты третьих лиц (подробные
уведомления и ссылки на исходники — в licenses\THIRD_PARTY_NOTICES.txt):
- zapret (bol-van) - MIT;
- Flowseal bundle - MIT; cygwin1.dll - Cygwin (GPLv2+ с исключением);
- WinDivert - LGPLv3;
- yt-dlp - Unlicense; встроенный Python - PSF-2.0;
- ffmpeg 9.1-full_build-www.gyan.dev - GPLv3;
- Microsoft .NET 10 Runtime - MIT;
- Microsoft Edge WebView2 Runtime / SDK - проприетарный компонент Microsoft.
Бинарные файлы принадлежат их авторам и распространяются на условиях
их лицензий.
'@
    New-Rtf -Text $licenseText -Path (Join-Path $Here 'license.rtf')
}

function New-Base64Include {
    param(
        [string]$SourceScript,
        [string]$IncludePath,
        [string]$VariableName,
        [string]$Comment
    )

    $scriptText = Get-Content -LiteralPath $SourceScript -Raw -Encoding UTF8
    $base64 = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($scriptText))

    $generatedDir = Split-Path -Parent $IncludePath
    if (-not (Test-Path -LiteralPath $generatedDir)) {
        New-Item -ItemType Directory -Force -Path $generatedDir | Out-Null
    }

    $content = '<?xml version="1.0" encoding="utf-8"?>' + "`r`n" +
        '<Include>' + "`r`n" +
        ('  <!-- ' + $Comment + ' -->') + "`r`n" +
        ('  <?define ' + $VariableName + ' = "' + $base64 + '" ?>') + "`r`n" +
        '</Include>' + "`r`n"

    Set-Content -LiteralPath $IncludePath -Value $content -Encoding UTF8
    Write-Host ("{0} embedded: {1:N0} chars, base64 {2:N0} chars" -f (Split-Path -Leaf $SourceScript), $scriptText.Length, $base64.Length)
}

Invoke-Step 'Embed close-app script (base64 for -EncodedCommand)' {
    New-Base64Include -SourceScript (Join-Path $Here 'ca\close-app.ps1') `
        -IncludePath (Join-Path $Here 'generated\close-app.wxi') `
        -VariableName 'CloseAppBase64' `
        -Comment 'Generated by build.ps1 from ca\close-app.ps1. Do not edit.'
}

Invoke-Step 'Embed ProgramData prepare script (base64 for -EncodedCommand)' {
    New-Base64Include -SourceScript (Join-Path $Here 'ca\prepare-programdata.ps1') `
        -IncludePath (Join-Path $Here 'generated\prepare-programdata.wxi') `
        -VariableName 'PrepareProgramDataBase64' `
        -Comment 'Generated by build.ps1 from ca\prepare-programdata.ps1. Do not edit.'
}

Invoke-Step 'Compile MSI (WiX v5)' {
    New-Item -ItemType Directory -Force -Path $Dist | Out-Null

    $licensePath = (Resolve-Path (Join-Path $Here 'license.rtf')).Path
    $appExe = (Resolve-Path (Join-Path $AppPayload 'YtUnblock.exe')).Path

    $wixArgs = @(
        'build',
        (Join-Path $Here 'YtUnblock.wxs'),
        '-arch', 'x64',
        '-ext', 'WixToolset.UI.wixext',
        '-ext', 'WixToolset.Util.wixext',
        '-d', "Version=$Version",
        '-d', "ProductCode=$ProductCode",
        '-d', "LicenseRtf=$licensePath",
        '-d', "AppExe=$appExe",
        '-o', $MsiPath
    )

    & $WixExe @wixArgs
    if ($LASTEXITCODE -ne 0) { throw 'wix build failed.' }
    Write-Host ("Version {0}, deterministic ProductCode {{{1}}}" -f $Version, $ProductCode)
}

Invoke-Step 'Validate MSI (ICE; ICE43/ICE57 are per-machine shortcut false positives, ICE63 is expected because WixCloseApplications runs before RemoveExistingProducts)' {
    & $WixExe msi validate -sice ICE43 -sice ICE57 -sice ICE63 $MsiPath
    if ($LASTEXITCODE -ne 0) { throw 'wix msi validate failed.' }
}

Invoke-Step 'Check custom action command lines' {
    # A quoted path that ends with a backslash ("C:\dir\") is parsed as an
    # escaped quote by PowerShell and truncates the argument. Fail the build if
    # any CustomAction.Target contains the \" sequence.
    $installer = New-Object -ComObject WindowsInstaller.Installer
    $db = $installer.OpenDatabase($MsiPath, 0)
    $view = $db.OpenView('SELECT * FROM CustomAction')
    $view.Execute()

    $actions = @{}
    $actionTypes = @{}
    while ($record = $view.Fetch()) {
        $action = $record.StringData(1)
        $target = $record.StringData(4)
        $actions[$action] = $target
        $actionTypes[$action] = $record.IntegerData(2)

        if ($target -match '\\"') {
            throw ("Custom action '$action' has a backslash before a quote: $target")
        }

        if ($target -match '(?i)sc\.exe\s+config') {
            throw ("Custom action '$action' still uses sc.exe config: $target")
        }

        if ($target -match '--sid') {
            throw ("Custom action '$action' still passes --sid: $target")
        }

        # BUG-41: the application is closed by ca\close-app.ps1 (WM_CLOSE,
        # 5 s grace, then taskkill) and by WixCloseApplications. A raw taskkill
        # custom action would kill it without warning again.
        if ($target -match '(?i)taskkill') {
            throw ("Custom action '$action' still runs taskkill directly: $target")
        }
    }

    if (-not $actions.ContainsKey('CloseAppBeforeInstall') -or -not $actions.ContainsKey('CloseAppBeforeRemove')) {
        throw 'The soft-close custom actions are missing.'
    }

    if ($actions.ContainsKey('DetectDotNetDesktop10')) {
        throw 'DetectDotNetDesktop10 must not be in the 1.2.1 package (self-contained, no .NET check).'
    }

    if (-not $actions.ContainsKey('EnsureWebView2')) {
        throw 'The EnsureWebView2 custom action is missing.'
    }

    $webView2Type = [int]$actionTypes['EnsureWebView2']
    if (($webView2Type -band 0x400) -eq 0 -or ($webView2Type -band 0x800) -eq 0) {
        throw ("EnsureWebView2 must be deferred and elevated (type {0})." -f $webView2Type)
    }

    if (-not $actions.ContainsKey('SetEnsureWebView2')) {
        throw 'SetEnsureWebView2 command line (CustomActionData) is missing.'
    }

    $webView2Command = $actions['SetEnsureWebView2']
    if ($webView2Command -notmatch 'webview2-prereq\.ps1' -or $webView2Command -notmatch '(?i)powershell\.exe' -or $webView2Command -notmatch '-ExecutionPolicy\s+Bypass') {
        throw ("EnsureWebView2 command line looks wrong: $webView2Command")
    }

    # Prove the long base64 close command survived the 255-char ICE03 warning
    # without truncation.
    $closeAction = $actions['SetCloseAppBeforeInstall']
    if (-not $closeAction -or $closeAction.Length -lt 6000) {
        throw ("The embedded close-app command looks truncated ({0} chars)." -f $(if ($closeAction) { $closeAction.Length } else { 0 }))
    }

    if ($closeAction -notmatch '-EncodedCommand\s+[A-Za-z0-9+/=]{100,}$') {
        throw 'The embedded close-app command has no base64 payload in CustomActionData.'
    }

    if (-not $actions.ContainsKey('CloseAppBeforeUpgrade') -or (([int]$actionTypes['CloseAppBeforeUpgrade']) -band 0x3F) -ne 34) {
        throw 'CloseAppBeforeUpgrade must be an immediate type 34 custom action.'
    }

    $upgradeClose = $actions['CloseAppBeforeUpgrade']
    if ($upgradeClose.Length -lt 6000 -or $upgradeClose -notmatch '-EncodedCommand\s+[A-Za-z0-9+/=]{100,}$') {
        throw 'The CloseAppBeforeUpgrade command line is truncated.'
    }

    if (-not $actions.ContainsKey('Wix4CloseApplications_X64')) {
        throw 'WixCloseApplications is missing: the user gets no close prompt.'
    }

    foreach ($requiredCheckAction in @('PrepareProgramData', 'EnsureWebView2', 'ConfigureService', 'CleanupUninstall')) {
        if (-not $actions.ContainsKey($requiredCheckAction)) {
            throw ("The {0} custom action is missing." -f $requiredCheckAction)
        }
        $t = [int]$actionTypes[$requiredCheckAction]
        if (($t -band 0x400) -eq 0 -or ($t -band 0x800) -eq 0 -or ($t -band 0x40) -ne 0) {
            throw ("{0} must be deferred, elevated and Return=check (type {1})." -f $requiredCheckAction, $t)
        }
    }

    if (-not $actions.ContainsKey('SetPrepareProgramData')) {
        throw 'SetPrepareProgramData command line (CustomActionData) is missing.'
    }
    $prepareCommand = $actions['SetPrepareProgramData']
    if ($prepareCommand.Length -lt 4000 -or $prepareCommand -notmatch '-EncodedCommand\s+[A-Za-z0-9+/=]{100,}$') {
        throw ("The embedded PrepareProgramData command looks truncated ({0} chars)." -f $(if ($prepareCommand) { $prepareCommand.Length } else { 0 }))
    }
    $prepareBase64 = [regex]::Match($prepareCommand, '-EncodedCommand\s+([A-Za-z0-9+/=]+)$').Groups[1].Value
    $prepareDecoded = [Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($prepareBase64))
    $prepareSource = Get-Content -LiteralPath (Join-Path $Here 'ca\prepare-programdata.ps1') -Raw -Encoding UTF8
    if ($prepareDecoded.Trim() -ne $prepareSource.Trim()) {
        throw 'Embedded PrepareProgramData script does not match ca\prepare-programdata.ps1.'
    }

    $caPath = Join-Path $Here 'ca\service-ca.ps1'
    $caText = Get-Content -LiteralPath $caPath -Raw
    if ($caText -match '(?i)sc\.exe\s+config') {
        throw 'ca\service-ca.ps1 still calls sc.exe config.'
    }

    # The WiX Restart Manager action calls back into the MSI script and cannot
    # run outside InstallInitialize..InstallFinalize. Scheduling it in the UI
    # sequence fails the live install with error 2762 and then 1603.
    $sequence = @{}
    $sequenceConditions = @{}
    $view = $db.OpenView('SELECT Action,Sequence,Condition FROM InstallExecuteSequence')
    $null = $view.Execute()
    while ($record = $view.Fetch()) {
        $name = $record.StringData(1)
        $sequence[$name] = $record.IntegerData(2)
        $sequenceConditions[$name] = $record.StringData(3)
    }

    $view = $db.OpenView('SELECT Action FROM InstallUISequence')
    $null = $view.Execute()
    while ($record = $view.Fetch()) {
        $action = $record.StringData(1)
        if ($action -match '^Wix4CloseApplications') {
            throw ("'{0}' is scheduled in InstallUISequence; Windows Installer rejects it with error 2762." -f $action)
        }

        if ($action -eq 'CloseAppBeforeUpgrade' -or $action -eq 'CloseAppBeforeInstall' -or $action -eq 'CloseAppBeforeRemove' -or $action -eq 'EnsureWebView2' -or $action -eq 'PrepareProgramData') {
            throw ("'{0}' must run from InstallExecuteSequence, not InstallUISequence." -f $action)
        }
    }

    if (-not $sequence.ContainsKey('EnsureWebView2')) {
        throw 'EnsureWebView2 is missing from InstallExecuteSequence.'
    }

    if ($sequence['EnsureWebView2'] -le $sequence['InstallFiles']) {
        throw ("EnsureWebView2 ({0}) must run after InstallFiles ({1})." -f $sequence['EnsureWebView2'], $sequence['InstallFiles'])
    }

    if (-not $sequence.ContainsKey('ConfigureService') -or $sequence['EnsureWebView2'] -ge $sequence['ConfigureService']) {
        throw ("EnsureWebView2 ({0}) must run before ConfigureService ({1})." -f $sequence['EnsureWebView2'], $sequence['ConfigureService'])
    }

    if ($sequence['EnsureWebView2'] -le $sequence['InstallInitialize'] -or $sequence['EnsureWebView2'] -ge $sequence['InstallFinalize']) {
        throw ("EnsureWebView2 ({0}) is outside InstallInitialize..InstallFinalize." -f $sequence['EnsureWebView2'])
    }

    foreach ($action in @('Wix4CloseApplications_X64', 'CloseAppBeforeInstall', 'CloseAppBeforeRemove', 'PrepareProgramData', 'ConfigureService', 'StopServiceBeforeInstall', 'StopServiceBeforeRemove', 'CleanupUninstall')) {
        if (-not $sequence.ContainsKey($action)) {
            throw ("'{0}' is missing from InstallExecuteSequence." -f $action)
        }

        if ($sequence[$action] -le $sequence['InstallInitialize'] -or $sequence[$action] -ge $sequence['InstallFinalize']) {
            throw ("'{0}' is sequenced at {1}, outside InstallInitialize..InstallFinalize." -f $action, $sequence[$action])
        }
    }

    if (-not $sequence.ContainsKey('RollbackService')) {
        throw 'RollbackService is missing from InstallExecuteSequence.'
    }

    if ($sequence['RemoveExistingProducts'] -le $sequence['InstallInitialize']) {
        throw ("RemoveExistingProducts ({0}) must be scheduled after InstallInitialize (MajorUpgrade Schedule=afterInstallInitialize)." -f $sequence['RemoveExistingProducts'])
    }

    # Interactive prompt/close MUST run after InstallInitialize and before the
    # old product is removed, so the user is prompted before the old package's
    # silent close-app actions can run.
    if ($sequence['Wix4CloseApplications_X64'] -le $sequence['InstallInitialize']) {
        throw ("Wix4CloseApplications_X64 ({0}) must run after InstallInitialize." -f $sequence['Wix4CloseApplications_X64'])
    }
    if ($sequence['Wix4CloseApplications_X64'] -ge $sequence['RemoveExistingProducts']) {
        throw ("Wix4CloseApplications_X64 ({0}) must run before RemoveExistingProducts ({1})." -f $sequence['Wix4CloseApplications_X64'], $sequence['RemoveExistingProducts'])
    }
    if ($sequence['Wix4CloseApplications_X64'] -ge $sequence['InstallFiles'] -or $sequence['Wix4CloseApplications_X64'] -ge $sequence['RemoveFiles']) {
        throw 'Wix4CloseApplications_X64 must run before InstallFiles and RemoveFiles.'
    }

    if ($sequence['PrepareProgramData'] -le $sequence['RemoveExistingProducts']) {
        throw ("PrepareProgramData ({0}) must run after RemoveExistingProducts ({1})." -f $sequence['PrepareProgramData'], $sequence['RemoveExistingProducts'])
    }
    if ($sequence['PrepareProgramData'] -ge $sequence['InstallFiles']) {
        throw ("PrepareProgramData ({0}) must run before InstallFiles ({1})." -f $sequence['PrepareProgramData'], $sequence['InstallFiles'])
    }
    if ($sequenceConditions['PrepareProgramData'] -notmatch 'NOT REMOVE~\s*=\s*"ALL"') {
        throw ("PrepareProgramData condition looks wrong: {0}" -f $sequenceConditions['PrepareProgramData'])
    }

    if (-not $sequence.ContainsKey('CloseAppBeforeUpgrade')) {
        throw 'CloseAppBeforeUpgrade is missing.'
    }
    if ($sequenceConditions['CloseAppBeforeUpgrade'] -notmatch 'UILevel\s*<\s*3') {
        throw ("CloseAppBeforeUpgrade must only run in silent mode (UILevel < 3): {0}" -f $sequenceConditions['CloseAppBeforeUpgrade'])
    }
    if ($sequence['CloseAppBeforeUpgrade'] -ge $sequence['InstallValidate']) {
        throw ("CloseAppBeforeUpgrade ({0}) must run before InstallValidate ({1})." -f $sequence['CloseAppBeforeUpgrade'], $sequence['InstallValidate'])
    }

    if ($sequenceConditions['CloseAppBeforeInstall'] -notmatch 'UILevel\s*<\s*3') {
        throw ("CloseAppBeforeInstall must only run in silent mode (UILevel < 3): {0}" -f $sequenceConditions['CloseAppBeforeInstall'])
    }
    if ($sequence['CloseAppBeforeInstall'] -ge $sequence['InstallFiles']) {
        throw ("CloseAppBeforeInstall ({0}) must run before InstallFiles ({1})." -f $sequence['CloseAppBeforeInstall'], $sequence['InstallFiles'])
    }
    if ($sequence['StopServiceBeforeInstall'] -ge $sequence['InstallFiles']) {
        throw 'StopServiceBeforeInstall must run before InstallFiles.'
    }
    if ($sequence['CloseAppBeforeRemove'] -ge $sequence['RemoveFiles']) {
        throw ("CloseAppBeforeRemove ({0}) must run before RemoveFiles ({1})." -f $sequence['CloseAppBeforeRemove'], $sequence['RemoveFiles'])
    }
    if ($sequenceConditions['CloseAppBeforeRemove'] -notmatch 'UILevel\s*<\s*3') {
        throw ("CloseAppBeforeRemove must only run in silent mode (UILevel < 3): {0}" -f $sequenceConditions['CloseAppBeforeRemove'])
    }
    if ($sequence['StopServiceBeforeRemove'] -ge $sequence['RemoveFiles']) {
        throw 'StopServiceBeforeRemove must run before RemoveFiles.'
    }
    if ($sequence['CleanupUninstall'] -le $sequence['RemoveFiles']) {
        throw 'CleanupUninstall must run after RemoveFiles.'
    }
    if ($sequenceConditions['CleanupUninstall'] -notmatch 'NOT UPGRADINGPRODUCTCODE') {
        throw ("CleanupUninstall must be skipped during upgrades: {0}" -f $sequenceConditions['CleanupUninstall'])
    }

    Write-Host ("Sequence: upgrade-close={0}, close-apps={1}, remove-old={2}, prepare={3}, close-before-install={4}, install-files={5}, ensure-webview2={6}, configure-service={7}, close-before-remove={8}, remove-files={9}, cleanup={10}, install-init={11}, install-final={12}" -f `
            $sequence['CloseAppBeforeUpgrade'], $sequence['Wix4CloseApplications_X64'], $sequence['RemoveExistingProducts'], $sequence['PrepareProgramData'], `
            $sequence['CloseAppBeforeInstall'], $sequence['InstallFiles'], $sequence['EnsureWebView2'], $sequence['ConfigureService'], `
            $sequence['CloseAppBeforeRemove'], $sequence['RemoveFiles'], $sequence['CleanupUninstall'], $sequence['InstallInitialize'], $sequence['InstallFinalize'])

    Write-Host 'No backslash-before-quote sequences, sc.exe config, --sid, or direct taskkill in custom actions.'
}

Invoke-Step 'Check package identity and upgrade table' {
    $installer = New-Object -ComObject WindowsInstaller.Installer
    $db = $installer.OpenDatabase($MsiPath, 0)

    $view = $db.OpenView("SELECT Property,Value FROM Property WHERE Property='ProductCode' OR Property='ProductVersion' OR Property='UpgradeCode'")
    $view.Execute()
    $props = @{}
    while ($record = $view.Fetch()) {
        $props[$record.StringData(1)] = $record.StringData(2)
    }

    if ($props['ProductVersion'] -ne $Version) {
        throw ("ProductVersion is '{0}', expected '{1}'." -f $props['ProductVersion'], $Version)
    }

    if ($props['UpgradeCode'] -ne '{9BEAD1B7-090D-445C-B3CC-375064D2A46F}') {
        throw ("UpgradeCode changed: {0}" -f $props['UpgradeCode'])
    }

    $expectedProductCode = '{' + $ProductCode + '}'
    if ($props['ProductCode'] -ne $expectedProductCode) {
        throw ("ProductCode is '{0}', expected '{1}' for version {2}." -f $props['ProductCode'], $expectedProductCode, $Version)
    }

    foreach ($historical in $HistoricalProductCodes.GetEnumerator()) {
        if ($historical.Key -ne $Version -and $props['ProductCode'] -eq ('{' + $historical.Value + '}')) {
            throw ("ProductCode was not regenerated: it still matches the {0} package." -f $historical.Key)
        }
    }

    $view = $db.OpenView('SELECT VersionMin,VersionMax,Language,Attributes,UpgradeCode FROM Upgrade')
    $view.Execute()
    $upgradeRows = @()
    while ($record = $view.Fetch()) {
        $upgradeRows += ('{0}..{1} attrs={2}' -f $record.StringData(1), $record.StringData(2), $record.IntegerData(4))
    }

    if ($upgradeRows.Count -eq 0) {
        throw 'The Upgrade table is empty: MajorUpgrade did not detect older versions.'
    }

    Write-Host ("ProductCode {0}, version {1}, upgrade rows: {2}" -f $props['ProductCode'], $props['ProductVersion'], ($upgradeRows -join '; '))
}

Invoke-Step 'Check payload contents' {
    $checks = @(
        @{ Path = 'app\tools\yt-dlp.exe'; MinSize = 1MB },
        @{ Path = 'app\tools\ffmpeg.exe'; MinSize = 50MB },
        @{ Path = 'app\prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe'; MinSize = 100MB },
        @{ Path = 'app\setup\service-ca.ps1'; MinSize = 1KB },
        @{ Path = 'app\setup\webview2-prereq.ps1'; MinSize = 1KB },
        @{ Path = 'app\licenses\LICENSE'; MinSize = 100 },
        @{ Path = 'app\licenses\THIRD_PARTY_NOTICES.txt'; MinSize = 500 },
        @{ Path = 'app\service\YtUnblock.Service.exe'; MinSize = 1KB },
        @{ Path = 'app\service\coreclr.dll'; MinSize = 1MB },
        @{ Path = 'app\coreclr.dll'; MinSize = 1MB },
        @{ Path = 'app\runtimes\win-x64\native\WebView2Loader.dll'; MinSize = 1KB },
        @{ Path = 'app\service\runtimes\win\lib\net10.0\System.Diagnostics.EventLog.dll'; MinSize = 1KB },
        @{ Path = 'bundle\bin\winws.exe'; MinSize = 1KB },
        @{ Path = 'bundle\lists\list-google.txt'; MinSize = 100 }
    )

    foreach ($check in $checks) {
        $full = Join-Path $Payload $check.Path
        if (-not (Test-Path -LiteralPath $full -PathType Leaf)) {
            throw ("Payload item missing: {0}" -f $full)
        }

        $size = (Get-Item -LiteralPath $full).Length
        if ($size -lt $check.MinSize) {
            throw ("Payload item looks truncated: {0} ({1} bytes)" -f $full, $size)
        }
    }

    $serviceExe = Join-Path $Payload 'app\service\YtUnblock.Service.exe'
    $serviceVersion = [string](Get-Item -LiteralPath $serviceExe).VersionInfo.ProductVersion
    $serviceVersion = ($serviceVersion -split '\+', 2)[0].Trim()
    if ($serviceVersion -ne $Version) {
        throw ("Service version is '{0}', expected '{1}'." -f $serviceVersion, $Version)
    }

    $appExe = Join-Path $Payload 'app\YtUnblock.exe'
    $appVersion = [string](Get-Item -LiteralPath $appExe).VersionInfo.ProductVersion
    $appVersion = ($appVersion -split '\+', 2)[0].Trim()
    if ($appVersion -ne $Version) {
        throw ("Application version is '{0}', expected '{1}'." -f $appVersion, $Version)
    }

    $bundleJunk = @(Get-ChildItem -LiteralPath $BundlePayload -Recurse -Force -File -ErrorAction SilentlyContinue |
        Where-Object { Test-BundleJunkFile -File $_ })
    if ($bundleJunk.Count -gt 0) {
        throw ('Bundle payload contains junk files: ' + (($bundleJunk | ForEach-Object { $_.FullName }) -join ', '))
    }

    foreach ($licenseName in @('LICENSE', 'THIRD_PARTY_NOTICES.txt')) {
        $stagedHash = (Get-FileHash -LiteralPath (Join-Path $AppPayload "licenses\$licenseName") -Algorithm SHA256).Hash
        $sourceHash = (Get-FileHash -LiteralPath (Join-Path $Repo $licenseName) -Algorithm SHA256).Hash
        if ($stagedHash -ne $sourceHash) {
            throw ("Staged license file does not match the repository copy: {0}" -f $licenseName)
        }
    }

    Write-Host 'yt-dlp, ffmpeg, WebView2 installer, bundle, self-contained app/service, runtimes, license files and setup helpers are staged.'
}

if (-not (Test-Path -LiteralPath $MsiPath)) {
    throw "The MSI was not produced: $MsiPath"
}

Invoke-Step 'Generate update-windows.json (Windows update feed)' {
    $msi = Get-Item -LiteralPath $MsiPath
    $msiSha256 = (Get-FileHash -LiteralPath $MsiPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $updateFeed = [ordered]@{
        versionName = $Version
        msiUrl = 'YtUnblock-Setup.msi'
        sha256 = $msiSha256
        size = [int64]$msi.Length
        notes = $Notes
    }
    $updateFeedPath = Join-Path $Dist 'update-windows.json'
    $updateFeedJson = ($updateFeed | ConvertTo-Json -Depth 4)
    [System.IO.File]::WriteAllText($updateFeedPath, $updateFeedJson + "`n", (New-Object System.Text.UTF8Encoding($false)))

    # Verify the written file is valid JSON and round-trips the MSI identity.
    $written = Get-Content -LiteralPath $updateFeedPath -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($written.versionName -ne $Version -or $written.msiUrl -ne 'YtUnblock-Setup.msi' -or
        ([string]$written.sha256).ToLowerInvariant() -ne $msiSha256 -or [int64]$written.size -ne [int64]$msi.Length) {
        throw "Generated update-windows.json does not match MSI $MsiPath."
    }
    $bytes = [System.IO.File]::ReadAllBytes($updateFeedPath)
    if ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) {
        throw 'update-windows.json must be written without a UTF-8 BOM.'
    }
    $buildLabel = if ([string]::IsNullOrWhiteSpace($UpdateFeedUrl)) { 'не задан' } else { $UpdateFeedUrl }
    Write-Host ("Version {0}, SHA-256 {1}, size {2} bytes, UpdateFeedUrl: {3}" -f $Version, $msiSha256, $msi.Length, $buildLabel)
}

$msi = Get-Item -LiteralPath $MsiPath
$updateFeedPath = Join-Path $Dist 'update-windows.json'
Write-Host ''
Write-Host ('Installer: {0} ({1:N1} MB)' -f $msi.FullName, ($msi.Length / 1MB)) -ForegroundColor Green
Write-Host ('Update feed: {0}' -f $updateFeedPath) -ForegroundColor Green
