<#
    YtUnblock installer helper.

    Runs from MSI custom actions (deferred, LocalSystem) and owns everything that
    a plain MSI table cannot express: ProgramData ACL hardening, service
    (re)configuration, service-settings.json, the per-user autostart shortcut and
    the uninstall cleanup. Keep this script ASCII-safe: the MSI runs it with
    Windows PowerShell 5.1.

    Security notes:
      * %ProgramData%\YtUnblock can be pre-created by any user. prepare-programdata.ps1
        runs before InstallFiles and moves an untrusted folder aside; this script
        re-checks owner/ACL of the root and every component BEFORE reading or
        writing anything and re-applies a protected DACL built from scratch
        (SYSTEM:F, Administrators:F, Users:RX, no inherited or foreign ACEs).
      * Existing service-settings.json is read only when the root passed the
        trust checks and the file is a regular protected file; otherwise the
        strategy is generated from defaults.
      * The uninstall helper copy into ProgramData is mandatory: without it
        CleanupUninstall could not run. Any failure fails the install and rolls
        it back.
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
    'S-1-1-0', 'S-1-5-2', 'S-1-5-7', 'S-1-5-11', 'S-1-5-18', 'S-1-5-19', 'S-1-5-20',
    'S-1-5-32-544', 'S-1-5-32-545', 'S-1-5-32-546'
)
$trustedOwnerSids = @(
    'S-1-5-18',
    'S-1-5-32-544',
    'S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464'
)
$protectedSids = @('S-1-5-18', 'S-1-5-32-544', 'S-1-5-32-545')
$fullControlMask = 2032127
$readExecMask = 1179817

$script:LogReady = $false
$script:LogQueue = New-Object System.Collections.ArrayList

function Write-Log([string]$Message) {
    $stamp = Get-Date -Format 'yyyy-MM-dd HH:mm:ss'
    $line = '{0} [{1}] {2}' -f $stamp, $Action, $Message
    if (-not $script:LogReady) {
        [void]$script:LogQueue.Add($line)
        return
    }

    try {
        if (-not (Test-Path -LiteralPath $LogsDir)) {
            New-Item -ItemType Directory -Force -Path $LogsDir | Out-Null
        }

        Add-Content -LiteralPath (Join-Path $LogsDir ('install-' + (Get-Date -Format 'yyyyMMdd') + '.log')) -Value $line -Encoding UTF8
    }
    catch {
        # Logging must never break the installation.
    }
}

