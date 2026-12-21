<#
    YtUnblock installer helper: ensures Microsoft Edge WebView2 Runtime (x64)
    is installed. Runs as a deferred LocalSystem custom action (EnsureWebView2)
    from INSTALLDIR\setup\webview2-prereq.ps1.

    If the runtime is already present (HKLM registry pv or the EdgeWebView
    Application folder), exits 0. Otherwise runs the bundled Evergreen
    Standalone Installer silently and waits until the runtime appears (up to
    120 s). Exit code 0 means the runtime is ready; any other code fails the
    MSI instead of leaving an app that cannot open its window.

    Keep this script ASCII-safe: it is run by Windows PowerShell 5.1 under
    SYSTEM in silent installs (msiexec /qn, UILevel=2).
#>
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'

$ClientId = '{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}'
$InstallDir = Split-Path -Parent $PSScriptRoot
$PrereqExe = Join-Path $InstallDir 'prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe'
$WaitSeconds = 120

function Write-Log([string]$Message) {
    Write-Host ('[YtUnblock WebView2] ' + $Message)
}

function Get-WebView2Version {
    $keys = @(
        "HKLM:\SOFTWARE\WOW6432Node\Microsoft\EdgeUpdate\Clients\$ClientId",
        "HKLM:\SOFTWARE\Microsoft\EdgeUpdate\Clients\$ClientId"
    )

    foreach ($key in $keys) {
        try {
            $pv = (Get-ItemProperty -LiteralPath $key -Name 'pv' -ErrorAction Stop).pv
            if (-not [string]::IsNullOrWhiteSpace($pv) -and $pv.Trim() -ne '0.0.0.0') {
                return $pv.Trim()
            }
        }
        catch {
        }
    }

    return $null
}

function Test-WebView2Runtime {
    if (Get-WebView2Version) {
        return $true
    }

    $roots = @()
    $x86 = [Environment]::GetFolderPath('ProgramFilesX86')
    if ([string]::IsNullOrWhiteSpace($x86)) {
        $x86 = [Environment]::GetEnvironmentVariable('ProgramFiles(x86)')
    }
    if (-not [string]::IsNullOrWhiteSpace($x86)) {
        $roots += (Join-Path $x86 'Microsoft\EdgeWebView\Application')
    }

    $x64 = [Environment]::GetFolderPath('ProgramFiles')
    if ([string]::IsNullOrWhiteSpace($x64)) {
        $x64 = [Environment]::GetEnvironmentVariable('ProgramFiles')
    }
    if (-not [string]::IsNullOrWhiteSpace($x64)) {
        $roots += (Join-Path $x64 'Microsoft\EdgeWebView\Application')
    }

    foreach ($root in $roots) {
        try {
            if (-not (Test-Path -LiteralPath $root -PathType Container)) {
                continue
            }

            foreach ($dir in (Get-ChildItem -LiteralPath $root -Directory -ErrorAction Stop)) {
                if (Test-Path -LiteralPath (Join-Path $dir.FullName 'msedgewebview2.exe') -PathType Leaf) {
                    return $true
                }
            }
        }
        catch {
        }
    }

    return $false
}

try {
    if (Test-WebView2Runtime) {
        $version = Get-WebView2Version
        $suffix = if ($version) { ' (pv ' + $version + ')' } else { '' }
        Write-Log ('WebView2 Runtime is already installed' + $suffix)
        exit 0
    }

    if (-not (Test-Path -LiteralPath $PrereqExe -PathType Leaf)) {
        Write-Log ('bundled installer not found: ' + $PrereqExe)
        exit 1603
    }

    Write-Log ('WebView2 Runtime not found, installing silently from ' + $PrereqExe)
    $process = Start-Process -FilePath $PrereqExe -ArgumentList '/silent', '/install' -Wait -PassThru
    $exitCode = $process.ExitCode
    Write-Log ('WebView2 installer exited with code ' + $exitCode)
    if ($exitCode -ne 0 -and $exitCode -ne 3010) {
        Write-Log ('WebView2 installer failed with exit code ' + $exitCode)
        exit 1603
    }

    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-WebView2Runtime) {
            $version = Get-WebView2Version
            $suffix = if ($version) { ' (pv ' + $version + ')' } else { '' }
            Write-Log ('WebView2 Runtime installed' + $suffix)
            exit 0
        }

        Start-Sleep -Seconds 2
    }

    Write-Log ('WebView2 Runtime did not appear within ' + $WaitSeconds + ' seconds')
    exit 1603
}
catch {
    Write-Log ('FAILED: ' + $_.Exception.Message)
    exit 1603
}
