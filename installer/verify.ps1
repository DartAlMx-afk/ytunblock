<#
    Verifies installer\dist\YtUnblock-Setup.msi without UAC:

      * package identity: deterministic ProductCode for ExpectedVersion,
        ProductVersion, UpgradeCode, Upgrade range;
      * custom actions: no direct taskkill, no sc.exe config, full close-app
        payload, CloseAppBeforeUpgrade silent-only, EnsureWebView2,
        PrepareProgramData, ConfigureService, RollbackService, CleanupUninstall
        Return=check and NOT UPGRADINGPRODUCTCODE;
      * sequence: WixCloseApplications after InstallInitialize and before
        RemoveExistingProducts (MajorUpgrade afterInstallInitialize),
        PrepareProgramData after RemoveExistingProducts and before InstallFiles,
        close-app actions only for UILevel < 3, EnsureWebView2 after InstallFiles
        and before ConfigureService, no .NET/WebView2 launch conditions;
      * UI: RemoveOptionsDlg is chained from MaintenanceTypeDlg.RemoveButton
        (highest Order NewDialog), Next -> VerifyReadyDlg, Back ->
        MaintenanceTypeDlg, and is not scheduled in InstallUISequence;
      * shortcuts: uninstall shortcut points to msiexec /x [ProductCode];
      * payload: File table contains self-contained app/service, runtimes,
        tools (yt-dlp, ffmpeg), WebView2 prereq installer, bundle, setup,
        licenses (LICENSE, THIRD_PARTY_NOTICES.txt);
      * administrative install (msiexec /a) into %TEMP%\opencode\ytunblock-admin,
        then file versions, required files, source/helper hashes and winws.exe
        hash check;
      * SHA-256 of MSI/APK against docs\RELEASE_<version>.md when the notes file
        and the hash are present; otherwise the mismatch of verification is
        stated explicitly.

    Exit code is non-zero when any check fails. Expects no elevated rights, but
    msiexec /a must be able to run in the current session.
#>
[CmdletBinding()]
param(
    [string]$MsiPath = '',
    [string]$ExpectedVersion = '1.2.1',
    [string]$AdminTarget = '',
    [string]$NotesFile = ''
)

$ErrorActionPreference = 'Stop'

$Here = Split-Path -Parent $PSCommandPath
$Repo = Split-Path -Parent $Here

$script:Failed = 0
$script:Checks = 0

trap {
    $script:Failed++
    Write-Host ("  FAIL (unhandled): {0}" -f $_.Exception.Message) -ForegroundColor Red
    Write-Host ("FAILED: {0} check(s), {1} passed." -f $script:Failed, [Math]::Max(0, $script:Checks - $script:Failed)) -ForegroundColor Red
    exit 1
}

if ($ExpectedVersion -notmatch '^\d+\.\d+\.\d+$') {
    throw "ExpectedVersion must be a three-part numeric version, got '$ExpectedVersion'."
}

if ([string]::IsNullOrWhiteSpace($MsiPath)) {
    $MsiPath = Join-Path $Here 'dist\YtUnblock-Setup.msi'
}
if (-not (Test-Path -LiteralPath $MsiPath -PathType Leaf)) {
    throw "MSI not found: $MsiPath"
}
$MsiPath = (Resolve-Path -LiteralPath $MsiPath).Path

if ([string]::IsNullOrWhiteSpace($NotesFile)) {
    $candidateNotes = Join-Path $Repo "docs\RELEASE_$ExpectedVersion.md"
    if (Test-Path -LiteralPath $candidateNotes -PathType Leaf) {
        $NotesFile = $candidateNotes
    }
}
elseif (-not [System.IO.Path]::IsPathRooted($NotesFile)) {
    $NotesFile = Join-Path $Repo $NotesFile
}