function Enable-FileLog {
    if ($script:LogReady) {
        return
    }

    # ProgramData logging is enabled only after the root passed the trust checks
    # (or was created by us), so queued messages never touch an untrusted folder.
    try {
        $rootItem = Get-Item -LiteralPath $Root -Force -ErrorAction Stop
        if (-not $rootItem.PSIsContainer -or (($rootItem.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)) {
            return
        }
        if (-not (Test-ProtectedPath -Path $Root)) {
            return
        }
        if (-not (Test-Path -LiteralPath $LogsDir)) {
            New-Item -ItemType Directory -Force -Path $LogsDir -ErrorAction Stop | Out-Null
        }
        Set-ProtectedPath -Path $LogsDir
        $script:LogReady = $true
        $logFile = Join-Path $LogsDir ('install-' + (Get-Date -Format 'yyyyMMdd') + '.log')
        foreach ($queued in $script:LogQueue) {
            try {
                Add-Content -LiteralPath $logFile -Value $queued -Encoding UTF8 -ErrorAction Stop
            }
            catch {
            }
        }
        $script:LogQueue.Clear()
    }
    catch {
        $script:LogReady = $false
    }
}

function Test-IsReparse([string]$Path) {
    try {
        $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
        return (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)
    }
    catch {
        return $false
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

function New-ProtectedSecurity([bool]$IsDirectory) {
    $sd = if ($IsDirectory) {
        New-Object System.Security.AccessControl.DirectorySecurity
    }
    else {
        New-Object System.Security.AccessControl.FileSecurity
    }

    $sd.SetAccessRuleProtection($true, $false)
    $system = New-Object System.Security.Principal.SecurityIdentifier 'S-1-5-18'
    $admins = New-Object System.Security.Principal.SecurityIdentifier 'S-1-5-32-544'
    $users = New-Object System.Security.Principal.SecurityIdentifier 'S-1-5-32-545'
    $allow = [System.Security.AccessControl.AccessControlType]::Allow

    if ($IsDirectory) {
        $inherit = [System.Security.AccessControl.InheritanceFlags]'ContainerInherit, ObjectInherit'
        $prop = [System.Security.AccessControl.PropagationFlags]::None
        $sd.AddAccessRule((New-Object System.Security.AccessControl.FileSystemAccessRule($system, 'FullControl', $inherit, $prop, $allow)))
        $sd.AddAccessRule((New-Object System.Security.AccessControl.FileSystemAccessRule($admins, 'FullControl', $inherit, $prop, $allow)))
        $sd.AddAccessRule((New-Object System.Security.AccessControl.FileSystemAccessRule($users, 'ReadAndExecute', $inherit, $prop, $allow)))
    }
    else {
        $sd.AddAccessRule((New-Object System.Security.AccessControl.FileSystemAccessRule($system, 'FullControl', $allow)))
        $sd.AddAccessRule((New-Object System.Security.AccessControl.FileSystemAccessRule($admins, 'FullControl', $allow)))
        $sd.AddAccessRule((New-Object System.Security.AccessControl.FileSystemAccessRule($users, 'ReadAndExecute', $allow)))
    }

    return $sd
}

function Test-ProtectedPath {
    param([string]$Path)

    try {
        $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
        if (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
            return $false
        }

        $isDirectory = [bool]$item.PSIsContainer
        $acl = Get-Acl -LiteralPath $Path -ErrorAction Stop
        $ownerSid = $null
        try {
            $ownerSid = (New-Object System.Security.Principal.NTAccount($acl.Owner)).Translate(
                [System.Security.Principal.SecurityIdentifier]).Value
        }
        catch {
            return $false
        }

        if ($ownerSid -ne 'S-1-5-18' -and $ownerSid -ne 'S-1-5-32-544') {
            return $false
        }

        if (-not $acl.AreAccessRulesProtected) {
            return $false
        }

        $rules = @($acl.GetAccessRules($true, $true, [System.Security.Principal.SecurityIdentifier]))
        if ($rules.Count -ne 3) {
            return $false
        }

        $seen = @{}
        foreach ($rule in $rules) {
            $sid = $rule.IdentityReference.Value
            if ($rule.AccessControlType -ne [System.Security.AccessControl.AccessControlType]::Allow) {
                return $false
            }
            if ($seen.ContainsKey($sid) -or $protectedSids -notcontains $sid) {
                return $false
            }
            $seen[$sid] = $true
            $mask = [int]$rule.FileSystemRights
            if ($sid -eq 'S-1-5-18' -or $sid -eq 'S-1-5-32-544') {
                if (($mask -band $fullControlMask) -ne $fullControlMask) {
                    return $false
                }
            }
            else {
                if (($mask -band $readExecMask) -ne $readExecMask) {
                    return $false
                }
                if (($mask -band (-bnot $readExecMask)) -ne 0) {
                    return $false
                }
            }

            if ($isDirectory) {
                if ($rule.InheritanceFlags -ne [System.Security.AccessControl.InheritanceFlags]'ContainerInherit, ObjectInherit') {
                    return $false
                }
            }
            elseif ($rule.InheritanceFlags -ne [System.Security.AccessControl.InheritanceFlags]::None) {
                return $false
            }

            if ($rule.PropagationFlags -ne [System.Security.AccessControl.PropagationFlags]::None) {
                return $false
            }
        }

        return ($seen.Count -eq 3 -and $seen.ContainsKey('S-1-5-18') -and $seen.ContainsKey('S-1-5-32-544') -and $seen.ContainsKey('S-1-5-32-545'))
    }
    catch {
        return $false
    }
}

function Set-ProtectedPath {
    param([string]$Path)

    $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
    if (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
        throw ('Refusing to change the ACL of a reparse point: ' + $Path)
    }

    # Owner is set separately: Set-Acl is used for the protected DACL only, so
    # the action does not depend on owner-changing privileges beyond icacls.
    & icacls.exe $Path /setowner '*S-1-5-32-544' /C /Q | Out-Null
    $ownerSid = Get-OwnerSid $Path
    if ($trustedOwnerSids -notcontains $ownerSid) {
        throw ("Could not set a trusted owner (SYSTEM/Administrators) on '{0}': owner is '{1}'." -f $Path, $ownerSid)
    }

    $sd = New-ProtectedSecurity -IsDirectory ([bool]$item.PSIsContainer)
    Set-Acl -LiteralPath $Path -AclObject $sd -ErrorAction Stop
    if (-not (Test-ProtectedPath -Path $Path)) {
        throw ('ACL verification failed after hardening: ' + $Path)
    }
}

function Get-TreeItems {
    param([string]$RootPath)

    $items = New-Object System.Collections.ArrayList
    $stack = New-Object System.Collections.Stack
    $stack.Push($RootPath)
    while ($stack.Count -gt 0) {
        $dir = [string]$stack.Pop()
        foreach ($child in @(Get-ChildItem -LiteralPath $dir -Force -ErrorAction Stop)) {
            if (($child.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
                throw ('Reparse point under the ProgramData folder: ' + $child.FullName)
            }
            [void]$items.Add($child)
            if ($child.PSIsContainer) {
                $stack.Push($child.FullName)
            }
        }
    }
    return $items
}

function Test-TrustedChild([string]$Path) {
    try {
        $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
        if (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0) {
            return $false
        }

        $ownerSid = Get-OwnerSid $Path
        if ($trustedOwnerSids -notcontains $ownerSid) {
            return $false
        }

        $acl = Get-Acl -LiteralPath $Path -ErrorAction Stop
        # Explicit ACEs only: inherited ACEs from the old layout are stripped
        # when the protected DACL is re-applied, explicit foreign ACEs are not.
        foreach ($rule in @($acl.GetAccessRules($true, $false, [System.Security.Principal.SecurityIdentifier]))) {
            $sid = $rule.IdentityReference.Value
            if ($rule.AccessControlType -ne [System.Security.AccessControl.AccessControlType]::Allow) {
                return $false
            }
            if ($protectedSids -notcontains $sid) {
                return $false
            }
            $mask = [int]$rule.FileSystemRights
            if ($sid -eq 'S-1-5-32-545' -and (($mask -band (-bnot $readExecMask)) -ne 0)) {
                return $false
            }
            if (($mask -band (-bnot $fullControlMask)) -ne 0) {
                return $false
            }
        }
        return $true
    }
    catch {
        return $false
    }
}

function Test-ExistingTree {
    # $null: root does not exist; $true: trusted; $false: untrusted.
    if (-not (Test-Path -LiteralPath $Root)) {
        return $null
    }

    $item = Get-Item -LiteralPath $Root -Force -ErrorAction SilentlyContinue
    if ($null -eq $item -or -not $item.PSIsContainer) {
        return $false
    }
    if (-not (Test-ProtectedPath -Path $Root)) {
        return $false
    }

    try {
        $children = @(Get-TreeItems -RootPath $Root)
    }
    catch {
        return $false
    }

    foreach ($child in $children) {
        if (-not (Test-TrustedChild -Path $child.FullName)) {
            return $false
        }
    }
    return $true
}

function Move-RootToQuarantine([string]$Reason) {
    $leaf = 'YtUnblock.untrusted-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [guid]::NewGuid().ToString('N').Substring(0, 8)
    try {
        Rename-Item -LiteralPath $Root -NewName $leaf -ErrorAction Stop
    }
    catch {
        throw ("Refusing to use untrusted folder '$Root' ($Reason): it cannot be moved aside ($($_.Exception.Message)). Remove it manually and run the installer again.")
    }
    Write-Log ("untrusted ProgramData folder ($Reason) moved to '" + $leaf + "'; a fresh protected folder is created")
}

function Initialize-ProtectedRoot {
    $state = Test-ExistingTree
    if ($state -eq $false) {
        Move-RootToQuarantine -Reason 'owner, ACL, reparse point or explicit ACE check failed'
        $state = $null
    }

    if ($state -eq $null) {
        if (Test-Path -LiteralPath $Root) {
            $existing = Get-Item -LiteralPath $Root -Force -ErrorAction SilentlyContinue
            if ($null -eq $existing -or -not $existing.PSIsContainer) {
                Move-RootToQuarantine -Reason 'not a directory'
            }
        }
        if (-not (Test-Path -LiteralPath $Root)) {
            New-Item -ItemType Directory -Force -Path $Root -ErrorAction Stop | Out-Null
            Write-Log ('created protected ProgramData root: ' + $Root)
        }
    }

    $rootItem = Get-Item -LiteralPath $Root -Force -ErrorAction Stop
    if (-not $rootItem.PSIsContainer -or (($rootItem.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)) {
        throw ('ProgramData root is not a real directory: ' + $Root)
    }

    Set-ProtectedPath -Path $Root
    $children = @(Get-TreeItems -RootPath $Root)
    foreach ($child in $children) {
        Set-ProtectedPath -Path $child.FullName
    }

    if (-not (Test-ProtectedPath -Path $Root)) {
        throw 'ProgramData root failed the ACL verification.'
    }
    foreach ($child in $children) {
        if (-not (Test-ProtectedPath -Path $child.FullName)) {
            throw ('Item failed the ACL verification: ' + $child.FullName)
        }
    }

    Enable-FileLog
    Write-Log ('ProgramData root ready; hardened items: ' + $children.Count)
}

function Protect-TreeAndVerify {
    if (-not (Test-Path -LiteralPath $Root -PathType Container)) {
        throw ('ProgramData root is missing: ' + $Root)
    }
    Set-ProtectedPath -Path $Root
    $children = @(Get-TreeItems -RootPath $Root)
    foreach ($child in $children) {
        Set-ProtectedPath -Path $child.FullName
    }
    if (-not (Test-ProtectedPath -Path $Root)) {
        throw 'ProgramData root failed the ACL verification.'
    }
    foreach ($child in $children) {
        if (-not (Test-ProtectedPath -Path $child.FullName)) {
            throw ('Item failed the ACL verification: ' + $child.FullName)
        }
    }
    Write-Log ('protected tree verified: ' + $children.Count + ' item(s)')
}

function Assert-TrustedOwners {
    param([string[]]$Paths)

    foreach ($path in $Paths) {
        if ([string]::IsNullOrWhiteSpace($path) -or -not (Test-Path -LiteralPath $path)) {
            continue
        }
        if (Test-IsReparse $path) {
            throw ("Refusing to use reparse point: '{0}'." -f $path)
        }
        $ownerSid = Get-OwnerSid $path
        if ($trustedOwnerSids -notcontains $ownerSid) {
            throw ("Refusing to install: '{0}' is owned by '{1}', not SYSTEM/Administrators/TrustedInstaller." -f $path, $ownerSid)
        }
    }

    Write-Log 'owner checks passed'
}

function Assert-ProtectedPaths {
    param([string[]]$Paths)

    foreach ($path in $Paths) {
        if ([string]::IsNullOrWhiteSpace($path) -or -not (Test-Path -LiteralPath $path)) {
            continue
        }

        if (Test-IsReparse $path) {
            throw ("Refusing to use reparse point: '{0}'." -f $path)
        }
        $ownerSid = Get-OwnerSid $path
        if ($trustedOwnerSids -notcontains $ownerSid) {
            throw ("Refusing to install: '{0}' is owned by '{1}', not SYSTEM/Administrators/TrustedInstaller." -f $path, $ownerSid)
        }
        if (-not (Test-ProtectedPath -Path $path)) {
            throw ("Refusing to trust ACL of '{0}': expected protected SYSTEM/Administrators full control and Users read/execute only." -f $path)
        }
    }

    Write-Log 'owner and ACL checks passed'
}

function Get-RegistryProfilePath([string]$Sid) {
    try {
        return (Get-ItemProperty -LiteralPath ("HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\ProfileList\$Sid") -ErrorAction Stop).ProfileImagePath
    }
    catch {
        return $null
    }
}

function Test-ValidUserSid([string]$Sid) {
    if ([string]::IsNullOrWhiteSpace($Sid)) {
        return $false
    }
    if ($Sid -notmatch '^S-1-\d+(-\d+)+$') {
        return $false
    }
    return ($forbiddenSids -notcontains $Sid)
}

function Get-ProfileForSid([string]$Sid) {
    $profile = Get-RegistryProfilePath $Sid
    if ($profile -and (Test-Path -LiteralPath $profile -PathType Container)) {
        return $profile
    }
    return $null
}

function Get-AccountForSid([string]$Sid) {
    try {
        return (New-Object System.Security.Principal.SecurityIdentifier($Sid)).Translate(
            [System.Security.Principal.NTAccount]).Value
    }
    catch {
        return $Sid
    }
}

function Get-ValidatedUserBySid([string]$Sid) {
    if (-not (Test-ValidUserSid $Sid)) {
        return $null
    }
    $profile = Get-ProfileForSid $Sid
    if (-not $profile) {
        return $null
    }
    return [pscustomobject]@{ Sid = $Sid; Profile = $profile; Account = (Get-AccountForSid $Sid) }
}

function Get-InteractiveUser {
    param([string]$PreferredSid = '')

    # The MSI runs elevated as SYSTEM, possibly with an administrator account
    # that differs from the signed-in user (over-the-shoulder UAC). explorer.exe
    # belongs to the interactive session, so its owner is the user we configure.
    # Prefer an explorer.exe in the active console session; then the UserSID
    # property passed by the MSI; then any non-session-0 explorer; then the
    # current user when the script is run manually.

    $consoleSession = $null
    try {
        if (-not ('YtUnblockInstaller.WtsNative' -as [type])) {
            Add-Type -Namespace YtUnblockInstaller -Name WtsNative -ErrorAction Stop -MemberDefinition @'
[DllImport("kernel32.dll")]
public static extern uint WTSGetActiveConsoleSessionId();
'@
        }
        $consoleSession = [int64][YtUnblockInstaller.WtsNative]::WTSGetActiveConsoleSessionId()
    }
    catch {
        Write-Log ('active console session lookup failed: ' + $_.Exception.Message)
    }

    $explorers = @()
    try {
        $processes = @(Get-CimInstance Win32_Process -Filter "Name='explorer.exe'" -ErrorAction Stop)
        foreach ($process in $processes) {
            try {
                $owner = Invoke-CimMethod -InputObject $process -MethodName GetOwner -ErrorAction Stop
                if ($owner.ReturnValue -ne 0 -or -not $owner.User) {
                    continue
                }
                $account = if ($owner.Domain) { '{0}\{1}' -f $owner.Domain, $owner.User } else { $owner.User }
                $sid = (New-Object System.Security.Principal.NTAccount($account)).Translate(
                    [System.Security.Principal.SecurityIdentifier]).Value
                if (-not (Test-ValidUserSid $sid)) {
                    continue
                }
                $profile = Get-ProfileForSid $sid
                if (-not $profile) {
                    continue
                }
                $explorers += [pscustomobject]@{
                    Sid       = $sid
                    Profile   = $profile
                    Account   = $account
                    SessionId = [int]$process.SessionId
                }
            }
            catch {
            }
        }
    }
    catch {
        Write-Log ('explorer.exe owner lookup failed: ' + $_.Exception.Message)
    }

    if ($null -ne $consoleSession -and $consoleSession -ne 0xFFFFFFFF) {
        $active = @($explorers | Where-Object { $_.SessionId -eq $consoleSession } | Select-Object -First 1)
        if ($active.Count -gt 0) {
            return $active[0]
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($PreferredSid)) {
        $preferred = Get-ValidatedUserBySid -Sid $PreferredSid
        if ($null -ne $preferred) {
            Write-Log 'interactive user resolved from the UserSID property (explorer.exe is not available in the active console session)'
            return $preferred
        }
    }

    $nonSessionZero = @($explorers | Where-Object { $_.SessionId -ne 0 } | Select-Object -First 1)
    if ($nonSessionZero.Count -gt 0) {
        return $nonSessionZero[0]
    }
    if ($explorers.Count -gt 0) {
        return $explorers[0]
    }

    try {
        $identity = [System.Security.Principal.WindowsIdentity]::GetCurrent()
        if ($identity.User.Value -ne 'S-1-5-18' -and (Test-ValidUserSid $identity.User.Value)) {
            $current = Get-ValidatedUserBySid -Sid $identity.User.Value
            if ($null -ne $current) {
                return $current
            }
        }
    }
    catch {
    }

    return $null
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

    # The root was verified/hardened before this function is called and the
    # settings file is hardened with the whole tree, so an existing file here is
    # owned by SYSTEM/Administrators and protected. Anything else is ignored.
    if (Test-Path -LiteralPath $SettingsPath) {
        if ((Test-IsReparse $SettingsPath) -or -not (Test-ProtectedPath -Path $SettingsPath)) {
            Write-Log 'existing service-settings.json is not a trusted protected file; defaults will be generated'
        }
        else {
            try {
                $old = Get-Content -LiteralPath $SettingsPath -Raw | ConvertFrom-Json
                if ($old.strategyId) { $strategyId = [string]$old.strategyId }
                if ($old.strategyArgs) { $strategyArgs = [string]$old.strategyArgs }
                if ($null -ne $old.watchdogIntervalSeconds) { $watchdog = [int]$old.watchdogIntervalSeconds }
                if ($null -ne $old.maxRestartsPerWindow) { $maxRestarts = [int]$old.maxRestartsPerWindow }
                if ($null -ne $old.restartWindowMinutes) { $restartWindow = [int]$old.restartWindowMinutes }
                Write-Log 'existing trusted service-settings.json found, strategy kept'
            }
            catch {
                Write-Log ('could not read existing service-settings.json: ' + $_.Exception.Message)
            }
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
    $tempPath = $SettingsPath + '.tmp'
    if (Test-Path -LiteralPath $tempPath) {
        Remove-Item -LiteralPath $tempPath -Force -ErrorAction SilentlyContinue
    }
    Set-Content -LiteralPath $tempPath -Value $json -Encoding UTF8
    Move-Item -LiteralPath $tempPath -Destination $SettingsPath -Force
    Write-Log ('wrote ' + $SettingsPath)
}

function Set-AppLaunchWithWindows {
    param(
        [pscustomobject]$User,
        [bool]$Enabled
    )

    if ($null -eq $User -or [string]::IsNullOrWhiteSpace($User.Profile)) {
        return
    }

    $settingsFile = Join-Path $User.Profile 'AppData\Local\YtUnblock\settings.json'
    try {
        if (Test-Path -LiteralPath $settingsFile -PathType Leaf) {
            $raw = Get-Content -LiteralPath $settingsFile -Raw
            $appSettings = $null
            try {
                $appSettings = $raw | ConvertFrom-Json
            }
            catch {
                Write-Log ('app settings is not valid JSON; launchWithWindows was not changed: ' + $_.Exception.Message)
                return
            }
            if ($null -eq $appSettings) {
                $appSettings = [pscustomobject]@{}
            }

            if ($appSettings.PSObject.Properties.Name -contains 'launchWithWindows') {
                $appSettings.launchWithWindows = $Enabled
            }
            else {
                $appSettings | Add-Member -NotePropertyName 'launchWithWindows' -NotePropertyValue $Enabled -Force
            }

            $appSettings | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath $settingsFile -Encoding UTF8
            Write-Log ('launchWithWindows=' + $Enabled.ToString().ToLower() + ' in ' + $settingsFile)
        }
        elseif ($Enabled) {
            $settingsDir = Split-Path -Parent $settingsFile
            New-Item -ItemType Directory -Force -Path $settingsDir | Out-Null
            '{ "launchWithWindows": true }' | Set-Content -LiteralPath $settingsFile -Encoding UTF8
            Write-Log ('launchWithWindows=true in ' + $settingsFile)
        }
        else {
            Write-Log 'app settings not found; launchWithWindows is already disabled'
        }
    }
    catch {
        Write-Log ('could not update app settings for autostart: ' + $_.Exception.Message)
    }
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
    Set-AppLaunchWithWindows -User $User -Enabled $true
}

function Disable-Autostart {
    param([pscustomobject]$User)

    if ($null -eq $User) {
        Write-Log 'autostart cleanup skipped: interactive user is unknown'
        return
    }

    $link = Join-Path $User.Profile 'AppData\Roaming\Microsoft\Windows\Start Menu\Programs\Startup\YtUnblock.lnk'
    if (Test-Path -LiteralPath $link) {
        try {
            Remove-Item -LiteralPath $link -Force -ErrorAction Stop
            Write-Log ('removed autostart shortcut: ' + $link)
        }
        catch {
            Write-Log ('could not remove autostart shortcut: ' + $_.Exception.Message)
        }
    }

    Set-AppLaunchWithWindows -User $User -Enabled $false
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

    # Read-only pre-checks before anything is changed.
    Assert-TrustedOwners -Paths @($InstallDir, $exe)

    $user = Get-InteractiveUser -PreferredSid $UserSid
    if ($null -eq $user -or [string]::IsNullOrWhiteSpace($user.Sid)) {
        throw 'Could not determine the interactive user (no explorer.exe in the active console session and no usable UserSID/property). A user must be signed in or UserSID must be passed.'
    }

    if (-not (Test-ValidUserSid $user.Sid)) {
        throw ('Refusing broad, built-in or invalid user SID: ' + $user.Sid)
    }

    Write-Log ('interactive user: ' + $user.Account + ' (' + $user.Sid + ')')
    Write-Log ('install dir: ' + $InstallDir)

    Stop-YtService 30

    # Verify owner/ACL BEFORE writing anything; quarantine an untrusted root.
    Initialize-ProtectedRoot

    foreach ($dir in @($Root, $LogsDir, $StateDir, $BundleDir, (Join-Path $BundleDir 'bin'), (Join-Path $BundleDir 'lists'))) {
        if (Test-Path -LiteralPath $dir) {
            $item = Get-Item -LiteralPath $dir -Force -ErrorAction Stop
            if (-not $item.PSIsContainer -or (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)) {
                throw ('Refusing to use a non-directory or reparse point: ' + $dir)
            }
        }
        else {
            New-Item -ItemType Directory -Force -Path $dir -ErrorAction Stop | Out-Null
        }
    }

    # Settings are read from an existing trusted file only; a quarantined root
    # starts without service-settings.json and gets fresh defaults.
    Write-ServiceSettings -Sid $user.Sid

    # Re-apply the protected DACL from scratch to every item (including files
    # the MSI copied and the settings file just written) and verify the tree.
    Protect-TreeAndVerify

    Assert-ProtectedPaths -Paths @(
        $Root,
        $LogsDir,
        $StateDir,
        $BundleDir,
        (Join-Path $BundleDir 'bin'),
        (Join-Path $BundleDir 'bin\winws.exe'),
        (Join-Path $BundleDir 'lists'),
        (Join-Path $BundleDir 'lists\list-google.txt'),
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
        if (Test-IsReparse $legacyServiceDir) {
            Write-Log 'legacy ProgramData\service is a reparse point; left untouched'
        }
        else {
            try {
                Remove-Item -LiteralPath $legacyServiceDir -Recurse -Force -ErrorAction Stop
                Write-Log 'removed legacy ProgramData\service folder'
            }
            catch {
                Write-Log ('could not remove legacy ProgramData\service: ' + $_.Exception.Message)
            }
        }
    }

    # Keep a copy of this script for the uninstall custom action: the MSI
    # removes the Program Files copy before the cleanup action runs. The copy is
    # mandatory; without it CleanupUninstall cannot run.
    $helperDest = Join-Path $StateDir 'service-ca.ps1'
    try {
        Copy-Item -LiteralPath $PSCommandPath -Destination $helperDest -Force -ErrorAction Stop
        Set-ProtectedPath -Path $helperDest
        if (-not (Test-ProtectedPath -Path $helperDest)) {
            throw 'ACL verification failed'
        }
    }
    catch {
        throw ('Could not place the uninstall helper in ProgramData: ' + $_.Exception.Message)
    }
    Write-Log ('uninstall helper copied to ' + $helperDest)

    # Autostart is a feature; the marker value is written by WriteRegistryValues
    # before this deferred action runs. When the feature is deselected during a
    # Change (maintenance) the marker disappears, so remove the shortcut and
    # reset launchWithWindows instead of keeping the old autostart.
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
    else {
        Disable-Autostart -User $user
    }

    # Final verification after all writes.
    Assert-ProtectedPaths -Paths @($Root, $StateDir, $helperDest, $SettingsPath, $BundleDir, (Join-Path $BundleDir 'bin\winws.exe'))
    Write-Log ('installed; service binPath points to ' + $exe)
}

function Invoke-Uninstall {
    $RemoveUserData = $RemoveUserData.Trim().Trim('"')
    $UserSid = $UserSid.Trim().Trim('"')

    # Enable logging only when ProgramData exists and is a real directory.
    if ((Test-Path -LiteralPath $Root) -and -not (Test-IsReparse $Root)) {
        try {
            if (Test-ProtectedPath -Path $Root) {
                if (-not (Test-Path -LiteralPath $LogsDir)) {
                    New-Item -ItemType Directory -Force -Path $LogsDir -ErrorAction Stop | Out-Null
                    Set-ProtectedPath -Path $LogsDir
                }
                $script:LogReady = $true
                $logFile = Join-Path $LogsDir ('install-' + (Get-Date -Format 'yyyyMMdd') + '.log')
                foreach ($queued in $script:LogQueue) {
                    try { Add-Content -LiteralPath $logFile -Value $queued -Encoding UTF8 -ErrorAction Stop } catch { }
                }
                $script:LogQueue.Clear()
            }
        }
        catch {
            $script:LogReady = $false
        }
    }
    if (-not $script:LogReady) {
        # Never touch ProgramData (missing or untrusted): emit queued lines to stderr.
        try {
            foreach ($queued in $script:LogQueue) { [Console]::Error.WriteLine($queued) }
        }
        catch {
        }
    }

    $removed = Remove-YtService
    if (-not $removed) {
        Write-Log 'service deletion is pending; a reboot may be required'
    }

    $user = Get-InteractiveUser -PreferredSid $UserSid
    if ($null -eq $user) {
        Write-Log 'interactive user could not be determined during uninstall'
    }
    Disable-Autostart -User $user

    if ($RemoveUserData -eq '1') {
        if ($null -eq $user) {
            Write-Log 'WARNING: REMOVEUSERDATA=1 was requested, but the interactive user could not be determined; user data in %LOCALAPPDATA%\YtUnblock was not removed.'
        }
        else {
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
    }
    else {
        Write-Log 'user settings kept (REMOVEUSERDATA is not set)'
    }

    $cleanupPaths = @(
        (Join-Path $Root 'service'),
        (Join-Path $Root 'setup'),
        $SettingsPath,
        (Join-Path $Root 'bundle')
    )
    foreach ($path in $cleanupPaths) {
        if (-not (Test-Path -LiteralPath $path)) {
            continue
        }
        if (Test-IsReparse $path) {
            Write-Log ('skipped reparse point during cleanup: ' + $path)
            continue
        }
        try {
            Remove-Item -LiteralPath $path -Recurse -Force -ErrorAction Stop
        }
        catch {
            Write-Log ('could not remove ' + $path + ': ' + $_.Exception.Message)
        }
    }

    $winws = Get-Process -Name 'winws' -ErrorAction SilentlyContinue
    if ($winws) {
        Write-Log ('winws is still running (PID ' + (($winws | Select-Object -ExpandProperty Id) -join ', ') + '); it was not started by this installer')
    }

    if ((Test-Path -LiteralPath $Root) -and -not (Test-IsReparse $Root)) {
        $remaining = @(Get-ChildItem -LiteralPath $Root -Force -ErrorAction SilentlyContinue |
            Where-Object Name -ne 'logs')
        if ($remaining.Count -eq 0) {
            Write-Log 'uninstall cleanup done'
        }
        else {
            Write-Log ('kept in ProgramData: ' + (($remaining | Select-Object -ExpandProperty Name) -join ', '))
        }

        # Logs go last so that no later Write-Log recreates the folder.
        $script:LogReady = $false
        if (Test-Path -LiteralPath $LogsDir) {
            if (Test-IsReparse $LogsDir) {
                Write-Log 'logs folder is a reparse point; left untouched'
            }
            else {
                Remove-Item -LiteralPath $LogsDir -Recurse -Force -ErrorAction SilentlyContinue
            }
        }

        if (Test-Path -LiteralPath $Root) {
            $left = @(Get-ChildItem -LiteralPath $Root -Force -ErrorAction SilentlyContinue)
            if ($left.Count -eq 0) {
                Remove-Item -LiteralPath $Root -Force -ErrorAction SilentlyContinue
            }
        }
    }
}

function Invoke-Rollback {
    # A failed first install must not leave a service pointing at removed files
    # or installer-created ProgramData artifacts behind. User profile data is
    # never touched here.
    Write-Log 'rollback started'
    if (-not $script:LogReady) {
        try {
            if ((Test-Path -LiteralPath $Root) -and -not (Test-IsReparse $Root) -and (Test-ProtectedPath -Path $Root)) {
                if (-not (Test-Path -LiteralPath $LogsDir)) {
                    New-Item -ItemType Directory -Force -Path $LogsDir -ErrorAction Stop | Out-Null
                    Set-ProtectedPath -Path $LogsDir
                }
                $script:LogReady = $true
            }
        }
        catch {
            $script:LogReady = $false
        }
    }

    if (Remove-YtService) {
        Write-Log 'rollback: service removed'
    }

    if ((Test-Path -LiteralPath $Root) -and -not (Test-IsReparse $Root)) {
        foreach ($path in @((Join-Path $Root 'service'), $StateDir, $SettingsPath, $BundleDir)) {
            if (-not (Test-Path -LiteralPath $path)) {
                continue
            }
            if (Test-IsReparse $path) {
                Write-Log ('rollback: skipped reparse point ' + $path)
                continue
            }
            try {
                Remove-Item -LiteralPath $path -Recurse -Force -ErrorAction Stop
                Write-Log ('rollback: removed ' + $path)
            }
            catch {
                Write-Log ('rollback: could not remove ' + $path + ': ' + $_.Exception.Message)
            }
        }
    }

    Write-Log 'rollback finished'
    $script:LogReady = $false
    if ((Test-Path -LiteralPath $LogsDir) -and -not (Test-IsReparse $LogsDir)) {
        Remove-Item -LiteralPath $LogsDir -Recurse -Force -ErrorAction SilentlyContinue
    }
    if ((Test-Path -LiteralPath $Root) -and -not (Test-IsReparse $Root)) {
        $left = @(Get-ChildItem -LiteralPath $Root -Force -ErrorAction SilentlyContinue)
        if ($left.Count -eq 0) {
            Remove-Item -LiteralPath $Root -Force -ErrorAction SilentlyContinue
        }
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
    if (-not $script:LogReady) {
        try {
            [Console]::Error.WriteLine('[YtUnblock ' + $Action + '] FAILED: ' + $_.Exception.Message)
        }
        catch {
        }
    }
    exit 1
}
