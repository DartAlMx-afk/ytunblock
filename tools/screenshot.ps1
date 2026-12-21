# Captures the YtUnblock main window into docs/screenshot.png.
# CopyFromScreen is used instead of PrintWindow because PrintWindow does not
# composite the WebView2 surface, and the WPF panel needs a real desktop frame.

param(
    [string]$OutFile = (Join-Path $PSScriptRoot "..\docs\screenshot.png"),
    [string]$ProcessName = "YtUnblock"
)

Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.Windows.Forms

Add-Type @"
using System;
using System.Runtime.InteropServices;
public static class Win32Shot {
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
    [DllImport("user32.dll")] public static extern bool BringWindowToTop(IntPtr hWnd);
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr hWnd, out RECT rect);
    [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
    [DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr hWnd, IntPtr after, int x, int y, int cx, int cy, uint flags);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
    [DllImport("user32.dll")] public static extern bool AttachThreadInput(uint attach, uint attachTo, bool doAttach);
    [DllImport("user32.dll", CharSet = CharSet.Auto)] public static extern int GetWindowText(IntPtr hWnd, System.Text.StringBuilder text, int count);
    [StructLayout(LayoutKind.Sequential)] public struct RECT { public int Left, Top, Right, Bottom; }
}
"@

[Win32Shot]::SetProcessDPIAware() | Out-Null

$proc = Get-Process -Name $ProcessName -ErrorAction Stop |
    Where-Object { $_.MainWindowHandle -ne 0 } |
    Select-Object -First 1

if (-not $proc) {
    throw "No visible window found for process '$ProcessName'."
}

$handle = $proc.MainWindowHandle
$title = New-Object System.Text.StringBuilder 256
[Win32Shot]::GetWindowText($handle, $title, 256) | Out-Null
Write-Output "Window: '$title' handle=$handle"

# Force the window above the foreground window; plain SetForegroundWindow is
# often ignored unless the calling thread shares input state with the owner.
$foreground = [Win32Shot]::GetForegroundWindow()

if ($foreground -ne $handle) {
    # Force the window above the foreground window; plain SetForegroundWindow is
    # often ignored unless the calling thread shares input state with the owner.
    $foregroundPid = 0
    $foregroundThread = [Win32Shot]::GetWindowThreadProcessId($foreground, [ref]$foregroundPid)
    $currentThread = [Win32Shot]::GetWindowThreadProcessId($handle, [ref]$foregroundPid)

    [Win32Shot]::AttachThreadInput($currentThread, $foregroundThread, $true) | Out-Null
    [Win32Shot]::ShowWindow($handle, 6) | Out-Null      # SW_MINIMIZE
    Start-Sleep -Milliseconds 350
    [Win32Shot]::ShowWindow($handle, 9) | Out-Null      # SW_RESTORE
    [Win32Shot]::BringWindowToTop($handle) | Out-Null
    [Win32Shot]::SetForegroundWindow($handle) | Out-Null
    [Win32Shot]::AttachThreadInput($currentThread, $foregroundThread, $false) | Out-Null
}

[Win32Shot]::SetWindowPos($handle, [IntPtr](-1), 0, 0, 0, 0, 0x43) | Out-Null  # TOPMOST | NOMOVE | NOSIZE | SHOWWINDOW
Start-Sleep -Milliseconds 2200

$rect = New-Object Win32Shot+RECT
if (-not [Win32Shot]::GetWindowRect($handle, [ref]$rect)) {
    throw "GetWindowRect failed."
}

$width = $rect.Right - $rect.Left
$height = $rect.Bottom - $rect.Top
if ($width -le 0 -or $height -le 0) {
    throw "Invalid window size: ${width}x${height}"
}

$virtual = [System.Windows.Forms.SystemInformation]::VirtualScreen
$screen = New-Object System.Drawing.Bitmap($virtual.Width, $virtual.Height)
$screenGraphics = [System.Drawing.Graphics]::FromImage($screen)
$screenGraphics.CopyFromScreen($virtual.X, $virtual.Y, 0, 0, $screen.Size)
$screenGraphics.Dispose()

$bitmap = New-Object System.Drawing.Bitmap($width, $height)
$graphics = [System.Drawing.Graphics]::FromImage($bitmap)
$graphics.DrawImage(
    $screen,
    (New-Object System.Drawing.Rectangle(0, 0, $width, $height)),
    (New-Object System.Drawing.Rectangle(($rect.Left - $virtual.X), ($rect.Top - $virtual.Y), $width, $height)),
    [System.Drawing.GraphicsUnit]::Pixel)
$graphics.Dispose()
$screen.Dispose()

$dir = Split-Path -Parent $OutFile
if (-not (Test-Path $dir)) {
    New-Item -ItemType Directory -Path $dir -Force | Out-Null
}

$bitmap.Save($OutFile, [System.Drawing.Imaging.ImageFormat]::Png)
$bitmap.Dispose()

Write-Output "Saved $OutFile (${width}x${height})"