# ---- AdminTarget validation -------------------------------------------------
if ([string]::IsNullOrWhiteSpace($AdminTarget)) {
    $AdminTarget = Join-Path $env:TEMP 'opencode\ytunblock-admin'
}
$AdminTarget = $AdminTarget.Trim().Trim('"')
if ([string]::IsNullOrWhiteSpace($AdminTarget)) {
    throw 'AdminTarget must not be empty.'
}
try {
    $AdminTarget = [System.IO.Path]::GetFullPath($AdminTarget)
}
catch {
    throw "AdminTarget is not a valid path: $AdminTarget"
}
$AdminTarget = $AdminTarget.TrimEnd('\')
$driveRoot = [System.IO.Path]::GetPathRoot($AdminTarget).TrimEnd('\')
if ($AdminTarget.Length -le $driveRoot.Length) {
    throw "AdminTarget must not be a drive root: $AdminTarget"
}
$tempRoot = [System.IO.Path]::GetFullPath($env:TEMP).TrimEnd('\')
$tempBase = [System.IO.Path]::GetFullPath((Join-Path $env:TEMP 'opencode')).TrimEnd('\')
if ($AdminTarget -ieq $tempRoot -or $AdminTarget -ieq $tempBase -or $AdminTarget -ieq $driveRoot) {
    throw "AdminTarget must be a dedicated subfolder inside $tempBase, not the folder itself: $AdminTarget"
}
if (-not $AdminTarget.StartsWith($tempBase + '\', [StringComparison]::OrdinalIgnoreCase)) {
    throw "AdminTarget must be inside $tempBase (under %TEMP%\opencode): $AdminTarget"
}

$HistoricalProductCodes = [ordered]@{
    '1.2.1' = '5FEF9ADB-FC20-4C9E-AA9C-4F40E8D2A104'
    '1.2.0' = '30840201-2F40-4D70-AA92-F38C48E9CC5D'
    '1.1.2' = 'CE104D94-3A62-4982-87F5-8ECF9E2ECA9C'
    '1.1.1' = '031A9E52-EACB-4FF1-AF49-305CB5A1CCDD'
}

function Get-ExpectedProductCode([string]$Version) {
    if ($HistoricalProductCodes.Contains($Version)) {
        return $HistoricalProductCodes[$Version]
    }

    $namespace = [guid]'9BEAD1B7-090D-445C-B3CC-375064D2A46F'
    $nsBytes = $namespace.ToByteArray()
    $rfcBytes = [byte[]]@(
        $nsBytes[3], $nsBytes[2], $nsBytes[1], $nsBytes[0],
        $nsBytes[5], $nsBytes[4], $nsBytes[7], $nsBytes[6],
        $nsBytes[8], $nsBytes[9], $nsBytes[10], $nsBytes[11],
        $nsBytes[12], $nsBytes[13], $nsBytes[14], $nsBytes[15]
    )
    $nameBytes = [System.Text.Encoding]::UTF8.GetBytes('YtUnblock/' + $Version)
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

function Check([string]$Name, [scriptblock]$Test) {
    $script:Checks++
    try {
        $result = & $Test
        if ($result -is [array]) {
            if ($result.Count -eq 0) {
                throw 'returned empty result'
            }
            $value = if ($result.Count -eq 1) { $result[0] } else { $result }
        }
        else {
            $value = $result
        }

        if ($null -eq $value) {
            throw 'returned $null'
        }
        if ($value -is [string]) {
            if ([string]::IsNullOrWhiteSpace($value)) {
                throw 'returned empty string'
            }
        }
        elseif ($value -eq $false) {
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

function Get-NotesHash([string]$Text, [string]$FileName) {
    if ([string]::IsNullOrWhiteSpace($Text)) {
        return $null
    }

    foreach ($line in ($Text -split "`r?`n")) {
        if ($line.IndexOf($FileName, [StringComparison]::OrdinalIgnoreCase) -lt 0) {
            continue
        }

        $match = [regex]::Match($line, '`([0-9A-Fa-f]{64})`')
        if ($match.Success) {
            return $match.Groups[1].Value.ToUpperInvariant()
        }
    }

    return $null
}

Write-Host ''
Write-Host ("Verifying {0}" -f $MsiPath) -ForegroundColor Cyan
Write-Host ("Expected version: {0}; expected ProductCode: {{{1}}}" -f $ExpectedVersion, (Get-ExpectedProductCode -Version $ExpectedVersion))
Write-Host ("AdminTarget: {0}" -f $AdminTarget)

$db = Open-MsiDatabase

# ---------------------------------------------------------------- identity
$props = @{}
foreach ($row in (Get-MsiRows "SELECT Property,Value FROM Property WHERE Property='ProductCode' OR Property='ProductVersion' OR Property='UpgradeCode' OR Property='ProductName' OR Property='Manufacturer'" 2)) {
    $props[$row[0]] = $row[1]
}

$expectedProductCode = '{' + (Get-ExpectedProductCode -Version $ExpectedVersion) + '}'
Check ("ProductVersion is {0}" -f $ExpectedVersion) { $props['ProductVersion'] -eq $ExpectedVersion }
Check ("ProductCode is the deterministic code for {0}" -f $ExpectedVersion) { $props['ProductCode'] -eq $expectedProductCode }
foreach ($historical in $HistoricalProductCodes.GetEnumerator()) {
    if ($historical.Key -ne $ExpectedVersion) {
        $oldCode = '{' + $historical.Value + '}'
        $oldVersion = $historical.Key
        Check ("ProductCode differs from {0}" -f $oldVersion) { $props['ProductCode'] -ne $oldCode }
    }
}
Check 'UpgradeCode is unchanged' { $props['UpgradeCode'] -eq '{9BEAD1B7-090D-445C-B3CC-375064D2A46F}' }
Check 'Name and manufacturer' { $props['ProductName'] -eq 'YtUnblock' -and $props['Manufacturer'] -eq 'YtUnblock' }

$upgrade = Get-MsiRows 'SELECT VersionMin,VersionMax,Language,Attributes,UpgradeCode FROM Upgrade' 5
Check ("Upgrade table detects versions below {0}" -f $ExpectedVersion) {
    @($upgrade | Where-Object { [string]::IsNullOrEmpty($_[0]) -and $_[1] -eq $ExpectedVersion }).Count -eq 1
}
Check ("Upgrade table blocks versions above {0}" -f $ExpectedVersion) {
    @($upgrade | Where-Object { $_[0] -eq $ExpectedVersion }).Count -eq 1
}
Check 'Upgrade rows use the unchanged UpgradeCode' {
    @($upgrade | Where-Object { $_[4] -eq '{9BEAD1B7-090D-445C-B3CC-375064D2A46F}' }).Count -eq @($upgrade).Count
}
$upgrade | ForEach-Object { Write-Host ("       upgrade row: min='{0}' max='{1}' attrs={2}" -f $_[0], $_[1], $_[3]) }

# -------------------------------------------------------------- custom actions
$actions = @{}
$actionTypes = @{}
foreach ($row in (Get-MsiRows 'SELECT Action,Type,Source,Target FROM CustomAction' 4)) {
    $actions[$row[0]] = $row
    $actionTypes[$row[0]] = [int]$row[1]
}

$caText = ($actions.Values | ForEach-Object { $_[3] }) -join "`n"
Check 'no backslash-before-quote in any CustomAction' { $caText -notmatch '\\"' }
Check 'no sc.exe config in any CustomAction' { $caText -notmatch '(?i)sc\.exe\s+config' }
Check 'no direct taskkill CustomAction (BUG-41)' { $caText -notmatch '(?i)taskkill' }
Check 'WixCloseApplications is present' { $actions.ContainsKey('Wix4CloseApplications_X64') }
Check 'WixCloseApplications targets YtUnblock.exe with a 5 s soft close for UILevel >= 3' {
    $rows = @(Get-MsiRows 'SELECT CloseApplication,Target,Condition,Attributes,Timeout,TerminateExitCode FROM Wix4CloseApplication' 6)
    $row = $rows | Where-Object { $_[1] -eq 'YtUnblock.exe' }
    $row -and $row[2] -eq 'UILevel >= 3' -and $row[4] -eq '5000'
}
Check 'CloseAppBeforeInstall is deferred, elevated and embedded' {
    $row = $actions['CloseAppBeforeInstall']
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0
}
Check 'CloseAppBeforeRemove is deferred, elevated and embedded' {
    $row = $actions['CloseAppBeforeRemove']
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0
}
Check 'embedded close-app command is complete' {
    $target = $actions['SetCloseAppBeforeInstall'][3]
    $target.Length -gt 6000 -and $target -match '-EncodedCommand\s+[A-Za-z0-9+/=]{100,}$'
}
Check 'embedded close-app remove command is complete' {
    $target = $actions['SetCloseAppBeforeRemove'][3]
    $target.Length -gt 6000 -and $target -match '-EncodedCommand\s+[A-Za-z0-9+/=]{100,}$'
}
Check 'embedded close-app script matches ca\close-app.ps1' {
    $target = $actions['SetCloseAppBeforeInstall'][3]
    $base64 = [regex]::Match($target, '-EncodedCommand\s+([A-Za-z0-9+/=]+)$').Groups[1].Value
    $decoded = [Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($base64))
    $source = Get-Content -LiteralPath (Join-Path $Here 'ca\close-app.ps1') -Raw -Encoding UTF8
    $decoded.Trim() -eq $source.Trim()
}
Check 'embedded close-app remove script matches ca\close-app.ps1' {
    $target = $actions['SetCloseAppBeforeRemove'][3]
    $base64 = [regex]::Match($target, '-EncodedCommand\s+([A-Za-z0-9+/=]+)$').Groups[1].Value
    $decoded = [Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($base64))
    $source = Get-Content -LiteralPath (Join-Path $Here 'ca\close-app.ps1') -Raw -Encoding UTF8
    $decoded.Trim() -eq $source.Trim()
}
Check 'CloseAppBeforeUpgrade is an immediate type 34 action with the full script' {
    $row = $actions['CloseAppBeforeUpgrade']
    $row -and (([int]$row[1]) -band 0x3F) -eq 34 -and $row[3].Length -gt 6000 -and $row[3] -match '-EncodedCommand\s+[A-Za-z0-9+/=]{100,}$'
}
Check 'DetectDotNetDesktop10 custom action is gone' { -not $actions.ContainsKey('DetectDotNetDesktop10') }
Check 'EnsureWebView2 is a deferred, elevated WixQuietExec action' {
    $row = $actions['EnsureWebView2']
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0 -and ($actionTypes['EnsureWebView2'] -band 0x40) -eq 0
}
Check 'EnsureWebView2 runs the bundled setup script with -File' {
    $row = $actions['SetEnsureWebView2']
    $row -and $row[3] -match '-File' -and $row[3] -match 'webview2-prereq\.ps1' -and $row[3] -notmatch '-EncodedCommand'
}
Check 'PrepareProgramData is deferred, elevated, Return=check' {
    $row = $actions['PrepareProgramData']
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0 -and ($actionTypes['PrepareProgramData'] -band 0x40) -eq 0
}
Check 'PrepareProgramData embedded script is complete and matches ca\prepare-programdata.ps1' {
    $row = $actions['SetPrepareProgramData']
    $target = if ($row) { $row[3] } else { '' }
    if ($target.Length -lt 4000 -or $target -notmatch '-EncodedCommand\s+([A-Za-z0-9+/=]{100,})$') {
        throw 'SetPrepareProgramData target is missing or truncated'
    }
    $base64 = [regex]::Match($target, '-EncodedCommand\s+([A-Za-z0-9+/=]+)$').Groups[1].Value
    $decoded = [Text.Encoding]::Unicode.GetString([Convert]::FromBase64String($base64))
    $source = Get-Content -LiteralPath (Join-Path $Here 'ca\prepare-programdata.ps1') -Raw -Encoding UTF8
    $decoded.Trim() -eq $source.Trim()
}
Check 'ConfigureService is deferred, elevated, Return=check and runs service-ca.ps1 -Action Install' {
    $row = $actions['ConfigureService']
    $command = if ($actions['SetConfigureService']) { $actions['SetConfigureService'][3] } else { '' }
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0 -and ($actionTypes['ConfigureService'] -band 0x40) -eq 0 -and
    $command -match 'service-ca\.ps1' -and $command -match '-Action Install' -and $command -match '-UserSid'
}
Check 'RollbackService runs service-ca.ps1 -Action Rollback' {
    $row = $actions['RollbackService']
    $command = if ($actions['SetRollbackService']) { $actions['SetRollbackService'][3] } else { '' }
    $row -and $command -match 'service-ca\.ps1' -and $command -match '-Action Rollback'
}
Check 'StopServiceBeforeInstall is deferred and elevated' {
    $row = $actions['StopServiceBeforeInstall']
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0
}
Check 'StopServiceBeforeRemove is deferred and elevated' {
    $row = $actions['StopServiceBeforeRemove']
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0
}
Check 'CleanupUninstall is deferred, elevated and Return=check' {
    $row = $actions['CleanupUninstall']
    $row -and ([int]$row[1] -band 0x400) -ne 0 -and ([int]$row[1] -band 0x800) -ne 0 -and ($actionTypes['CleanupUninstall'] -band 0x40) -eq 0
}
Check 'CleanupUninstall runs service-ca.ps1 -Action Uninstall with REMOVEUSERDATA and UserSID' {
    $row = $actions['SetCleanupUninstall']
    $row -and $row[3] -match 'service-ca\.ps1' -and $row[3] -match '-Action Uninstall' -and $row[3] -match '-RemoveUserData \[REMOVEUSERDATA\]' -and $row[3] -match '-UserSid "\[UserSID\]"'
}

# ------------------------------------------------------------------- sequence
$execute = @{}
$executeConditions = @{}
foreach ($row in (Get-MsiRows 'SELECT Action,Sequence,Condition FROM InstallExecuteSequence' 3)) {
    $execute[$row[0]] = [int]$row[1]
    $executeConditions[$row[0]] = $row[2]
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

Check 'RemoveExistingProducts is scheduled after InstallInitialize' {
    $execute.ContainsKey('RemoveExistingProducts') -and $execute['RemoveExistingProducts'] -gt $execute['InstallInitialize']
}
Check 'WixCloseApplications runs after InstallInitialize and before RemoveExistingProducts' {
    $execute.ContainsKey('Wix4CloseApplications_X64') -and
    $execute['Wix4CloseApplications_X64'] -gt $execute['InstallInitialize'] -and
    $execute['Wix4CloseApplications_X64'] -lt $execute['RemoveExistingProducts']
}
Check 'WixCloseApplications runs before InstallFiles and RemoveFiles' {
    $execute['Wix4CloseApplications_X64'] -lt $execute['InstallFiles'] -and
    $execute['Wix4CloseApplications_X64'] -lt $execute['RemoveFiles']
}
Check 'WixCloseApplications runs between InstallInitialize and InstallFinalize' {
    $execute['Wix4CloseApplications_X64'] -gt $execute['InstallInitialize'] -and
    $execute['Wix4CloseApplications_X64'] -lt $execute['InstallFinalize']
}
Check 'no CloseApplications action in InstallUISequence (error 2762)' {
    @($ui.Keys | Where-Object { $_ -match '^Wix4CloseApplications' }).Count -eq 0
}
Check 'PrepareProgramData runs after RemoveExistingProducts and before InstallFiles' {
    $execute.ContainsKey('PrepareProgramData') -and
    $execute['PrepareProgramData'] -gt $execute['RemoveExistingProducts'] -and
    $execute['PrepareProgramData'] -lt $execute['InstallFiles']
}
Check 'PrepareProgramData runs between InstallInitialize and InstallFinalize' {
    $execute['PrepareProgramData'] -gt $execute['InstallInitialize'] -and
    $execute['PrepareProgramData'] -lt $execute['InstallFinalize']
}
Check 'PrepareProgramData is not scheduled in InstallUISequence' { -not $ui.ContainsKey('PrepareProgramData') }
Check 'PrepareProgramData condition is NOT REMOVE~="ALL"' {
    $executeConditions['PrepareProgramData'] -match 'NOT REMOVE~\s*=\s*"ALL"'
}
Check 'upgrade closes the application before RemoveExistingProducts in silent mode' {
    $execute.ContainsKey('CloseAppBeforeUpgrade') -and
    $execute['CloseAppBeforeUpgrade'] -lt $execute['InstallValidate'] -and
    $execute['CloseAppBeforeUpgrade'] -lt $execute['RemoveExistingProducts'] -and
    $execute['CloseAppBeforeUpgrade'] -lt $execute['InstallFiles'] -and
    $executeConditions['CloseAppBeforeUpgrade'] -match 'WIX_UPGRADE_DETECTED' -and
    $executeConditions['CloseAppBeforeUpgrade'] -match 'UILevel\s*<\s*3'
}
Check 'CloseAppBeforeInstall runs only for UILevel < 3 before InstallFiles' {
    $execute['CloseAppBeforeInstall'] -lt $execute['InstallFiles'] -and
    $executeConditions['CloseAppBeforeInstall'] -match 'UILevel\s*<\s*3' -and
    $executeConditions['CloseAppBeforeInstall'] -match 'NOT REMOVE~\s*=\s*"ALL"'
}
Check 'CloseAppBeforeRemove runs only for UILevel < 3 before RemoveFiles' {
    $execute['CloseAppBeforeRemove'] -lt $execute['RemoveFiles'] -and
    $executeConditions['CloseAppBeforeRemove'] -match 'UILevel\s*<\s*3' -and
    $executeConditions['CloseAppBeforeRemove'] -match 'REMOVE~\s*=\s*"ALL"'
}
Check 'StopServiceBeforeInstall runs before InstallFiles' {
    $execute.ContainsKey('StopServiceBeforeInstall') -and $execute['StopServiceBeforeInstall'] -lt $execute['InstallFiles']
}
Check 'StopServiceBeforeRemove runs before RemoveFiles' {
    $execute.ContainsKey('StopServiceBeforeRemove') -and $execute['StopServiceBeforeRemove'] -lt $execute['RemoveFiles']
}
Check 'ConfigureService runs after WriteRegistryValues and EnsureWebView2' {
    $execute.ContainsKey('ConfigureService') -and
    $execute['ConfigureService'] -gt $execute['WriteRegistryValues'] -and
    $execute['ConfigureService'] -gt $execute['EnsureWebView2'] -and
    $executeConditions['ConfigureService'] -match 'NOT REMOVE~\s*=\s*"ALL"'
}
Check 'RollbackService runs after ConfigureService only for a first install' {
    $execute.ContainsKey('RollbackService') -and
    $execute['RollbackService'] -gt $execute['ConfigureService'] -and
    $executeConditions['RollbackService'] -match 'NOT Installed' -and
    $executeConditions['RollbackService'] -match 'NOT REMOVE~\s*=\s*"ALL"'
}
Check 'CleanupUninstall runs after RemoveFiles and is skipped during upgrades' {
    $execute.ContainsKey('CleanupUninstall') -and
    $execute['CleanupUninstall'] -gt $execute['RemoveFiles'] -and
    $executeConditions['CleanupUninstall'] -match 'REMOVE~\s*=\s*"ALL"' -and
    $executeConditions['CleanupUninstall'] -match 'NOT UPGRADINGPRODUCTCODE'
}
Check 'close actions are not scheduled in the UI sequence' {
    @($ui.Keys | Where-Object { $_ -match '^CloseAppBefore' }).Count -eq 0
}
Write-Host ("       sequences: upgradeClose={0} closeApps={1} removeOld={2} prepare={3} closeInstall={4} installFiles={5} ensureWebView2={6} configureService={7} closeRemove={8} removeFiles={9} cleanup={10} init={11} final={12}" -f `
        $execute['CloseAppBeforeUpgrade'], $execute['Wix4CloseApplications_X64'], $execute['RemoveExistingProducts'], $execute['PrepareProgramData'], `
        $execute['CloseAppBeforeInstall'], $execute['InstallFiles'], $execute['EnsureWebView2'], $execute['ConfigureService'], `
        $execute['CloseAppBeforeRemove'], $execute['RemoveFiles'], $execute['CleanupUninstall'], $execute['InstallInitialize'], $execute['InstallFinalize'])

# ------------------------------------------------------------------------ UI
$uiEvents = @(Get-MsiRows 'SELECT Dialog_,Control_,Event,Argument,Condition,Ordering FROM ControlEvent' 6)
Check 'RemoveOptionsDlg is not shown through InstallUISequence' { -not $ui.ContainsKey('RemoveOptionsDlg') }
Check 'MaintenanceTypeDlg.RemoveButton opens RemoveOptionsDlg with the highest Order' {
    $newDialogs = @($uiEvents | Where-Object { $_[0] -eq 'MaintenanceTypeDlg' -and $_[1] -eq 'RemoveButton' -and $_[2] -eq 'NewDialog' })
    $custom = @($newDialogs | Where-Object { $_[3] -eq 'RemoveOptionsDlg' })
    if ($custom.Count -ne 1) { throw ("expected one NewDialog RemoveOptionsDlg row, found {0}" -f $custom.Count) }
    $customOrder = [int]$custom[0][5]
    foreach ($other in @($newDialogs | Where-Object { $_[3] -ne 'RemoveOptionsDlg' })) {
        if ([int]$other[5] -ge $customOrder) {
            throw ("original NewDialog '{0}' (Order {1}) is evaluated before RemoveOptionsDlg (Order {2})" -f $other[3], $other[5], $customOrder)
        }
    }
    $custom[0][3] -eq 'RemoveOptionsDlg' -and ($custom[0][4] -eq '' -or $custom[0][4] -eq '1')
}
Check 'RemoveOptionsDlg.Next opens VerifyReadyDlg (no EndDialog Return on Next)' {
    $next = @($uiEvents | Where-Object { $_[0] -eq 'RemoveOptionsDlg' -and $_[1] -eq 'Next' })
    @($next | Where-Object { $_[2] -eq 'NewDialog' -and $_[3] -eq 'VerifyReadyDlg' }).Count -eq 1 -and
    @($next | Where-Object { $_[2] -eq 'EndDialog' }).Count -eq 0
}
Check 'RemoveOptionsDlg.Back returns to MaintenanceTypeDlg' {
    @($uiEvents | Where-Object { $_[0] -eq 'RemoveOptionsDlg' -and $_[1] -eq 'Back' -and $_[2] -eq 'NewDialog' -and $_[3] -eq 'MaintenanceTypeDlg' }).Count -eq 1
}
Check 'RemoveOptionsDlg has the REMOVEUSERDATA checkbox' {
    @(Get-MsiRows "SELECT Dialog_,Control,Type,Property FROM Control WHERE Dialog_='RemoveOptionsDlg'" 4 | Where-Object { $_[1] -eq 'RemoveUserDataCheckBox' -and $_[2] -eq 'CheckBox' -and $_[3] -eq 'REMOVEUSERDATA' }).Count -eq 1
}
Check 'MaintenanceWelcomeDlg still leads to MaintenanceTypeDlg' {
    @($uiEvents | Where-Object { $_[0] -eq 'MaintenanceWelcomeDlg' -and $_[1] -eq 'Next' -and $_[2] -eq 'NewDialog' -and $_[3] -eq 'MaintenanceTypeDlg' }).Count -eq 1
}
Check 'required dialogs exist in the Dialog table' {
    $dialogs = @(Get-MsiRows 'SELECT Dialog FROM Dialog' 1 | ForEach-Object { $_[0] })
    foreach ($name in @('RemoveOptionsDlg', 'VerifyReadyDlg', 'MaintenanceTypeDlg', 'MaintenanceWelcomeDlg')) {
        if ($dialogs -notcontains $name) { throw "dialog $name is missing" }
    }
    $true
}
Check 'REMOVEUSERDATA defaults to 0' {
    @(Get-MsiRows "SELECT Property,Value FROM Property WHERE Property='REMOVEUSERDATA'" 2 | Where-Object { $_[0] -eq 'REMOVEUSERDATA' -and $_[1] -eq '0' }).Count -eq 1
}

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
Check 'LICENSE is in the File table' { @($fileRows | Where-Object { $_.Name -eq 'LICENSE' }).Count -eq 1 }
Check 'THIRD_PARTY_NOTICES.txt is in the File table' { @($fileRows | Where-Object { $_.Name -eq 'THIRD_PARTY_NOTICES.txt' }).Count -eq 1 }
Check 'WebView2Loader native runtime is in the File table' { @($fileRows | Where-Object { $_.Name -eq 'WebView2Loader.dll' }).Count -ge 2 }
Check 'no .pdb debug symbols in the package' { @($fileRows | Where-Object { $_.Name -like '*.pdb' }).Count -eq 0 }
Write-Host ("       File table rows: {0}" -f $fileRows.Count)

# ------------------------------------------------------ administrative install
Write-Host ''
Write-Host ("Administrative install -> {0}" -f $AdminTarget) -ForegroundColor Cyan
if (Test-Path -LiteralPath $AdminTarget) {
    $existingTarget = Get-Item -LiteralPath $AdminTarget -Force
    if (($existingTarget.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw "Refusing to delete AdminTarget: it is a reparse point: $AdminTarget"
    }
    Remove-Item -LiteralPath $AdminTarget -Recurse -Force
}

New-Item -ItemType Directory -Force -Path $AdminTarget | Out-Null
$logPath = Join-Path $env:TEMP 'opencode\ytunblock-admin-install.log'

$arguments = @('/a', ('"' + $MsiPath + '"'), '/qn', ('TARGETDIR="' + $AdminTarget + '"'), '/l*v', ('"' + $logPath + '"'))
$process = Start-Process -FilePath 'msiexec.exe' -ArgumentList $arguments -Wait -PassThru
$adminExit = $process.ExitCode
Check ('msiexec /a succeeded (exit {0})' -f $adminExit) { $adminExit -eq 0 }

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
Check 'bundle\bin\winws.exe extracted and matches the payload hash (SHA-256)' {
    $p = Join-Path $bundleRoot 'bin\winws.exe'
    if (-not (Test-Path -LiteralPath $p -PathType Leaf)) { throw 'winws.exe is missing' }
    $bytes = [System.IO.File]::ReadAllBytes($p)
    if ($bytes.Length -lt 2 -or $bytes[0] -ne 0x4D -or $bytes[1] -ne 0x5A) { throw 'winws.exe is not a PE file (no MZ header)' }
    $hash = (Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash
    $script:WinwsSha256 = $hash
    if ($hash -notmatch '^[0-9A-F]{64}$') { throw 'winws.exe SHA-256 is malformed' }
    $staged = Join-Path $Here 'payload\bundle\bin\winws.exe'
    if (Test-Path -LiteralPath $staged -PathType Leaf) {
        $stagedHash = (Get-FileHash -LiteralPath $staged -Algorithm SHA256).Hash
        if ($hash -ne $stagedHash) { throw ("winws.exe extracted hash {0} != staged payload hash {1}" -f $hash, $stagedHash) }
    }
    $true
}
Check 'bundle\lists\list-google.txt extracted' { Test-Path -LiteralPath (Join-Path $bundleRoot 'lists\list-google.txt') -PathType Leaf }
Check 'setup\service-ca.ps1 extracted and matches ca source' {
    $p = Join-Path $appRoot 'setup\service-ca.ps1'
    (Test-Path -LiteralPath $p -PathType Leaf) -and
    ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -eq (Get-FileHash -LiteralPath (Join-Path $Here 'ca\service-ca.ps1') -Algorithm SHA256).Hash)
}
Check 'setup\webview2-prereq.ps1 extracted and matches ca source' {
    $p = Join-Path $appRoot 'setup\webview2-prereq.ps1'
    (Test-Path -LiteralPath $p -PathType Leaf) -and
    ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -eq (Get-FileHash -LiteralPath (Join-Path $Here 'ca\webview2-prereq.ps1') -Algorithm SHA256).Hash)
}
Check 'licenses\LICENSE extracted and matches the repository root copy' {
    $p = Join-Path $appRoot 'licenses\LICENSE'
    (Test-Path -LiteralPath $p -PathType Leaf) -and
    ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -eq (Get-FileHash -LiteralPath (Join-Path $Repo 'LICENSE') -Algorithm SHA256).Hash)
}
Check 'licenses\THIRD_PARTY_NOTICES.txt extracted and matches the repository root copy' {
    $p = Join-Path $appRoot 'licenses\THIRD_PARTY_NOTICES.txt'
    (Test-Path -LiteralPath $p -PathType Leaf) -and
    ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -eq (Get-FileHash -LiteralPath (Join-Path $Repo 'THIRD_PARTY_NOTICES.txt') -Algorithm SHA256).Hash)
}

$versionChecks = @(
    @{ Path = 'YtUnblock.exe'; Expected = $ExpectedVersion },
    @{ Path = 'YtUnblock.dll'; Expected = $ExpectedVersion },
    @{ Path = 'service\YtUnblock.Service.exe'; Expected = $ExpectedVersion },
    @{ Path = 'service\YtUnblock.Service.dll'; Expected = $ExpectedVersion }
)

foreach ($check in $versionChecks) {
    $full = Join-Path $appRoot $check.Path
    $expectedVersionText = $check.Expected
    Check ("{0} version is {1}" -f $check.Path, $expectedVersionText) {
        $actualVersion = [string](Get-Item -LiteralPath $full).VersionInfo.ProductVersion
        ($actualVersion -split '\+', 2)[0].Trim() -eq $expectedVersionText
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
    'setup\webview2-prereq.ps1',
    'licenses\LICENSE',
    'licenses\THIRD_PARTY_NOTICES.txt'
)
foreach ($relative in $keyFiles) {
    $full = Join-Path $appRoot $relative
    if (Test-Path -LiteralPath $full) {
        Write-Host ("  {0,-72} {1,10:N0}  {2}" -f $relative, (Get-Item -LiteralPath $full).Length, (Get-FileHash -LiteralPath $full -Algorithm SHA256).Hash.Substring(0, 16))
    }
}

$winwsPath = Join-Path $bundleRoot 'bin\winws.exe'
if (Test-Path -LiteralPath $winwsPath) {
    Write-Host ("  {0,-72} {1,10:N0}  {2}" -f 'bundle\bin\winws.exe', (Get-Item -LiteralPath $winwsPath).Length, (Get-FileHash -LiteralPath $winwsPath -Algorithm SHA256).Hash.Substring(0, 16))
}

# ------------------------------------------------- release notes hash check
Write-Host ''
Write-Host 'Release notes SHA-256 cross-check' -ForegroundColor Cyan
$notesText = $null
if ($NotesFile -and (Test-Path -LiteralPath $NotesFile -PathType Leaf)) {
    $notesText = Get-Content -LiteralPath $NotesFile -Raw -Encoding UTF8
    Write-Host ("  Notes: {0}" -f $NotesFile)
}
else {
    Write-Host ("  NOTE: SHA-256 MSI/APK не сверяется с release notes: файл docs\RELEASE_{0}.md не найден." -f $ExpectedVersion) -ForegroundColor Yellow
}

if ($null -ne $notesText) {
    $expectedMsiHash = Get-NotesHash -Text $notesText -FileName 'YtUnblock-Setup.msi'
    if ($null -eq $expectedMsiHash) {
        Write-Host ("  NOTE: SHA-256 MSI не сверяется: в {0} нет хеша для YtUnblock-Setup.msi." -f (Split-Path -Leaf $NotesFile)) -ForegroundColor Yellow
    }
    else {
        Check 'MSI SHA-256 matches the release notes' { $msiHash -eq $expectedMsiHash }
    }

    $apkPath = Join-Path $Repo ("android\dist\YtUnblock-android-{0}-web.apk" -f $ExpectedVersion)
    $apkName = Split-Path -Leaf $apkPath
    if (-not (Test-Path -LiteralPath $apkPath -PathType Leaf)) {
        Write-Host ("  NOTE: SHA-256 APK не сверяется: файл {0} не найден." -f $apkPath) -ForegroundColor Yellow
    }
    else {
        $expectedApkHash = Get-NotesHash -Text $notesText -FileName $apkName
        if ($null -eq $expectedApkHash) {
            Write-Host ("  NOTE: SHA-256 APK не сверяется: в {0} нет хеша для {1}." -f (Split-Path -Leaf $NotesFile), $apkName) -ForegroundColor Yellow
        }
        else {
            $actualApkHash = (Get-FileHash -LiteralPath $apkPath -Algorithm SHA256).Hash
            Check ("APK SHA-256 matches the release notes ({0})" -f $apkName) { $actualApkHash -eq $expectedApkHash }
        }
    }
}

Write-Host ''
if ($script:Failed -gt 0) {
    Write-Host ("FAILED: {0} check(s), {1} passed." -f $script:Failed, [Math]::Max(0, $script:Checks - $script:Failed)) -ForegroundColor Red
    exit 1
}

Write-Host ("All {0} installer checks passed." -f $script:Checks) -ForegroundColor Green
exit 0
