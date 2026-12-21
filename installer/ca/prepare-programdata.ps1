<#
    YtUnblock installer helper: prepares %ProgramData%\YtUnblock BEFORE the MSI
    copies the zapret bundle there (PrepareProgramData custom action).

    The MSI installs the bundle into CommonAppDataFolder\YtUnblock\bundle.
    On Windows every user can create folders in C:\ProgramData, so an
    unprivileged user can pre-create C:\ProgramData\YtUnblock with an explicit
    ACE for themselves and later tamper with the files the SYSTEM service runs.
    This action runs first (deferred, LocalSystem, before InstallFiles):

      1. checks the existing root and every existing child (no reparse points,
         owner SYSTEM/Administrators, strict protected DACL on the root, no
         foreign explicit ACEs on children);
      2. if anything is untrusted, renames the old folder to
         YtUnblock.untrusted-<timestamp>-<id> (never traverses or trusts it) and
         creates a fresh folder; if the rename fails the install stops with a
         clear error asking to remove the folder manually;
      3. builds a protected DACL from scratch: SYSTEM:F, Administrators:F,
         Users:RX (inherited by new children), owner Administrators;
      4. re-applies the same protected DACL to every existing child and verifies
         the result (owner + exact ACE set) before exiting.

    The script is embedded into the MSI as base64 -EncodedCommand by build.ps1
    because the installed copy in Program Files does not exist yet at this
    point of the execute sequence. Windows PowerShell 5.1; keep it ASCII-only.
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'

$Root = Join-Path $env:ProgramData 'YtUnblock'
$LogsDir = Join-Path $Root 'logs'

$trustedOwnerSids = @(
    'S-1-5-18',
    'S-1-5-32-544',
    'S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464'
)
$protectedSids = @('S-1-5-18', 'S-1-5-32-544', 'S-1-5-32-545')
$fullControlMask = 2032127
$readExecMask = 1179817

$script:LogReady = $false
$script:Messages = New-Object System.Collections.ArrayList

function Write-Message([string]$Message) {
    $line = '{0} [Prepare] {1}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $Message
    [void]$script:Messages.Add($line)
    [Console]::Out.WriteLine($line)
    if ($script:LogReady) {
        try {
            Add-Content -LiteralPath (Join-Path $LogsDir ('install-' + (Get-Date -Format 'yyyyMMdd') + '.log')) -Value $line -Encoding UTF8 -ErrorAction Stop
        }
        catch {
        }
    }
}

function Enable-FileLog {
    if ($script:LogReady) { return }
    try {
        $item = Get-Item -LiteralPath $Root -Force -ErrorAction Stop
        if (-not $item.PSIsContainer -or (($item.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)) { return }
        if (-not (Test-ProtectedPath -Path $Root)) { return }
        if (-not (Test-Path -LiteralPath $LogsDir)) {
            New-Item -ItemType Directory -Force -Path $LogsDir -ErrorAction Stop | Out-Null
        }
        Set-ProtectedPath -Path $LogsDir
        if (-not (Test-ProtectedPath -Path $LogsDir)) { return }
        $script:LogReady = $true
        foreach ($line in $script:Messages) {
            try {
                Add-Content -LiteralPath (Join-Path $LogsDir ('install-' + (Get-Date -Format 'yyyyMMdd') + '.log')) -Value $line -Encoding UTF8 -ErrorAction Stop
            }
            catch {
            }
        }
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
    Write-Message ("untrusted ProgramData folder ($Reason) moved to '" + $leaf + "'; a fresh protected folder is created")
}

try {
    Write-Message 'preparing ProgramData root'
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
            Write-Message ('created ' + $Root)
        }
    }

    $rootItem = Get-Item -LiteralPath $Root -Force -ErrorAction Stop
    if (-not $rootItem.PSIsContainer -or (($rootItem.Attributes -band [System.IO.FileAttributes]::ReparsePoint) -ne 0)) {
        throw ('ProgramData root is not a real directory: ' + $Root)
    }

    Set-ProtectedPath -Path $Root
    Write-Message 'root ACL rebuilt: protected, SYSTEM/Administrators full control, Users read/execute'

    $children = @(Get-TreeItems -RootPath $Root)
    foreach ($child in $children) {
        Set-ProtectedPath -Path $child.FullName
    }
    Write-Message ('existing items hardened: ' + $children.Count)

    if (-not (Test-ProtectedPath -Path $Root)) {
        throw 'ProgramData root failed the ACL verification.'
    }
    foreach ($child in $children) {
        if (-not (Test-ProtectedPath -Path $child.FullName)) {
            throw ('Item failed the ACL verification: ' + $child.FullName)
        }
    }

    if (-not (Test-Path -LiteralPath $LogsDir)) {
        New-Item -ItemType Directory -Force -Path $LogsDir -ErrorAction Stop | Out-Null
    }
    Set-ProtectedPath -Path $LogsDir
    Enable-FileLog
    Write-Message 'ProgramData root is ready'
    exit 0
}
catch {
    Write-Message ('FAILED: ' + $_.Exception.Message)
    try { [Console]::Error.WriteLine('[YtUnblock Prepare] FAILED: ' + $_.Exception.Message) } catch { }
    exit 1
}
