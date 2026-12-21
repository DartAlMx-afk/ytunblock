<#
    YtUnblock installer helper.

    Runs from MSI custom actions (deferred, LocalSystem) and owns everything that
    a plain MSI table cannot express: ProgramData ACL hardening, service
    (re)configuration, service-settings.json, the per-user autostart shortcut and
    the uninstall cleanup. Keep this script ASCII-safe except for the strings that
    are shown in logs; the MSI runs it with Windows PowerShell 5.1.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('Install', 'Uninstall', 'Rollback')]
    [string]$Action,
    [string]$InstallDir = '',
    [string]$RemoveUserData = '0',
    [string]$UserSid = ''
)

$ErrorActionPreference = 'Stop'

$ServiceName = 'YtUnblockSvc'
$DisplayName = 'YtUnblock bypass service'
$Root = Join-Path $env:ProgramData 'YtUnblock'
$LogsDir = Join-Path $Root 'logs'
$SettingsPath = Join-Path $Root 'service-settings.json'
$BundleDir = Join-Path $Root 'bundle'
$StateDir = Join-Path $Root 'setup'

$forbiddenSids = @(
    'S-1-1-0', 'S-1-5-2', 'S-1-5-7', 'S-1-5-11', 'S-1-5-18',
    'S-1-5-32-544', 'S-1-5-32-545', 'S-1-5-32-546'
)
$trustedOwnerSids = @(
    'S-1-5-18',
    'S-1-5-32-544',
    'S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464'
)

function Write-Log([string]$Message) {
    try {
        if (-not (Test-Path -LiteralPath $LogsDir)) {
            New-Item -ItemType Directory -Force -Path $LogsDir | Out-Null
        }

        $line = '{0} [{1}] {2}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $Action, $Message
        Add-Content -LiteralPath (Join-Path $LogsDir ('install-' + (Get-Date -Format 'yyyyMMdd') + '.log')) -Value $line -Encoding UTF8
    }
    catch {
        # Logging must never break the installation.
    }
}

function Get-OwnerSid([string]$Path) {
    try {
        $owner = (Get-Acl -LiteralPath $Path).Owner
        return (New-Object System.Security.Principal.NTAccount($owner)).Translate(
            [System.Security.Principal.SecurityIdentifier]).Value
    }
    catch {
        return $null
    }
}

function Get-InteractiveUser {
    # The MSI runs elevated, possibly with an administrator account that differs
    # from the signed-in user (over-the-shoulder UAC). explorer.exe always belongs
    # to the interactive session, so its owner is the user we configure.
    try {
        $process = Get-CimInstance Win32_Process -Filter "Name='explorer.exe'" -ErrorAction Stop |
            Select-Object -First 1
        if ($process) {
            $owner = Invoke-CimMethod -InputObject $process -MethodName GetOwner -ErrorAction Stop
            if ($owner.ReturnValue -eq 0 -and $owner.User) {
                $account = if ($owner.Domain) { '{0}\{1}' -f $owner.Domain, $owner.User } else { $owner.User }
                $sid = (New-Object System.Security.Principal.NTAccount($account)).Translate(
                    [System.Security.Principal.SecurityIdentifier]).Value
                $profile = (Get-ItemProperty -LiteralPath ("HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\ProfileList\$sid") -ErrorAction SilentlyContinue).ProfileImagePath
                if ($profile -and (Test-Path -LiteralPath $profile)) {
                    return [pscustomobject]@{ Sid = $sid; Profile = $profile; Account = $account }
                }
            }
        }
    }
    catch {
        Write-Log ('explorer.exe owner lookup failed: ' + $_.Exception.Message)
    }

    # Fallback for a non-SYSTEM context (manual script run).
    try {
        $identity = [System.Security.Principal.WindowsIdentity]::GetCurrent()
        if ($identity.User.Value -ne 'S-1-5-18') {
            return [pscustomobject]@{
                Sid     = $identity.User.Value
                Profile = [Environment]::GetFolderPath('UserProfile')
                Account = $identity.Name
            }
        }
    }
    catch {
    }

    return $null
}

