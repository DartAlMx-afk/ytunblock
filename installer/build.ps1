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
    [switch]$SkipPublish
)

$ErrorActionPreference = 'Stop'

$Here = Split-Path -Parent $PSCommandPath
$Repo = Split-Path -Parent $Here
$Payload = Join-Path $Here 'payload'
$AppPayload = Join-Path $Payload 'app'
$BundlePayload = Join-Path $Payload 'bundle'
$Dist = Join-Path $Here 'dist'
$MsiPath = Join-Path $Dist 'YtUnblock-Setup.msi'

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

        & dotnet publish (Join-Path $Repo 'src\YtUnblock.App\YtUnblock.App.csproj') `
            -c $Configuration -r win-x64 --self-contained true -p:PublishSingleFile=false `
            "-p:Version=$Version" -p:DebugType=None -p:DebugSymbols=false `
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

        & dotnet publish (Join-Path $Repo 'src\YtUnblock.Service\YtUnblock.Service.csproj') `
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
            & dotnet publish (Join-Path $Repo 'src\YtUnblock.Service\YtUnblock.Service.csproj') `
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

Invoke-Step 'Stage installer helpers' {
    $setupDir = Join-Path $AppPayload 'setup'
    New-Item -ItemType Directory -Force -Path $setupDir | Out-Null
    Copy-Item -LiteralPath (Join-Path $Here 'ca\service-ca.ps1') -Destination (Join-Path $setupDir 'service-ca.ps1') -Force
    Copy-Item -LiteralPath (Join-Path $Here 'ca\webview2-prereq.ps1') -Destination (Join-Path $setupDir 'webview2-prereq.ps1') -Force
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

    $size = (Get-Item -LiteralPath $ffmpegDest).Length
    if ($size -lt 50MB) {
        throw "ffmpeg.exe looks truncated: $size bytes (expected > 50 MB)"
    }

    Write-Host ("ffmpeg.exe staged: {0:N1} MB" -f ($size / 1MB))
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

    $size = (Get-Item -LiteralPath $webView2Dest).Length
    if ($size -lt 100MB) {
        throw "MicrosoftEdgeWebView2RuntimeInstallerX64.exe looks truncated: $size bytes (expected > 100 MB)"
    }

    Write-Host ("WebView2 Standalone Installer staged: {0:N1} MB" -f ($size / 1MB))
}

Invoke-Step 'Stage yt-dlp' {
    $ytDlpSource = Join-Path $Repo 'tools\yt-dlp.exe'
    if (-not (Test-Path -LiteralPath $ytDlpSource)) {
        throw "tools\yt-dlp.exe not found: $ytDlpSource"
    }

    $toolsDir = Join-Path $AppPayload 'tools'
    New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
    Copy-Item -LiteralPath $ytDlpSource -Destination (Join-Path $toolsDir 'yt-dlp.exe') -Force

    $size = (Get-Item -LiteralPath (Join-Path $toolsDir 'yt-dlp.exe')).Length
    if ($size -lt 1MB) {
        throw "yt-dlp.exe looks truncated: $size bytes"
    }

    Write-Host ("yt-dlp.exe staged: {0:N1} MB" -f ($size / 1MB))
}

Invoke-Step 'Stage zapret bundle' {
    if ([string]::IsNullOrWhiteSpace($BundleSource)) {
        $candidates = @(
            (Join-Path $env:ProgramData 'YtUnblock\bundle'),
            (Join-Path ([Environment]::GetFolderPath('UserProfile')) 'Downloads\zapret-discord-youtube-1.10.4\zapret-discord-youtube-1.10.4'),
            $BundlePayload
        )

        foreach ($candidate in $candidates) {
            if (Test-Path (Join-Path $candidate 'bin\winws.exe')) {
                $BundleSource = $candidate
                break
            }
        }
    }

    if ([string]::IsNullOrWhiteSpace($BundleSource) -or -not (Test-Path -LiteralPath (Join-Path $BundleSource 'bin\winws.exe'))) {
        throw 'zapret bundle not found. Pass -BundleSource <folder with bin\winws.exe>.'
    }

    $bundleSourceFull = [System.IO.Path]::GetFullPath($BundleSource).TrimEnd('\')
    $bundlePayloadFull = [System.IO.Path]::GetFullPath($BundlePayload).TrimEnd('\')
    Write-Host "Bundle source: $BundleSource"

    if ($bundleSourceFull -ieq $bundlePayloadFull) {
        foreach ($sub in @('bin', 'lists')) {
            if (-not (Test-Path -LiteralPath (Join-Path $BundlePayload $sub))) {
                throw "The staged bundle is missing '$sub'."
            }
        }

        Write-Host 'Bundle is already staged in payload; keeping it.'
    }
    else {
        if (Test-Path -LiteralPath $BundlePayload) {
            Remove-Item -LiteralPath $BundlePayload -Recurse -Force
        }

        New-Item -ItemType Directory -Force -Path $BundlePayload | Out-Null
        foreach ($sub in @('bin', 'lists')) {
            if (-not (Test-Path -LiteralPath (Join-Path $BundleSource $sub))) {
                throw "The bundle is missing '$sub'."
            }

            Copy-Item -LiteralPath (Join-Path $BundleSource $sub) -Destination $BundlePayload -Recurse -Force
        }
    }

    if (-not (Test-Path -LiteralPath (Join-Path $BundlePayload 'bin\winws.exe'))) {
        throw 'Copying the bundle failed: bin\winws.exe is missing in the payload.'
    }
}

Invoke-Step 'Generate license RTF' {
    $licenseText = @'
YtUnblock - лицензия и отказ от гарантий

YtUnblock - инструмент личного доступа к контенту на своём устройстве.
Он не является средством обхода блокировок для распространения, не обещает
анонимности и не заменяет VPN. Используя приложение, соблюдайте условия
сервисов, к которым обращаетесь, и законодательство своей страны.

Программа поставляется "как есть", без каких-либо гарантий. Автор не несёт
ответственности за последствия использования, включая блокировки аккаунтов
или претензии третьих лиц.

В составе установки используются компоненты третьих лиц:
- zapret (bol-van) - MIT;
- WinDivert - LGPLv3;
- Flowseal bundle - MIT;
- yt-dlp - Unlicense;
- ffmpeg - LGPL/GPL (сборка third-party);
- Microsoft .NET Runtime - MIT;
- Microsoft Edge WebView2 Runtime - проприетарный компонент Microsoft.
Бинарные файлы принадлежат их авторам и распространяются на условиях
их лицензий.
'@
    New-Rtf -Text $licenseText -Path (Join-Path $Here 'license.rtf')
}

Invoke-Step 'Embed close-app script (base64 for -EncodedCommand)' {
    $scriptPath = Join-Path $Here 'ca\close-app.ps1'
    $scriptText = Get-Content -LiteralPath $scriptPath -Raw -Encoding UTF8
    $base64 = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($scriptText))

    $generatedDir = Join-Path $Here 'generated'
    New-Item -ItemType Directory -Force -Path $generatedDir | Out-Null
    $wxiPath = Join-Path $generatedDir 'close-app.wxi'

    $content = '<?xml version="1.0" encoding="utf-8"?>' + "`r`n" +
        '<Include>' + "`r`n" +
        '  <!-- Generated by build.ps1 from ca\close-app.ps1. Do not edit. -->' + "`r`n" +
        '  <?define CloseAppBase64 = "' + $base64 + '" ?>' + "`r`n" +
        '</Include>' + "`r`n"

    Set-Content -LiteralPath $wxiPath -Value $content -Encoding UTF8
    Write-Host ("close-app.ps1 embedded: {0:N0} chars, base64 {1:N0} chars" -f $scriptText.Length, $base64.Length)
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
        '-d', "LicenseRtf=$licensePath",
        '-d', "AppExe=$appExe",
        '-o', $MsiPath
    )

    & wix @wixArgs
    if ($LASTEXITCODE -ne 0) { throw 'wix build failed.' }
}

Invoke-Step 'Validate MSI (ICE; ICE43/ICE57 are per-machine shortcut false positives)' {
    & wix msi validate -sice ICE43 -sice ICE57 $MsiPath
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

    $caPath = Join-Path $Here 'ca\service-ca.ps1'
    $caText = Get-Content -LiteralPath $caPath -Raw
    if ($caText -match '(?i)sc\.exe\s+config') {
        throw 'ca\service-ca.ps1 still calls sc.exe config.'
    }

    # The WiX Restart Manager action calls back into the MSI script and cannot
    # run outside InstallInitialize..InstallFinalize. Scheduling it in the UI
    # sequence fails the live install with error 2762 and then 1603.
    $sequence = @{}
    $view = $db.OpenView('SELECT Action,Sequence FROM InstallExecuteSequence')
    $null = $view.Execute()
    while ($record = $view.Fetch()) {
        $sequence[$record.StringData(1)] = $record.IntegerData(2)
    }

    $view = $db.OpenView('SELECT Action,Sequence FROM InstallUISequence')
    $null = $view.Execute()
    while ($record = $view.Fetch()) {
        $action = $record.StringData(1)
        if ($action -match '^Wix4CloseApplications') {
            throw ("'{0}' is scheduled in InstallUISequence; Windows Installer rejects it with error 2762." -f $action)
        }

        if ($action -eq 'CloseAppBeforeUpgrade' -or $action -eq 'CloseAppBeforeInstall' -or $action -eq 'CloseAppBeforeRemove' -or $action -eq 'EnsureWebView2') {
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

    foreach ($action in @('Wix4CloseApplications_X64', 'CloseAppBeforeInstall', 'CloseAppBeforeRemove')) {
        if (-not $sequence.ContainsKey($action)) {
            continue
        }

        if ($sequence[$action] -le $sequence['InstallInitialize'] -or $sequence[$action] -ge $sequence['InstallFinalize']) {
            throw ("'{0}' is sequenced at {1}, outside InstallInitialize..InstallFinalize." -f $action, $sequence[$action])
        }
    }

    if ($sequence['Wix4CloseApplications_X64'] -and -not $sequence['InstallInitialize']) {
        throw 'InstallInitialize is missing from the execute sequence.'
    }

    if (-not $sequence.ContainsKey('CloseAppBeforeUpgrade')) {
        throw 'CloseAppBeforeUpgrade is missing: the 1.1.1 taskkill would run before the app closes.'
    }

    if ($sequence['CloseAppBeforeUpgrade'] -ge $sequence['RemoveExistingProducts']) {
        throw ("CloseAppBeforeUpgrade ({0}) must run before RemoveExistingProducts ({1})." -f $sequence['CloseAppBeforeUpgrade'], $sequence['RemoveExistingProducts'])
    }

    if ($sequence['CloseAppBeforeUpgrade'] -ge $sequence['InstallFiles']) {
        throw 'CloseAppBeforeUpgrade must run before InstallFiles.'
    }

    Write-Host ("Sequence: upgrade-close={0}, close-before-install={1}, close-apps={2}, install-files={3}, ensure-webview2={4}, configure-service={5}, close-before-remove={6}, remove-files={7}, install-init={8}, install-final={9}" -f `
            $sequence['CloseAppBeforeUpgrade'], $sequence['CloseAppBeforeInstall'], $sequence['Wix4CloseApplications_X64'], $sequence['InstallFiles'], `
            $sequence['EnsureWebView2'], $sequence['ConfigureService'], `
            $sequence['CloseAppBeforeRemove'], $sequence['RemoveFiles'], $sequence['InstallInitialize'], $sequence['InstallFinalize'])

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

    if ($Version -eq '1.2.1' -and $props['ProductCode'] -eq '{30840201-2F40-4D70-AA92-F38C48E9CC5D}') {
        throw 'ProductCode was not regenerated: it still matches the 1.2.0 package.'
    }

    if ($Version -eq '1.2.1' -and $props['ProductCode'] -eq '{CE104D94-3A62-4982-87F5-8ECF9E2ECA9C}') {
        throw 'ProductCode was not regenerated: it still matches the 1.1.2 package.'
    }

    if ($Version -eq '1.2.1' -and $props['ProductCode'] -eq '{031A9E52-EACB-4FF1-AF49-305CB5A1CCDD}') {
        throw 'ProductCode was not regenerated: it still matches the 1.1.1 package.'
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
    $serviceVersion = (Get-Item -LiteralPath $serviceExe).VersionInfo.ProductVersion
    if ($serviceVersion -ne $Version) {
        throw ("Service version is '{0}', expected '{1}'." -f $serviceVersion, $Version)
    }

    $appExe = Join-Path $Payload 'app\YtUnblock.exe'
    $appVersion = (Get-Item -LiteralPath $appExe).VersionInfo.ProductVersion
    if ($appVersion -ne $Version) {
        throw ("Application version is '{0}', expected '{1}'." -f $appVersion, $Version)
    }

    Write-Host 'yt-dlp, ffmpeg, WebView2 installer, bundle, self-contained app/service, runtimes and setup helpers are staged.'
}

if (-not (Test-Path -LiteralPath $MsiPath)) {
    throw "The MSI was not produced: $MsiPath"
}

$msi = Get-Item -LiteralPath $MsiPath
Write-Host ''
Write-Host ('Installer: {0} ({1:N1} MB)' -f $msi.FullName, ($msi.Length / 1MB)) -ForegroundColor Green
