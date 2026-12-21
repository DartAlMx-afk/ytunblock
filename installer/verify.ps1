<#
    Verifies installer\dist\YtUnblock-Setup.msi without UAC:

      * package identity: ProductCode, ProductVersion, UpgradeCode, Upgrade range;
      * custom actions: no direct taskkill, no sc.exe config, full close-app payload,
        EnsureWebView2 deferred/elevated, no .NET detection action;
      * sequence: EnsureWebView2 after InstallFiles and before ConfigureService,
        close before InstallFiles/RemoveFiles, no WebView2/.NET launch conditions;
      * shortcuts: uninstall shortcut points to msiexec /x [ProductCode];
      * payload: MSI File table contains self-contained app/service, service\runtimes,
        tools (yt-dlp, ffmpeg), WebView2 prereq installer, bundle, setup;
      * administrative install (msiexec /a) into %TEMP%\opencode\ytunblock-admin,
        then file versions (1.2.1), required files and SHA-256.

    Exit code is non-zero on the first failed check.
#>
[CmdletBinding()]
param(
    [string]$MsiPath = '',
    [string]$ExpectedVersion = '1.2.1',
    [string]$AdminTarget = ''
)

$ErrorActionPreference = 'Stop'

$Here = Split-Path -Parent $PSCommandPath
if ([string]::IsNullOrWhiteSpace($MsiPath)) {
    $MsiPath = Join-Path $Here 'dist\YtUnblock-Setup.msi'
}

$MsiPath = (Resolve-Path -LiteralPath $MsiPath).Path
if ([string]::IsNullOrWhiteSpace($AdminTarget)) {
    $AdminTarget = Join-Path $env:TEMP 'opencode\ytunblock-admin'
}

$script:Failed = 0

function Check([string]$Name, [scriptblock]$Test) {
    try {
        $result = & $Test
        if ($result -eq $false) {
            throw 'returned false'
        }

        Write-Host ("  OK   {0}" -f $Name) -ForegroundColor Green
    }
    catch {
        $script:Failed++
        Write-Host ("  FAIL {0}: {1}" -f $Name, $_.Exception.Message) -ForegroundColor Red
    }
}

function Open-MsiDatabase {
    $installer = New-Object -ComObject WindowsInstaller.Installer
    return $installer.OpenDatabase($MsiPath, 0)
}

function Get-MsiRows([string]$Query, [int]$Columns = 8) {
    $db = Open-MsiDatabase
    $view = $db.OpenView($Query)
    $null = $view.Execute()
    $rows = @()
    while ($record = $view.Fetch()) {
        $values = @()
        for ($i = 1; $i -le $Columns; $i++) {
            $values += $record.StringData($i)
        }

        $rows += , $values
    }

    return $rows
}

Write-Host ''
Write-Host ("Verifying {0}" -f $MsiPath) -ForegroundColor Cyan

$db = Open-MsiDatabase

# ---------------------------------------------------------------- identity
$props = @{}
foreach ($row in (Get-MsiRows "SELECT Property,Value FROM Property WHERE Property='ProductCode' OR Property='ProductVersion' OR Property='UpgradeCode' OR Property='ProductName' OR Property='Manufacturer'" 2)) {
    $props[$row[0]] = $row[1]
}

Check 'ProductVersion is 1.2.1' { $props['ProductVersion'] -eq $ExpectedVersion }
Check 'ProductCode is the 1.2.1 code' { $props['ProductCode'] -eq '{5FEF9ADB-FC20-4C9E-AA9C-4F40E8D2A104}' }
Check 'ProductCode differs from 1.2.0' { $props['ProductCode'] -ne '{30840201-2F40-4D70-AA92-F38C48E9CC5D}' }
Check 'ProductCode differs from 1.1.2' { $props['ProductCode'] -ne '{CE104D94-3A62-4982-87F5-8ECF9E2ECA9C}' }
Check 'ProductCode differs from 1.1.1' { $props['ProductCode'] -ne '{031A9E52-EACB-4FF1-AF49-305CB5A1CCDD}' }
Check 'UpgradeCode is unchanged' { $props['UpgradeCode'] -eq '{9BEAD1B7-090D-445C-B3CC-375064D2A46F}' }
Check 'Name and manufacturer' { $props['ProductName'] -eq 'YtUnblock' -and $props['Manufacturer'] -eq 'YtUnblock' }