function Get-RegistryProfilePath([string]$Sid) {
    try {
        return (Get-ItemProperty -LiteralPath ("HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\ProfileList\$Sid") -ErrorAction Stop).ProfileImagePath
    }
    catch {
        return $null
    }
}

function Stop-YtService([int]$TimeoutSeconds = 30) {
    $service = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
    if (-not $service) {
        Write-Log 'service is not present, nothing to stop'
        return
    }

    try {
        if ($service.Status -ne 'Stopped') {
            Write-Log ('stopping service, status ' + $service.Status)
            $service.Stop()
            $service.WaitForStatus([System.ServiceProcess.ServiceControllerStatus]::Stopped, [TimeSpan]::FromSeconds($TimeoutSeconds))
        }
    }
    catch {
        Write-Log ('stop failed: ' + $_.Exception.Message)
        try { & sc.exe stop $ServiceName | Out-Null } catch { }
    }
}

function Remove-YtService {
    Stop-YtService 30

    $service = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
    if (-not $service) {
        return $true
    }

    Write-Log 'deleting service'
    & sc.exe delete $ServiceName | Out-Null
    $deadline = (Get-Date).AddSeconds(20)
    while ((Get-Date) -lt $deadline) {
        if (-not (Get-Service -Name $ServiceName -ErrorAction SilentlyContinue)) {
            return $true
        }

        Start-Sleep -Milliseconds 500
    }

    Write-Log 'service is still marked for deletion'
    return $false
}

function Set-YtAcl {
    & icacls.exe $Root /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F' '*S-1-5-32-545:(OI)(CI)RX' | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw 'icacls failed while hardening the ProgramData root ACL.'
    }

    & icacls.exe $Root /grant:r '*S-1-5-18:F' '*S-1-5-32-544:F' '*S-1-5-32-545:RX' /T /C | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw 'icacls failed while hardening the service files.'
    }

    & icacls.exe $Root /setowner '*S-1-5-32-544' /T /C | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw 'Could not set Administrators as the owner of the service folder.'
    }
}

function Assert-ProtectedPaths {
    param([string[]]$Paths)

    foreach ($path in $Paths) {
        if ([string]::IsNullOrWhiteSpace($path) -or -not (Test-Path -LiteralPath $path)) {
            continue
        }

        $ownerSid = Get-OwnerSid $path
        if ($ownerSid -notin $trustedOwnerSids) {
            throw ("Refusing to install: '{0}' is owned by '{1}', not SYSTEM/Administrators/TrustedInstaller." -f $path, $ownerSid)
        }
    }

    Write-Log 'owner checks passed'
}

function Get-ServiceBinPath {
    try {
        $key = 'HKLM:\SYSTEM\CurrentControlSet\Services\' + $ServiceName
        return (Get-ItemProperty -LiteralPath $key -ErrorAction Stop).ImagePath
    }
    catch {
        return $null
    }
}

function Set-YtService {
    param(
        [string]$ExePath
    )

    # Exactly one level of quotes, no arguments: the SID now comes from
    # service-settings.json. Windows Installer and CIM pass PathName as an API
    # string, so there is no sc.exe-style token parsing here.
    $binPath = '"' + $ExePath + '"'
    $existing = Get-CimInstance -ClassName Win32_Service -Filter ("Name='{0}'" -f $ServiceName) -ErrorAction SilentlyContinue

    if ($existing) {
        Write-Log 'reconfiguring existing service'
        Stop-YtService 30
        $result = Invoke-CimMethod -InputObject $existing -MethodName Change -Arguments @{
            PathName = $binPath
        }
        if ($null -eq $result -or $result.ReturnValue -ne 0) {
            $code = if ($null -ne $result) { $result.ReturnValue } else { 'no result' }
            throw ('Win32_Service.Change failed with code ' + $code)
        }
    }
    else {
        Write-Log 'creating service'
        New-Service -Name $ServiceName -BinaryPathName $binPath -DisplayName $DisplayName -StartupType Automatic | Out-Null
    }

    Set-Service -Name $ServiceName -DisplayName $DisplayName `
        -Description 'Keeps the winws DPI bypass running as SYSTEM and restarts it after a crash.' `
        -StartupType Automatic -ErrorAction Stop

    # Name-only sc.exe call; failure actions cannot be set through Set-Service.
    & sc.exe failure $ServiceName reset= 86400 actions= restart/5000/restart/10000/restart/30000 | Out-Null
    Write-Log ('service binPath: ' + $binPath)
}

function Start-YtService {
    $existing = Get-Process -Name 'winws' -ErrorAction SilentlyContinue
    if ($existing) {
        Write-Log ('warning: winws is already running outside the service (PID ' + (($existing | Select-Object -ExpandProperty Id) -join ', ') + ')')
    }

    & sc.exe start $ServiceName | Out-Null

    $deadline = (Get-Date).AddSeconds(45)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 500
        $service = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
        if ($service -and $service.Status -eq 'Running') {
            Start-Sleep -Seconds 2
            $service.Refresh()
            if ($service.Status -eq 'Running') {
                Write-Log 'service is running'
                return $true
            }
        }
    }

    Write-Log 'service did not reach Running'
    $log = Get-ChildItem -LiteralPath $LogsDir -Filter 'service-*.log' -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if ($log) {
        Get-Content -LiteralPath $log.FullName -Tail 30 -ErrorAction SilentlyContinue |
            ForEach-Object { Write-Log ('service log: ' + $_) }
    }

    return $false
}

function Write-ServiceSettings {
    param(
        [string]$Sid
    )

    $defaultArgs = '--wf-tcp=443 --filter-tcp=443 --hostlist={hostlist} --ip-id=zero --dpi-desync=fake,multisplit ' +
        '--dpi-desync-repeats=6 --dpi-desync-fooling=ts ' +
        '--dpi-desync-fake-tls={bin}\tls_clienthello_www_google_com.bin --dpi-desync-split-seqovl=568 ' +
        '--dpi-desync-split-pos=1 --dpi-desync-split-seqovl-pattern={bin}\tls_clienthello_4pda_to.bin'

    $strategyId = 'fake-ts-multisplit-568'
    $strategyArgs = $defaultArgs
    $watchdog = 3
    $maxRestarts = 5
    $restartWindow = 5

    if (Test-Path -LiteralPath $SettingsPath) {
        try {
            $old = Get-Content -LiteralPath $SettingsPath -Raw | ConvertFrom-Json
            if ($old.strategyId) { $strategyId = [string]$old.strategyId }
            if ($old.strategyArgs) { $strategyArgs = [string]$old.strategyArgs }
            if ($null -ne $old.watchdogIntervalSeconds) { $watchdog = [int]$old.watchdogIntervalSeconds }
            if ($null -ne $old.maxRestartsPerWindow) { $maxRestarts = [int]$old.maxRestartsPerWindow }
            if ($null -ne $old.restartWindowMinutes) { $restartWindow = [int]$old.restartWindowMinutes }
            Write-Log 'existing service-settings.json found, strategy kept'
        }
        catch {
            Write-Log ('could not read existing service-settings.json: ' + $_.Exception.Message)
        }
    }

    $settings = [ordered]@{
        winwsPath               = (Join-Path $BundleDir 'bin\winws.exe')
        binDir                  = (Join-Path $BundleDir 'bin')
        hostList                = (Join-Path $BundleDir 'lists\list-google.txt')
        strategyId              = $strategyId
        strategyArgs            = $strategyArgs
        allowedSid              = $Sid
        watchdogIntervalSeconds = $watchdog
        maxRestartsPerWindow    = $maxRestarts
        restartWindowMinutes    = $restartWindow
    }

    if (-not (Test-Path -LiteralPath (Join-Path $BundleDir 'bin\winws.exe'))) {
        Write-Log ('warning: winws.exe not found in ' + $BundleDir)
    }

    $json = $settings | ConvertTo-Json -Depth 4
    Set-Content -LiteralPath $SettingsPath -Value $json -Encoding UTF8
    Write-Log ('wrote ' + $SettingsPath)
}