$upgrade = Get-MsiRows 'SELECT VersionMin,VersionMax,Language,Attributes,UpgradeCode FROM Upgrade' 5
Check 'Upgrade table detects versions below 1.2.1 (1.0.0-1.2.0)' {
    @($upgrade | Where-Object { [string]::IsNullOrEmpty($_[0]) -and $_[1] -eq '1.2.1' }).Count -eq 1
}
Check 'Upgrade table blocks versions above 1.2.1' {
    @($upgrade | Where-Object { $_[0] -eq '1.2.1' }).Count -eq 1
}
Check 'Upgrade rows use the unchanged UpgradeCode' {
    @($upgrade | Where-Object { $_[4] -eq '{9BEAD1B7-090D-445C-B3CC-375064D2A46F}' }).Count -eq @($upgrade).Count
}
$upgrade | ForEach-Object { Write-Host ("       upgrade row: min='{0}' max='{1}' attrs={2}" -f $_[0], $_[1], $_[3]) }

$installedKey = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{CE104D94-3A62-4982-87F5-8ECF9E2ECA9C}'
$installed = Get-ItemProperty -LiteralPath $installedKey -ErrorAction SilentlyContinue
if ($installed) {
    Write-Host ("       installed 1.1.2: DisplayVersion={0} (must be below 1.2.1 and inside the upgrade range)" -f $installed.DisplayVersion)
}

# -------------------------------------------------------------- custom actions
$actions = @{}
foreach ($row in (Get-MsiRows 'SELECT Action,Type,Source,Target FROM CustomAction' 4)) {
    $actions[$row[0]] = $row
}

$caText = ($actions.Values | ForEach-Object { $_[3] }) -join "`n"
Check 'no backslash-before-quote in any CustomAction' { $caText -notmatch '\\"' }
Check 'no sc.exe config in any CustomAction' { $caText -notmatch '(?i)sc\.exe\s+config' }
Check 'no direct taskkill CustomAction (BUG-41)' { $caText -notmatch '(?i)taskkill' }
Check 'WixCloseApplications is present' { $actions.ContainsKey('Wix4CloseApplications_X64') }
Check 'CloseAppBeforeInstall is deferred and elevated' {
    $row = $actions['CloseAppBeforeInstall']
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0
}
Check 'embedded close-app command is complete' {
    $target = $actions['SetCloseAppBeforeInstall'][3]
    $target.Length -gt 6000 -and $target -match '-EncodedCommand\s+[A-Za-z0-9+/=]{100,}$'
}
Check 'DetectDotNetDesktop10 custom action is gone' { -not $actions.ContainsKey('DetectDotNetDesktop10') }
Check 'EnsureWebView2 is a deferred, elevated WixQuietExec action' {
    $row = $actions['EnsureWebView2']
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0
}
Check 'EnsureWebView2 runs the bundled setup script with -File' {
    $row = $actions['SetEnsureWebView2']
    $row -and $row[3] -match '-File' -and $row[3] -match 'webview2-prereq\.ps1' -and $row[3] -notmatch '-EncodedCommand'
}
Check 'WixCloseApplications targets YtUnblock.exe with a 5 s soft close' {
    $rows = @(Get-MsiRows 'SELECT CloseApplication,Target,Condition,Attributes,Timeout,TerminateExitCode FROM Wix4CloseApplication' 6)
    $row = $rows | Where-Object { $_[1] -eq 'YtUnblock.exe' }
    $row -and $row[4] -eq '5000' -and $row[2] -eq 'UILevel >= 3'
}
Check 'embedded close-app script matches ca\close-app.ps1' {
    $target = $actions['SetCloseAppBeforeInstall'][3]
    $base64 = [regex]::Match($target, '-EncodedCommand\s+([A-Za-z0-9+/=]+)$').Groups[1].Value
    $decoded = [Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($base64))
    $source = Get-Content -LiteralPath (Join-Path $Here 'ca\close-app.ps1') -Raw
    $decoded.Trim() -eq $source.Trim()
}
Check 'CloseAppBeforeUpgrade is an immediate type 34 action with the full script' {
    $row = $actions['CloseAppBeforeUpgrade']
    $row -and (([int]$row[1]) -band 0x3F) -eq 34 -and $row[3].Length -gt 6000 -and $row[3] -match '-EncodedCommand\s+[A-Za-z0-9+/=]{100,}$'
}