function Enable-Autostart {
    param(
        [pscustomobject]$User,
        [string]$AppDir
    )

    $AppDir = Normalize-DirectoryPath -Value $AppDir -Name 'AppDir'
    $exe = Join-Path $AppDir 'YtUnblock.exe'
    if (-not (Test-Path -LiteralPath $exe)) {
        Write-Log 'autostart skipped: YtUnblock.exe is missing'
        return
    }

    $startup = Join-Path $User.Profile 'AppData\Roaming\Microsoft\Windows\Start Menu\Programs\Startup'
    New-Item -ItemType Directory -Force -Path $startup | Out-Null

    $shellType = [Type]::GetTypeFromProgID('WScript.Shell')
    if ($null -eq $shellType) {
        Write-Log 'autostart skipped: WScript.Shell is unavailable'
        return
    }

    $shell = $null
    $shortcut = $null
    try {
        $shell = [Activator]::CreateInstance($shellType)
        $linkPath = Join-Path $startup 'YtUnblock.lnk'
        $shortcut = $shell.CreateShortcut($linkPath)
        $shortcut.TargetPath = $exe
        $shortcut.WorkingDirectory = $AppDir
        $shortcut.Arguments = '--autostart'
        $shortcut.Description = 'YtUnblock - YouTube without VPN'
        $shortcut.Save()
        Write-Log ('autostart shortcut: ' + $linkPath)
    }
    finally {
        if ($null -ne $shortcut) { [System.Runtime.InteropServices.Marshal]::FinalReleaseComObject($shortcut) | Out-Null }
        if ($null -ne $shell) { [System.Runtime.InteropServices.Marshal]::FinalReleaseComObject($shell) | Out-Null }
    }

    # The app rewrites/removes the shortcut on every start from its own setting,
    # so keep launchWithWindows in sync with the installer choice.
    $settingsFile = Join-Path $User.Profile 'AppData\Local\YtUnblock\settings.json'
    try {
        $settingsDir = Split-Path -Parent $settingsFile
        New-Item -ItemType Directory -Force -Path $settingsDir | Out-Null

        if (Test-Path -LiteralPath $settingsFile) {
            $appSettings = Get-Content -LiteralPath $settingsFile -Raw | ConvertFrom-Json
            if ($null -eq $appSettings) {
                $appSettings = [pscustomobject]@{}
            }

            if ($appSettings.PSObject.Properties.Name -contains 'launchWithWindows') {
                $appSettings.launchWithWindows = $true
            }
            else {
                $appSettings | Add-Member -NotePropertyName 'launchWithWindows' -NotePropertyValue $true -Force
            }

            $appSettings | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath $settingsFile -Encoding UTF8
        }
        else {
            '{ "launchWithWindows": true }' | Set-Content -LiteralPath $settingsFile -Encoding UTF8
        }

        Write-Log ('launchWithWindows=true in ' + $settingsFile)
    }
    catch {
        Write-Log ('could not update app settings for autostart: ' + $_.Exception.Message)
    }
}

function Disable-Autostart {
    param([pscustomobject]$User)

    if ($null -eq $User) {
        return
    }

    $link = Join-Path $User.Profile 'AppData\Roaming\Microsoft\Windows\Start Menu\Programs\Startup\YtUnblock.lnk'
    if (Test-Path -LiteralPath $link) {
        Remove-Item -LiteralPath $link -Force -ErrorAction SilentlyContinue
        Write-Log ('removed autostart shortcut: ' + $link)
    }
}