# ------------------------------------------------------------------- sequence
$execute = @{}
foreach ($row in (Get-MsiRows 'SELECT Action,Sequence,Condition FROM InstallExecuteSequence' 3)) {
    $execute[$row[0]] = [int]$row[1]
}

$ui = @{}
foreach ($row in (Get-MsiRows 'SELECT Action,Sequence,Condition FROM InstallUISequence' 3)) {
    $ui[$row[0]] = [int]$row[1]
}

Check 'DetectDotNetDesktop10 is not scheduled in either sequence' {
    -not $execute.ContainsKey('DetectDotNetDesktop10') -and -not $ui.ContainsKey('DetectDotNetDesktop10')
}
Check 'EnsureWebView2 runs after InstallFiles and before ConfigureService' {
    $execute.ContainsKey('EnsureWebView2') -and
    $execute['EnsureWebView2'] -gt $execute['InstallFiles'] -and
    $execute['EnsureWebView2'] -lt $execute['ConfigureService']
}
Check 'EnsureWebView2 runs between InstallInitialize and InstallFinalize' {
    $execute['EnsureWebView2'] -gt $execute['InstallInitialize'] -and
    $execute['EnsureWebView2'] -lt $execute['InstallFinalize']
}
Check 'EnsureWebView2 is not scheduled in InstallUISequence' { -not $ui.ContainsKey('EnsureWebView2') }
Check 'application is closed before InstallFiles' {
    $close = [math]::Min($execute['CloseAppBeforeInstall'], $execute['Wix4CloseApplications_X64'])
    $close -lt $execute['InstallFiles']
}
Check 'application is closed before RemoveFiles' {
    $execute['CloseAppBeforeRemove'] -lt $execute['RemoveFiles']
}
Check 'upgrade closes the application before RemoveExistingProducts' {
    $execute.ContainsKey('CloseAppBeforeUpgrade') -and
    $execute['CloseAppBeforeUpgrade'] -lt $execute['RemoveExistingProducts'] -and
    $execute['CloseAppBeforeUpgrade'] -lt $execute['InstallFiles']
}
Check 'no CloseApplications action in InstallUISequence (error 2762)' {
    @($ui.Keys | Where-Object { $_ -match '^Wix4CloseApplications' }).Count -eq 0
}
Check 'CloseApplications runs between InstallInitialize and InstallFinalize' {
    $execute['Wix4CloseApplications_X64'] -gt $execute['InstallInitialize'] -and
    $execute['Wix4CloseApplications_X64'] -lt $execute['InstallFinalize']
}
Check 'close actions are not scheduled in the UI sequence' {
    @($ui.Keys | Where-Object { $_ -match '^CloseAppBefore' }).Count -eq 0
}
Write-Host ("       sequences: upgradeClose={0} closeInstall={1} closeApps={2} installFiles={3} ensureWebView2={4} configureService={5} closeRemove={6} removeFiles={7} init={8} final={9}" -f `
        $execute['CloseAppBeforeUpgrade'], $execute['CloseAppBeforeInstall'], $execute['Wix4CloseApplications_X64'], $execute['InstallFiles'], `
        $execute['EnsureWebView2'], $execute['ConfigureService'], `
        $execute['CloseAppBeforeRemove'], $execute['RemoveFiles'], $execute['InstallInitialize'], $execute['InstallFinalize'])

# -------------------------------------------------------------- launch conditions
$conditions = @(Get-MsiRows 'SELECT Condition,Description FROM LaunchCondition' 2)
Check 'no .NET launch conditions remain' {
    @($conditions | Where-Object { $_[0] -match '(?i)DOTNET|\.NET' -or $_[1] -match '\.NET' }).Count -eq 0
}
Check 'no WebView2 launch condition remains' {
    @($conditions | Where-Object { $_[0] -match '(?i)WEBVIEW2' -or $_[1] -match 'WebView2' }).Count -eq 0
}
Check 'only the downgrade-block launch condition remains' {
    $conditions.Count -eq 1 -and $conditions[0][0] -eq 'NOT WIX_DOWNGRADE_DETECTED'
}
$conditions | ForEach-Object { Write-Host ("       condition: {0}" -f $_[1].Replace("`n", ' / ')) }

$allProperties = @(Get-MsiRows 'SELECT Property,Value FROM Property' 2)
$searches = @($allProperties | Where-Object { $_[0] -match '^(DOTNET|WEBVIEW2)' })
Check 'no .NET/WebView2 AppSearch properties remain' { $searches.Count -eq 0 }

# ------------------------------------------------------------------ shortcuts
# WiX stores shortcut names as "<row id>|<visible name>"; the installer strips
# the prefix, so compare only the part after the pipe.
$shortcuts = Get-MsiRows 'SELECT Shortcut,Directory_,Name,Component_,Target,Arguments FROM Shortcut' 6
$shortcutRows = @($shortcuts | ForEach-Object {
        [pscustomobject]@{
            Id        = $_[0]
            Directory = $_[1]
            Name      = ($_[2] -split '\|')[-1]
            Component = $_[3]
            Target    = $_[4]
            Arguments = $_[5]
        }
    })

Check 'start menu starts the application' {
    @($shortcutRows | Where-Object {
            $_.Name -eq 'YtUnblock' -and $_.Directory -eq 'AppProgramMenuDir' -and $_.Target -eq '[INSTALLDIR]YtUnblock.exe'
        }).Count -eq 1
}
Check 'start menu has "Удалить YtUnblock" -> msiexec /x [ProductCode]' {
    @($shortcutRows | Where-Object {
            $_.Name -eq 'Удалить YtUnblock' -and $_.Target -eq '[System64Folder]msiexec.exe' -and $_.Arguments -eq '/x [ProductCode]'
        }).Count -eq 1
}
Check 'uninstall shortcut is in the same Start menu folder' {
    $uninstall = @($shortcutRows | Where-Object { $_.Name -eq 'Удалить YtUnblock' })
    $uninstall.Count -eq 1 -and $uninstall[0].Directory -eq 'AppProgramMenuDir'
}
$shortcutRows | ForEach-Object { Write-Host ("       shortcut: '{0}' dir={1} target={2} args='{3}'" -f $_.Name, $_.Directory, $_.Target, $_.Arguments) }

# -------------------------------------------------------------------- payload
# FileName is stored as "<8.3 short name>|<long name>" when they differ.
$files = Get-MsiRows 'SELECT File,FileName,FileSize,Version,Component_ FROM File' 5
$fileRows = @($files | ForEach-Object {
        [pscustomobject]@{
            Id       = $_[0]
            Name     = ($_[1] -split '\|')[-1]
            Size     = $_[2]
            Version  = $_[3]
            Component = $_[4]
        }
    })

Check 'service runtime DLLs are in the File table' {
    @($fileRows | Where-Object { $_.Name -eq 'System.Diagnostics.EventLog.dll' -and $_.Version -match '^10\.0\.' }).Count -ge 2
}
Check 'ServiceController DLL is in the File table' {
    @($fileRows | Where-Object { $_.Name -eq 'System.ServiceProcess.ServiceController.dll' }).Count -ge 2
}
Check 'self-contained app and service runtime (coreclr.dll) are in the File table' {
    @($fileRows | Where-Object { $_.Name -eq 'coreclr.dll' }).Count -ge 2
}
Check 'yt-dlp.exe is in the File table' { @($fileRows | Where-Object { $_.Name -eq 'yt-dlp.exe' }).Count -eq 1 }
Check 'ffmpeg.exe is in the File table' { @($fileRows | Where-Object { $_.Name -eq 'ffmpeg.exe' }).Count -eq 1 }
Check 'MicrosoftEdgeWebView2RuntimeInstallerX64.exe is in the File table' {
    @($fileRows | Where-Object { $_.Name -eq 'MicrosoftEdgeWebView2RuntimeInstallerX64.exe' }).Count -eq 1
}
Check 'winws.exe is in the File table' { @($fileRows | Where-Object { $_.Name -eq 'winws.exe' }).Count -ge 1 }
Check 'service-ca.ps1 is in the File table' { @($fileRows | Where-Object { $_.Name -eq 'service-ca.ps1' }).Count -eq 1 }
Check 'webview2-prereq.ps1 is in the File table' { @($fileRows | Where-Object { $_.Name -eq 'webview2-prereq.ps1' }).Count -eq 1 }
Check 'WebView2Loader native runtime is in the File table' { @($fileRows | Where-Object { $_.Name -eq 'WebView2Loader.dll' }).Count -ge 2 }
Check 'no .pdb debug symbols in the package' { @($fileRows | Where-Object { $_.Name -like '*.pdb' }).Count -eq 0 }
Write-Host ("       File table rows: {0}" -f $fileRows.Count)

# ------------------------------------------------------ administrative install
Write-Host ''
Write-Host ("Administrative install -> {0}" -f $AdminTarget) -ForegroundColor Cyan
if (Test-Path -LiteralPath $AdminTarget) {
    Remove-Item -LiteralPath $AdminTarget -Recurse -Force
}

New-Item -ItemType Directory -Force -Path $AdminTarget | Out-Null
$logPath = Join-Path $env:TEMP 'opencode\ytunblock-admin-install.log'

$arguments = @('/a', ('"' + $MsiPath + '"'), '/qn', ('TARGETDIR="' + $AdminTarget + '"'), '/l*v', ('"' + $logPath + '"'))
$process = Start-Process -FilePath 'msiexec.exe' -ArgumentList $arguments -Wait -PassThru
Check ('msiexec /a succeeded (exit {0})' -f $process.ExitCode) { $process.ExitCode -eq 0 }

# msiexec /a maps ProgramFiles64Folder and CommonAppDataFolder below TARGETDIR.
$appRoot = Join-Path $AdminTarget 'PFiles64\YtUnblock'
$bundleRoot = Join-Path $AdminTarget 'CommApp\YtUnblock\bundle'

Check 'self-contained app runtime (coreclr.dll, hostfxr.dll) extracted' {
    (Test-Path -LiteralPath (Join-Path $appRoot 'coreclr.dll') -PathType Leaf) -and
    (Test-Path -LiteralPath (Join-Path $appRoot 'hostfxr.dll') -PathType Leaf) -and
    (Test-Path -LiteralPath (Join-Path $appRoot 'hostpolicy.dll') -PathType Leaf)
}
Check 'self-contained service runtime (coreclr.dll, hostfxr.dll) extracted' {
    (Test-Path -LiteralPath (Join-Path $appRoot 'service\coreclr.dll') -PathType Leaf) -and
    (Test-Path -LiteralPath (Join-Path $appRoot 'service\hostfxr.dll') -PathType Leaf) -and
    (Test-Path -LiteralPath (Join-Path $appRoot 'service\hostpolicy.dll') -PathType Leaf)
}
Check 'service\YtUnblock.Service.exe extracted' { Test-Path -LiteralPath (Join-Path $appRoot 'service\YtUnblock.Service.exe') -PathType Leaf }
Check 'service\runtimes\win\lib\net10.0 extracted' {
    (Test-Path -LiteralPath (Join-Path $appRoot 'service\runtimes\win\lib\net10.0\System.Diagnostics.EventLog.dll') -PathType Leaf) -and
    (Test-Path -LiteralPath (Join-Path $appRoot 'service\runtimes\win\lib\net10.0\System.ServiceProcess.ServiceController.dll') -PathType Leaf)
}
Check 'app runtimes\win-x64\native extracted' { Test-Path -LiteralPath (Join-Path $appRoot 'runtimes\win-x64\native\WebView2Loader.dll') -PathType Leaf }
Check 'tools\yt-dlp.exe extracted' { Test-Path -LiteralPath (Join-Path $appRoot 'tools\yt-dlp.exe') -PathType Leaf }
Check 'tools\ffmpeg.exe extracted (> 50 MB)' {
    $p = Join-Path $appRoot 'tools\ffmpeg.exe'
    (Test-Path -LiteralPath $p -PathType Leaf) -and ((Get-Item -LiteralPath $p).Length -gt 50MB)
}
Check 'prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe extracted (> 100 MB)' {
    $p = Join-Path $appRoot 'prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe'
    (Test-Path -LiteralPath $p -PathType Leaf) -and ((Get-Item -LiteralPath $p).Length -gt 100MB)
}
Check 'bundle\bin\winws.exe extracted' { Test-Path -LiteralPath (Join-Path $bundleRoot 'bin\winws.exe') -PathType Leaf }
Check 'bundle\lists\list-google.txt extracted' { Test-Path -LiteralPath (Join-Path $bundleRoot 'lists\list-google.txt') -PathType Leaf }
Check 'setup\service-ca.ps1 extracted' { Test-Path -LiteralPath (Join-Path $appRoot 'setup\service-ca.ps1') -PathType Leaf }
Check 'setup\webview2-prereq.ps1 extracted and matches ca source' {
    $p = Join-Path $appRoot 'setup\webview2-prereq.ps1'
    (Test-Path -LiteralPath $p -PathType Leaf) -and
    ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -eq (Get-FileHash -LiteralPath (Join-Path $Here 'ca\webview2-prereq.ps1') -Algorithm SHA256).Hash)
}