function Normalize-DirectoryPath {
    param(
        [string]$Value,
        [string]$Name
    )

    if ([string]::IsNullOrWhiteSpace($Value)) {
        throw ($Name + ' is empty.')
    }

    $raw = $Value

    # A path passed as "C:\dir\" through a command line can arrive as C:\dir"
    # because \" is an escaped quote. Strip stray quotes, then resolve . / ..
    # and trailing separators before the path is used with Join-Path.
    $path = $Value.Trim().Trim('"').Trim("'").Trim()

    if ($path -match '^[A-Za-z]:$') {
        $path += '\'
    }

    try {
        $path = [System.IO.Path]::GetFullPath($path)
    }
    catch {
        throw ("$Name is not a valid path. Received: [$raw]")
    }

    $root = [System.IO.Path]::GetPathRoot($path)
    if ($path.Length -gt $root.Length) {
        $path = $path.TrimEnd('\')
    }

    return $path
}

function Invoke-Install {
    Write-Log ('raw InstallDir: [' + $InstallDir + ']')
    $InstallDir = Normalize-DirectoryPath -Value $InstallDir -Name 'InstallDir'
    Write-Log ('normalized InstallDir: [' + $InstallDir + ']')
    $UserSid = $UserSid.Trim().Trim('"')

    if (-not (Test-Path -LiteralPath $InstallDir -PathType Container)) {
        throw ("InstallDir is not an existing directory: [$InstallDir]")
    }

    $exe = Join-Path $InstallDir 'service\YtUnblock.Service.exe'
    if (-not (Test-Path -LiteralPath $exe -PathType Leaf)) {
        throw ("Service executable not found: '$exe' (InstallDir '$InstallDir')")
    }

    $user = Get-InteractiveUser
    if (($null -eq $user -or [string]::IsNullOrWhiteSpace($user.Sid)) -and $UserSid -match '^S-1-\d+(-\d+)+$') {
        $profile = Get-RegistryProfilePath $UserSid
        if ($profile) {
            $user = [pscustomobject]@{ Sid = $UserSid; Profile = $profile; Account = $UserSid }
            Write-Log 'interactive user resolved from the UserSID property'
        }
    }

    if ($null -eq $user -or [string]::IsNullOrWhiteSpace($user.Sid)) {
        throw 'Could not determine the interactive user (explorer.exe owner).'
    }

    if ($user.Sid -notmatch '^S-1-\d+(-\d+)+$') {
        throw ('Invalid user SID: ' + $user.Sid)
    }

    if ($forbiddenSids -contains $user.Sid) {
        throw ('Refusing broad or built-in SID: ' + $user.Sid)
    }

    Write-Log ('interactive user: ' + $user.Account + ' (' + $user.Sid + ')')
    Write-Log ('install dir: ' + $InstallDir)

    Stop-YtService 30

    foreach ($dir in @($Root, $LogsDir, $StateDir, (Join-Path $BundleDir 'bin'), (Join-Path $BundleDir 'lists'))) {
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
    }

    Write-ServiceSettings -Sid $user.Sid

    Set-YtAcl
    Assert-ProtectedPaths -Paths @(
        $Root,
        (Join-Path $Root 'bundle'),
        (Join-Path $BundleDir 'bin'),
        (Join-Path $BundleDir 'bin\winws.exe'),
        $SettingsPath,
        $exe
    )

    Set-YtService -ExePath $exe

    if (-not (Start-YtService)) {
        throw ('The YtUnblockSvc service did not start. See ' + $LogsDir)
    }

    # The old manual install kept the service binaries in ProgramData\service.
    $legacyServiceDir = Join-Path $Root 'service'
    if ((Test-Path -LiteralPath $legacyServiceDir) -and
        -not $exe.StartsWith($legacyServiceDir, [StringComparison]::OrdinalIgnoreCase)) {
        try {
            Remove-Item -LiteralPath $legacyServiceDir -Recurse -Force -ErrorAction Stop
            Write-Log 'removed legacy ProgramData\service folder'
        }
        catch {
            Write-Log ('could not remove legacy ProgramData\service: ' + $_.Exception.Message)
        }
    }

    # Keep a copy of this script for the uninstall custom action: MSI removes the
    # copy in Program Files before the cleanup action runs.
    try {
        Copy-Item -LiteralPath $PSCommandPath -Destination (Join-Path $StateDir 'service-ca.ps1') -Force
        Write-Log 'uninstall helper copied to ProgramData'
    }
    catch {
        Write-Log ('could not copy uninstall helper: ' + $_.Exception.Message)
    }

    # Autostart is a feature; the marker value is written by WriteRegistryValues
    # before this deferred action runs.
    $autostartRequested = $false
    try {
        $marker = (Get-ItemProperty -LiteralPath 'HKLM:\SOFTWARE\YtUnblock' -ErrorAction Stop).AutostartRequested
        $autostartRequested = ($marker -eq 1)
    }
    catch {
        Write-Log 'autostart marker not found'
    }

    if ($autostartRequested) {
        Enable-Autostart -User $user -AppDir $InstallDir
    }

    Write-Log ('installed; service binPath points to ' + $exe)
}

function Invoke-Uninstall {
    $RemoveUserData = $RemoveUserData.Trim().Trim('"')
    $removed = Remove-YtService
    if (-not $removed) {
        Write-Log 'service deletion is pending; a reboot may be required'
    }

    $user = Get-InteractiveUser
    Disable-Autostart -User $user

    if ($RemoveUserData -eq '1' -and $null -ne $user) {
        $local = Join-Path $user.Profile 'AppData\Local\YtUnblock'
        $expectedLeaf = Join-Path 'AppData\Local' 'YtUnblock'
        if ($local.EndsWith($expectedLeaf, [StringComparison]::OrdinalIgnoreCase) -and (Test-Path -LiteralPath $local)) {
            try {
                Remove-Item -LiteralPath $local -Recurse -Force -ErrorAction Stop
                Write-Log ('removed user data: ' + $local)
            }
            catch {
                Write-Log ('could not remove user data: ' + $_.Exception.Message)
            }
        }
    }
    else {
        Write-Log 'user settings kept (REMOVEUSERDATA is not set)'
    }

    foreach ($path in @(
            (Join-Path $Root 'service'),
            (Join-Path $Root 'setup'),
            $SettingsPath,
            (Join-Path $Root 'bundle'))) {
        if (Test-Path -LiteralPath $path) {
            try {
                Remove-Item -LiteralPath $path -Recurse -Force -ErrorAction Stop
            }
            catch {
                Write-Log ('could not remove ' + $path + ': ' + $_.Exception.Message)
            }
        }
    }

    $winws = Get-Process -Name 'winws' -ErrorAction SilentlyContinue
    if ($winws) {
        Write-Log ('winws is still running (PID ' + (($winws | Select-Object -ExpandProperty Id) -join ', ') + '); it was not started by this installer')
    }

    if (Test-Path -LiteralPath $Root) {
        $remaining = Get-ChildItem -LiteralPath $Root -Force -ErrorAction SilentlyContinue |
            Where-Object Name -ne 'logs'
        if (-not $remaining) {
            Write-Log 'uninstall cleanup done'
        }
        else {
            Write-Log ('kept in ProgramData: ' + (($remaining | Select-Object -ExpandProperty Name) -join ', '))
        }
    }

    # Logs go last so that no later Write-Log recreates the folder.
    if (Test-Path -LiteralPath $LogsDir) {
        Remove-Item -LiteralPath $LogsDir -Recurse -Force -ErrorAction SilentlyContinue
    }

    if (Test-Path -LiteralPath $Root) {
        $remaining = Get-ChildItem -LiteralPath $Root -Force -ErrorAction SilentlyContinue
        if (-not $remaining) {
            Remove-Item -LiteralPath $Root -Force -ErrorAction SilentlyContinue
        }
    }
}

function Invoke-Rollback {
    # A failed first install must not leave a service pointing at removed files.
    if (Remove-YtService) {
        Write-Log 'rollback: service removed'
    }
}

try {
    switch ($Action) {
        'Install' { Invoke-Install }
        'Uninstall' { Invoke-Uninstall }
        'Rollback' { Invoke-Rollback }
    }

    exit 0
}
catch {
    Write-Log ('FAILED: ' + $_.Exception.Message)
    Write-Log ($_.ScriptStackTrace)
    exit 1
}