$versionChecks = @(
    @{ Path = 'YtUnblock.exe'; Expected = $ExpectedVersion },
    @{ Path = 'YtUnblock.dll'; Expected = $ExpectedVersion },
    @{ Path = 'service\YtUnblock.Service.exe'; Expected = $ExpectedVersion },
    @{ Path = 'service\YtUnblock.Service.dll'; Expected = $ExpectedVersion }
)

foreach ($check in $versionChecks) {
    $full = Join-Path $appRoot $check.Path
    Check ("{0} version is {1}" -f $check.Path, $check.Expected) {
        (Get-Item -LiteralPath $full).VersionInfo.ProductVersion -eq $check.Expected
    }
}

# ---------------------------------------------------------------------- hashes
Write-Host ''
$msi = Get-Item -LiteralPath $MsiPath
$msiHash = (Get-FileHash -LiteralPath $MsiPath -Algorithm SHA256).Hash
Write-Host ("MSI:    {0}" -f $msi.FullName)
Write-Host ("Size:   {0:N0} bytes ({1:N1} MB)" -f $msi.Length, ($msi.Length / 1MB))
Write-Host ("SHA256: {0}" -f $msiHash)
Write-Host ("Log:    {0}" -f $logPath)

$keyFiles = @(
    'YtUnblock.exe',
    'service\YtUnblock.Service.exe',
    'service\runtimes\win\lib\net10.0\System.Diagnostics.EventLog.dll',
    'tools\yt-dlp.exe',
    'tools\ffmpeg.exe',
    'prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe',
    'setup\service-ca.ps1',
    'setup\webview2-prereq.ps1'
)
foreach ($relative in $keyFiles) {
    $full = Join-Path $appRoot $relative
    if (Test-Path -LiteralPath $full) {
        Write-Host ("  {0,-70} {1,10:N0}  {2}" -f $relative, (Get-Item -LiteralPath $full).Length, (Get-FileHash -LiteralPath $full -Algorithm SHA256).Hash.Substring(0, 16))
    }
}

Write-Host ("  {0,-70} {1,10:N0}  {2}" -f 'bundle\bin\winws.exe', (Get-Item -LiteralPath (Join-Path $bundleRoot 'bin\winws.exe')).Length, (Get-FileHash -LiteralPath (Join-Path $bundleRoot 'bin\winws.exe') -Algorithm SHA256).Hash.Substring(0, 16))

Write-Host ''
if ($script:Failed -gt 0) {
    Write-Host ("FAILED: {0} check(s)" -f $script:Failed) -ForegroundColor Red
    exit 1
}

Write-Host 'All installer checks passed.' -ForegroundColor Green
exit 0
