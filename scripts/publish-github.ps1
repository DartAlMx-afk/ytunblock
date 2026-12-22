<#
.SYNOPSIS
    Publishes the YtUnblock source tree and a release to GitHub.

.DESCRIPTION
    Run after `gh auth login`. The script:

      1. validates the tag (^v?\d+\.\d+\.\d+$), the MSI version (via Windows
         Installer COM), the APK version and signature (aapt2/apkanalyzer/
         apksigner from Android build-tools when available) and the SHA-256 of
         both assets against the release notes;
      2. scans the APK (dex/resources/assets/res) for private LAN/CGNAT IP
         addresses such as 192.168.x.x or 100.64.x.x and stops if any are found
         (use -AllowPrivateIp only deliberately);
      3. checks git, gh and the GitHub login (if gh is missing or not logged in
         it explains what to do and exits with code 2);
      4. requires a clean `main` branch, creates the repository from local
         `main` if `origin` is missing, otherwise pushes `main`;
      5. creates a DRAFT GitHub Release for -Tag, uploads the MSI, the APK,
         update-windows.json (Windows update feed from installer\dist),
         update.json (Android update feed generated from the APK) and
         SHA256SUMS.txt, and only then publishes it with
         `gh release edit --draft=false`. If the release is already published
         the script stops without touching it.

    Both update manifests use relative file names (msiUrl/apkUrl), so clients
    resolve them next to /releases/latest/download/update-windows.json and
    /releases/latest/download/update.json.

    The assets are large, so the upload can take a while.

.PARAMETER RepoName
    Repository name for `gh repo create` (default: ytunblock).

.PARAMETER Visibility
    Repository visibility for `gh repo create`: public, private or internal.

.PARAMETER Tag
    Release tag (default: v1.2.1). Must match ^v?\d+\.\d+\.\d+$ and the MSI/APK
    versions.

.PARAMETER NotesFile
    Release notes file. By default docs\RELEASE_<version>.md is used.

.PARAMETER AllowPrivateIp
    Do not fail when private IP addresses are found inside the APK.

.PARAMETER CheckOnly
    Only run local artifact checks (MSI/APK versions, signature, SHA-256 vs
    notes, private IP scan) and exit without git/gh/network operations.

.EXAMPLE
    gh auth login
    powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\publish-github.ps1

.EXAMPLE
    powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\publish-github.ps1 -CheckOnly
#>
[CmdletBinding()]
param(
    [string]$RepoName = 'ytunblock',
    [ValidateSet('public', 'private', 'internal')]
    [string]$Visibility = 'public',
    [string]$Tag = 'v1.2.1',
    [string]$WindowsVersion = '',
    [string]$NotesFile = '',
    [switch]$AllowPrivateIp,
    [switch]$CheckOnly
)

$ErrorActionPreference = 'Stop'

try { [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false) } catch { }
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$Root = Split-Path -Parent $PSScriptRoot

if ($Tag -notmatch '^v?\d+\.\d+\.\d+$') {
    Write-Host ''
    Write-Host "Некорректный тег '$Tag': ожидается v<major>.<minor>.<patch>, например v1.2.2." -ForegroundColor Yellow
    exit 1
}
$version = $Tag -replace '^v', ''
$windowsVersion = if ([string]::IsNullOrWhiteSpace($WindowsVersion)) { $version } else { $WindowsVersion.Trim().TrimStart('v') }
if ($windowsVersion -notmatch '^\d+\.\d+\.\d+$') {
    Write-Host ''
    Write-Host "Некорректная версия Windows '$WindowsVersion': ожидается <major>.<minor>.<patch>." -ForegroundColor Yellow
    exit 1
}

if ([string]::IsNullOrWhiteSpace($NotesFile)) {
    $NotesFile = Join-Path $Root "docs\RELEASE_$version.md"
} elseif (-not [System.IO.Path]::IsPathRooted($NotesFile)) {
    $NotesFile = Join-Path $Root $NotesFile
}

$Msi = Join-Path $Root 'installer\dist\YtUnblock-Setup.msi'
$WindowsFeed = Join-Path $Root 'installer\dist\update-windows.json'
$VersionCodesFile = Join-Path $Root 'android\server\version-codes.json'
$AndroidNotesFile = Join-Path $Root 'android\server\notes.json'
$Apk = Join-Path $Root "android\dist\YtUnblock-android-$version-web.apk"
$Title = if ($windowsVersion -ne $version) {
    "YtUnblock Android $version + Windows $windowsVersion"
} else {
    "YtUnblock $version"
}

function Stop-WithMessage([string]$Message, [int]$ExitCode = 1) {
    Write-Host ''
    Write-Host $Message -ForegroundColor Yellow
    exit $ExitCode
}

# Runs gh with stderr kept non-terminating on Windows PowerShell 5.1.
# gh's stdout goes to the caller's output stream; the exit code is stored in
# $script:LastGhExit so it never mixes with captured stdout.
function Invoke-Gh {
    param([string[]]$Arguments)
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & gh @Arguments
        $script:LastGhExit = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previous
    }
}

function Get-MsiProperty([string]$MsiPath, [string]$Name) {
    $installer = New-Object -ComObject WindowsInstaller.Installer
    $db = $installer.OpenDatabase($MsiPath, 0)
    $view = $db.OpenView("SELECT Value FROM Property WHERE Property='$Name'")
    $null = $view.Execute()
    $record = $view.Fetch()
    if ($record) {
        return [string]$record.StringData(1)
    }
    return $null
}

function Get-NotesHash([string]$Text, [string]$FileName) {
    if ([string]::IsNullOrWhiteSpace($Text)) { return $null }
    foreach ($line in ($Text -split "`r?`n")) {
        if ($line.IndexOf($FileName, [StringComparison]::OrdinalIgnoreCase) -lt 0) { continue }
        $match = [regex]::Match($line, '`([0-9A-Fa-f]{64})`')
        if ($match.Success) { return $match.Groups[1].Value.ToUpperInvariant() }
    }
    return $null
}

function Get-JsonMapValue([string]$Path, [string]$Key) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $null }
    try {
        $map = Get-Content -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json
        $property = $map.PSObject.Properties[$Key]
        if ($null -ne $property) { return $property.Value }
    }
    catch { }
    return $null
}

function Get-AndroidSdkRoots {
    $roots = @()
    foreach ($value in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if (-not [string]::IsNullOrWhiteSpace($value)) { $roots += $value }
    }
    $roots += (Join-Path $env:LOCALAPPDATA 'Android\Sdk')
    $roots += (Join-Path $env:USERPROFILE 'AppData\Local\Android\Sdk')
    $roots += (Join-Path $Root 'tools\android')
    return @($roots | Where-Object { $_ -and (Test-Path -LiteralPath $_ -PathType Container) } | Select-Object -Unique)
}

function Find-AndroidBuildTool([string]$Name) {
    foreach ($sdk in (Get-AndroidSdkRoots)) {
        $buildTools = Join-Path $sdk 'build-tools'
        if (-not (Test-Path -LiteralPath $buildTools -PathType Container)) { continue }
        $dirs = @(Get-ChildItem -LiteralPath $buildTools -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending)
        foreach ($dir in $dirs) {
            $candidate = Join-Path $dir.FullName $Name
            if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
        }
    }
    $command = Get-Command $Name -ErrorAction SilentlyContinue
    if ($command) { return $command.Source }
    return $null
}

function Find-ApkAnalyzer {
    foreach ($sdk in (Get-AndroidSdkRoots)) {
        foreach ($relative in @('cmdline-tools\latest\bin\apkanalyzer.bat', 'tools\bin\apkanalyzer.bat', 'cmdline-tools\bin\apkanalyzer.bat')) {
            $candidate = Join-Path $sdk $relative
            if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
        }
    }
    $command = Get-Command 'apkanalyzer.bat', 'apkanalyzer' -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($command) { return $command.Source }
    return $null
}

function Invoke-BatchOrExe([string]$Tool, [string[]]$Arguments) {
    if ($Tool -match '\.(bat|cmd)$') {
        $quoted = @($Arguments | ForEach-Object { if ($_ -match '\s') { '"' + $_ + '"' } else { $_ } })
        $output = & cmd.exe /c ('"' + $Tool + '" ' + ($quoted -join ' ')) 2>&1 | Out-String
        return [pscustomobject]@{ ExitCode = $LASTEXITCODE; Output = $output }
    }
    $output = & $Tool @Arguments 2>&1 | Out-String
    return [pscustomobject]@{ ExitCode = $LASTEXITCODE; Output = $output }
}

function Get-ApkPrivateIps([string]$ApkPath) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $octet = '(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)'
    $pattern = 'https?://(?:10\.' + $octet + '\.' + $octet + '\.' + $octet +
        '|192\.168\.' + $octet + '\.' + $octet +
        '|172\.(?:1[6-9]|2\d|3[01])\.' + $octet + '\.' + $octet +
        '|100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.' + $octet + '\.' + $octet + ')(?![0-9.])'
    $regex = New-Object System.Text.RegularExpressions.Regex($pattern, [System.Text.RegularExpressions.RegexOptions]::Compiled)

    $findings = New-Object System.Collections.ArrayList
    $seen = @{}
    $zip = [System.IO.Compression.ZipFile]::OpenRead($ApkPath)
    try {
        foreach ($entry in $zip.Entries) {
            $name = $entry.FullName
            if ($name -match '^META-INF/') { continue }
            if ($name -notmatch '^(classes.*\.dex|resources\.arsc|AndroidManifest\.xml|assets/.+|res/(raw|xml|values|layout)/.+)$') { continue }
            if ($entry.Length -le 0 -or $entry.Length -gt 80MB) { continue }

            $stream = $entry.Open()
            $memory = New-Object System.IO.MemoryStream
            try {
                $stream.CopyTo($memory)
            }
            finally {
                $stream.Dispose()
            }
            $bytes = $memory.ToArray()
            $memory.Dispose()

            $texts = @(
                [System.Text.Encoding]::GetEncoding(28591).GetString($bytes),
                [System.Text.Encoding]::Unicode.GetString($bytes)
            )
            foreach ($text in $texts) {
                foreach ($match in $regex.Matches($text)) {
                    $ip = $match.Value
                    $key = $name + '|' + $ip
                    if ($seen.ContainsKey($key)) { continue }
                    $seen[$key] = $true
                    [void]$findings.Add([pscustomobject]@{ Entry = $name; Ip = $ip })
                    if ($findings.Count -ge 50) { return $findings }
                }
            }
        }
    }
    finally {
        $zip.Dispose()
    }
    return $findings
}

Push-Location -LiteralPath $Root
$tempDir = $null
try {
    Write-Host "YtUnblock: проверка и публикация $Title на GitHub"

    # ---- 1. local artifacts exist -------------------------------------------
    $missing = @()
    foreach ($file in @($Msi, $WindowsFeed, $Apk, $NotesFile)) {
        if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { $missing += $file }
    }
    if ($missing.Count -gt 0) {
        $list = ($missing | ForEach-Object { '  ' + $_ }) -join "`n"
        Stop-WithMessage "Не найдены обязательные файлы:`n$list`nСоберите MSI (build.ps1 создаёт installer\dist\update-windows.json) и APK, проверьте описание релиза, затем повторите запуск. Изменения не вносились."
    }

    $msiSize = (Get-Item -LiteralPath $Msi).Length
    $apkSize = (Get-Item -LiteralPath $Apk).Length
    Write-Host ("  MSI: {0} ({1:N1} МБ)" -f (Split-Path -Leaf $Msi), ($msiSize / 1MB))
    Write-Host ("  APK: {0} ({1:N1} МБ)" -f (Split-Path -Leaf $Apk), ($apkSize / 1MB))
    Write-Host ("  Windows-фид: {0}" -f $WindowsFeed)
    Write-Host ("  Описание релиза: {0}" -f $NotesFile)

    # ---- 2. MSI version via Windows Installer COM ---------------------------
    try {
        $msiVersion = Get-MsiProperty -MsiPath $Msi -Name 'ProductVersion'
        $msiProductCode = Get-MsiProperty -MsiPath $Msi -Name 'ProductCode'
    }
    catch {
        Stop-WithMessage ("Не удалось прочитать MSI через WindowsInstaller COM: {0}" -f $_.Exception.Message)
    }
    if ([string]::IsNullOrWhiteSpace($msiVersion)) {
        Stop-WithMessage 'В MSI не найдено свойство ProductVersion.'
    }
    if ($msiVersion -ne $windowsVersion) {
        Stop-WithMessage ("Версия MSI ({0}) не совпадает с версией Windows {1} (тег {2}). Пересоберите MSI с -Version {3}." -f $msiVersion, $windowsVersion, $Tag, $windowsVersion)
    }
    Write-Host ("  MSI ProductVersion: {0}; ProductCode: {1}" -f $msiVersion, $msiProductCode)

    # ---- 3. APK version -----------------------------------------------------
    $aapt2 = Find-AndroidBuildTool 'aapt2.exe'
    $apkanalyzer = Find-ApkAnalyzer
    $apkVersion = $null
    $apkVersionCode = $null
    if ($aapt2) {
        $result = Invoke-BatchOrExe -Tool $aapt2 -Arguments @('dump', 'badging', $Apk)
        if ($result.ExitCode -ne 0) {
            Stop-WithMessage ("aapt2 не смог прочитать APK (код {0}):`n{1}" -f $result.ExitCode, $result.Output.Trim())
        }
        $nameMatch = [regex]::Match($result.Output, "versionName='([^']*)'")
        $codeMatch = [regex]::Match($result.Output, "versionCode='([^']*)'")
        if (-not $nameMatch.Success) {
            Stop-WithMessage 'aapt2 не вернул versionName APK.'
        }
        $apkVersion = $nameMatch.Groups[1].Value
        if ($codeMatch.Success) { $apkVersionCode = $codeMatch.Groups[1].Value }
        Write-Host ("  APK versionName: {0}; versionCode: {1} (aapt2)" -f $apkVersion, $apkVersionCode)
    }
    elseif ($apkanalyzer) {
        $result = Invoke-BatchOrExe -Tool $apkanalyzer -Arguments @('manifest', 'version-name', $Apk)
        if ($result.ExitCode -ne 0 -or [string]::IsNullOrWhiteSpace($result.Output)) {
            Stop-WithMessage ("apkanalyzer не смог прочитать версию APK (код {0}):`n{1}" -f $result.ExitCode, $result.Output.Trim())
        }
        $apkVersion = $result.Output.Trim()
        Write-Host ("  APK versionName: {0} (apkanalyzer)" -f $apkVersion)
    }
    else {
        Write-Host '  ВНИМАНИЕ: aapt2/apkanalyzer не найдены (Android SDK build-tools); версия APK не сверяется с тегом.' -ForegroundColor Yellow
    }
    if ($null -ne $apkVersion -and $apkVersion -ne $version) {
        Stop-WithMessage ("Версия APK ({0}) не совпадает с тегом {1} (версия {2}). Пересоберите APK с versionName {2}." -f $apkVersion, $Tag, $version)
    }

    # ---- 4. APK signature ---------------------------------------------------
    $apksigner = Find-AndroidBuildTool 'apksigner.bat'
    if (-not $apksigner) { $apksigner = Find-AndroidBuildTool 'apksigner.exe' }
    if ($apksigner) {
        $sigResult = Invoke-BatchOrExe -Tool $apksigner -Arguments @('verify', '--verbose', $Apk)
        if ($sigResult.ExitCode -ne 0) {
            Stop-WithMessage ("APK не прошёл проверку подписи apksigner (код {0}). Подпишите release APK перед публикацией.`n{1}" -f $sigResult.ExitCode, $sigResult.Output.Trim())
        }
        $schemes = @([regex]::Matches($sigResult.Output, 'Verified using (v[0-9.]+) scheme[^:]*:\s*true') | ForEach-Object { $_.Groups[1].Value })
        $schemeText = if ($schemes.Count -gt 0) { ' (' + ($schemes -join ', ') + ')' } else { '' }
        Write-Host ("  APK подпись: OK{0} (apksigner verify)" -f $schemeText)
    }
    else {
        Write-Host '  ВНИМАНИЕ: apksigner не найден (Android SDK build-tools); подпись APK не проверяется.' -ForegroundColor Yellow
    }

    # ---- 5. private IP scan inside the APK ----------------------------------
    try {
        $privateIps = @(Get-ApkPrivateIps -ApkPath $Apk)
    }
    catch {
        Stop-WithMessage ("Не удалось просканировать APK на приватные IP: {0}" -f $_.Exception.Message)
    }
    if ($privateIps.Count -gt 0) {
        $lines = ($privateIps | Select-Object -First 10 | ForEach-Object { '  {0}: {1}' -f $_.Entry, $_.Ip }) -join "`n"
        $message = "В APK найдены приватные IP-адреса (возможно, зашит адрес локального сервера обновлений):`n$lines`nЗадайте WEB_UPDATE_URL при сборке APK (или уберите адрес по умолчанию) и пересоберите APK."
        if (-not $AllowPrivateIp) {
            Stop-WithMessage $message
        }
        Write-Host ''
        Write-Host ('  ВНИМАНИЕ (-AllowPrivateIp): ' + $message) -ForegroundColor Yellow
    }
    else {
        Write-Host '  APK: приватных IP-адресов в dex/resources/assets/res не найдено.'
    }

    # ---- 6. SHA-256 against the release notes -------------------------------
    $msiHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $Msi).Hash
    $apkHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $Apk).Hash
    $notesText = Get-Content -LiteralPath $NotesFile -Raw -Encoding UTF8

    foreach ($pair in @(
            @{ Label = 'MSI'; Hash = $msiHash; Name = (Split-Path -Leaf $Msi) },
            @{ Label = 'APK'; Hash = $apkHash; Name = (Split-Path -Leaf $Apk) })) {
        $expected = Get-NotesHash -Text $notesText -FileName $pair.Name
        if ($null -eq $expected) {
            Write-Host ("  ВНИМАНИЕ: SHA-256 {0} не указан в {1}; хеш не сверяется." -f $pair.Label, (Split-Path -Leaf $NotesFile)) -ForegroundColor Yellow
        }
        elseif ($expected -ne $pair.Hash) {
            Stop-WithMessage ("SHA-256 {0} не совпадает с {1}:`n  в заметках: {2}`n  у файла:    {3}`nОбновите хеши в {1} после сборки." -f $pair.Label, (Split-Path -Leaf $NotesFile), $expected, $pair.Hash)
        }
        else {
            Write-Host ("  SHA-256 {0}: совпадает с {1}" -f $pair.Label, (Split-Path -Leaf $NotesFile))
        }
    }

    # ---- 6b. Windows update feed (installer\dist\update-windows.json) -------
    try {
        $windowsFeedText = Get-Content -LiteralPath $WindowsFeed -Raw -Encoding UTF8
        $windowsFeedJson = $windowsFeedText | ConvertFrom-Json
    }
    catch {
        Stop-WithMessage ("Не удалось прочитать {0} как JSON: {1}`nПересоберите MSI через installer\build.ps1." -f $WindowsFeed, $_.Exception.Message)
    }
    if ($null -eq $windowsFeedJson -or $windowsFeedJson -isnot [pscustomobject]) {
        Stop-WithMessage 'update-windows.json должен содержать JSON-объект. Пересоберите MSI через installer\build.ps1.'
    }
    $winFeedVersion = [string]$windowsFeedJson.versionName
    $winFeedMsiUrl = [string]$windowsFeedJson.msiUrl
    $winFeedSha = ([string]$windowsFeedJson.sha256).Trim().ToLowerInvariant()
    $winFeedNotes = [string]$windowsFeedJson.notes
    $winFeedSizeRaw = $windowsFeedJson.size
    if ($winFeedVersion -ne $windowsVersion) {
        Stop-WithMessage ("update-windows.json: versionName '{0}' не совпадает с версией Windows {1} (тег {2}). Пересоберите MSI: installer\build.ps1 -Version {3}." -f $winFeedVersion, $windowsVersion, $Tag, $windowsVersion)
    }
    if ($winFeedMsiUrl -notmatch '^[A-Za-z0-9][A-Za-z0-9._-]*\.msi$') {
        Stop-WithMessage ("update-windows.json: msiUrl '{0}' должен быть относительным именем файла вида 'YtUnblock-Setup.msi' (без http(s)://, приватных IP, ведущего слэша и каталогов)." -f $winFeedMsiUrl)
    }
    if ($winFeedMsiUrl -ne (Split-Path -Leaf $Msi)) {
        Stop-WithMessage ("update-windows.json: msiUrl '{0}' не совпадает с именем загружаемого MSI ({1})." -f $winFeedMsiUrl, (Split-Path -Leaf $Msi))
    }
    if ($winFeedSha -notmatch '^[0-9a-f]{64}$') {
        Stop-WithMessage 'update-windows.json: sha256 должен состоять из 64 hex-символов. Пересоберите MSI через installer\build.ps1.'
    }
    if ($winFeedSha -ne $msiHash.ToLowerInvariant()) {
        Stop-WithMessage ("update-windows.json устарел: sha256 ({0}) не совпадает с MSI ({1}). Пересоберите MSI (build.ps1 создаёт update-windows.json заново)." -f $winFeedSha, $msiHash.ToLowerInvariant())
    }
    $winFeedSize = [int64]0
    if ($null -eq $winFeedSizeRaw -or -not [int64]::TryParse([string]$winFeedSizeRaw, [ref]$winFeedSize) -or $winFeedSize -ne [int64]$msiSize) {
        Stop-WithMessage ("update-windows.json устарел: size ({0}) не совпадает с MSI ({1} байт). Пересоберите MSI (build.ps1 создаёт update-windows.json заново)." -f $winFeedSizeRaw, $msiSize)
    }
    if ([string]::IsNullOrWhiteSpace($winFeedNotes)) {
        Write-Host '  ВНИМАНИЕ: notes в update-windows.json пустые.' -ForegroundColor Yellow
    }
    Write-Host ("  update-windows.json: версия {0}, msiUrl {1} (относительный), SHA-256 и размер совпадают с MSI" -f $winFeedVersion, $winFeedMsiUrl)

    # ---- 6c. Android update feed for GitHub Releases (update.json) -----------
    $tempDir = Join-Path $env:TEMP ('ytunblock-release-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force -Path $tempDir | Out-Null

    $resolvedVersionCode = $null
    $parsedCode = [int64]0
    if (-not [string]::IsNullOrWhiteSpace($apkVersionCode) -and $apkVersionCode -match '^\d+$' -and
        [int64]::TryParse($apkVersionCode, [ref]$parsedCode) -and $parsedCode -gt 0) {
        $resolvedVersionCode = [int]$parsedCode
    }
    if ($null -eq $resolvedVersionCode) {
        $mappedCode = Get-JsonMapValue -Path $VersionCodesFile -Key $version
        if ($null -ne $mappedCode -and ([string]$mappedCode) -match '^\d+$') {
            $parsedCode = [int64]0
            if ([int64]::TryParse([string]$mappedCode, [ref]$parsedCode) -and $parsedCode -gt 0) {
                $resolvedVersionCode = [int]$parsedCode
            }
        }
    }
    if ($null -eq $resolvedVersionCode) {
        Stop-WithMessage ("Не удалось определить versionCode APK для версии {0}: aapt2 недоступен, а в android\server\version-codes.json нет записи. Добавьте версию в version-codes.json." -f $version)
    }
    $androidNotes = [string](Get-JsonMapValue -Path $AndroidNotesFile -Key $version)
    if ([string]::IsNullOrWhiteSpace($androidNotes)) {
        $androidNotes = 'Обновление YtUnblock для Android.'
    }
    $apkFileName = Split-Path -Leaf $Apk
    $androidUpdateFeed = Join-Path $tempDir 'update.json'
    $androidUpdate = [ordered]@{
        versionName = $version
        versionCode = [int]$resolvedVersionCode
        apkUrl = $apkFileName
        sha256 = $apkHash.ToLowerInvariant()
        size = [int64]$apkSize
        notes = $androidNotes
    }
    $androidUpdateJson = ($androidUpdate | ConvertTo-Json -Depth 4)
    [System.IO.File]::WriteAllText($androidUpdateFeed, $androidUpdateJson + "`n", (New-Object System.Text.UTF8Encoding($false)))
    try {
        $androidRoundTrip = Get-Content -LiteralPath $androidUpdateFeed -Raw -Encoding UTF8 | ConvertFrom-Json
    }
    catch {
        Stop-WithMessage ("Сгенерированный update.json (Android) не читается как JSON: {0}" -f $_.Exception.Message)
    }
    if ([string]$androidRoundTrip.versionName -ne $version -or
        [int]$androidRoundTrip.versionCode -ne [int]$resolvedVersionCode -or
        [string]$androidRoundTrip.apkUrl -ne $apkFileName -or
        ([string]$androidRoundTrip.sha256).ToLowerInvariant() -ne $apkHash.ToLowerInvariant() -or
        [int64]$androidRoundTrip.size -ne [int64]$apkSize) {
        Stop-WithMessage 'Сгенерированный update.json (Android) не прошёл проверку полей.'
    }
    Write-Host ("  update.json (Android): versionName {0}, versionCode {1}, apkUrl {2} (относительный), SHA-256 и размер совпадают с APK" -f $version, $resolvedVersionCode, $apkFileName)

    # ---- 7. SHA256SUMS.txt (temporary, not committed) ------------------------
    $windowsFeedHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $WindowsFeed).Hash
    $androidFeedHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $androidUpdateFeed).Hash
    $sumsFile = Join-Path $tempDir 'SHA256SUMS.txt'
    $sumsLines = @(
        ("{0}  {1}" -f $msiHash, (Split-Path -Leaf $Msi)),
        ("{0}  {1}" -f $apkHash, (Split-Path -Leaf $Apk)),
        ("{0}  {1}" -f $windowsFeedHash, 'update-windows.json'),
        ("{0}  {1}" -f $androidFeedHash, 'update.json')
    )
    [System.IO.File]::WriteAllText($sumsFile, (($sumsLines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding($false)))
    Write-Host '  SHA256SUMS.txt:'
    foreach ($line in $sumsLines) { Write-Host "    $line" }

    if ($CheckOnly) {
        Write-Host ''
        Write-Host 'Локальные проверки пройдены (-CheckOnly): git/gh не вызывались, ничего не отправлено.' -ForegroundColor Green
        exit 0
    }

    # ---- 8. git / gh / auth --------------------------------------------------
    if (-not (Test-Path -LiteralPath (Join-Path $Root '.git'))) {
        Stop-WithMessage "Папка $Root не является git-репозиторием. Запустите git init и закоммитьте исходники."
    }
    if (-not (Get-Command git -ErrorAction SilentlyContinue)) {
        Stop-WithMessage 'git не найден в PATH. Установите Git и повторите запуск.'
    }
    if (-not (Get-Command gh -ErrorAction SilentlyContinue)) {
        Stop-WithMessage "GitHub CLI (gh) не найден в PATH.`nУстановите его: https://cli.github.com/ , затем выполните: gh auth login" 2
    }

    $script:LastGhExit = 1
    $null = Invoke-Gh -Arguments @('auth', 'status')
    if ($script:LastGhExit -ne 0) {
        Write-Host ''
        Write-Host 'GitHub CLI (gh) не авторизован — ничего не отправлено и не изменено.' -ForegroundColor Yellow
        Write-Host 'Выполните в терминале:'
        Write-Host ''
        Write-Host '    gh auth login' -ForegroundColor Cyan
        Write-Host ''
        Write-Host 'и затем запустите скрипт снова:'
        Write-Host ''
        Write-Host '    powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\publish-github.ps1' -ForegroundColor Cyan
        Write-Host ''
        exit 2
    }

    # ---- 9. local git state --------------------------------------------------
    $branch = ((& git rev-parse --abbrev-ref HEAD 2>$null) | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or $branch -ne 'main') {
        Stop-WithMessage "Текущая ветка '$branch', а публикуется ветка 'main'. Переключитесь: git checkout main"
    }

    $dirty = @(& git status --porcelain 2>$null)
    if ($LASTEXITCODE -ne 0) {
        Stop-WithMessage 'Не удалось прочитать состояние git (git status).'
    }
    if ($dirty.Count -gt 0) {
        Stop-WithMessage "В рабочей копии есть незакоммиченные изменения ($($dirty.Count) шт.). Закоммитьте или уберите их и повторите запуск."
    }

    # ---- 10. repository / remote --------------------------------------------
    $remotes = @(& git remote 2>$null)
    $hasOrigin = $remotes -contains 'origin'

    if (-not $hasOrigin) {
        Write-Host ''
        Write-Host "Создаю репозиторий GitHub '$RepoName' ($Visibility) и отправляю ветку main ..."
        $null = Invoke-Gh -Arguments @('repo', 'create', $RepoName, "--$Visibility", '--source', '.', '--remote', 'origin', '--push')
        if ($script:LastGhExit -ne 0) {
            Stop-WithMessage "gh repo create завершился с ошибкой (код $($script:LastGhExit)). Репозиторий не создан или не отправлен."
        }
    }
    else {
        Write-Host ''
        Write-Host 'Отправляю ветку main в origin ...'
        & git push -u origin main
        if ($LASTEXITCODE -ne 0) {
            Stop-WithMessage "git push завершился с ошибкой (код $LASTEXITCODE)."
        }
    }

    $repo = (Invoke-Gh -Arguments @('repo', 'view', '--json', 'nameWithOwner', '-q', '.nameWithOwner') | Out-String).Trim()
    if ($script:LastGhExit -ne 0 -or [string]::IsNullOrWhiteSpace($repo)) {
        Stop-WithMessage 'Не удалось определить репозиторий GitHub (gh repo view). Проверьте remote origin.'
    }
    Write-Host "  Репозиторий: $repo"

    # ---- 11. draft release -> upload -> publish -----------------------------
    $null = Invoke-Gh -Arguments @('release', 'view', $Tag, '--repo', $repo)
    $releaseExists = ($script:LastGhExit -eq 0)

    if ($releaseExists) {
        $draftText = (Invoke-Gh -Arguments @('release', 'view', $Tag, '--repo', $repo, '--json', 'isDraft', '-q', '.isDraft') | Out-String).Trim()
        if ($script:LastGhExit -ne 0) {
            Stop-WithMessage "Не удалось прочитать состояние релиза $Tag (код $($script:LastGhExit))."
        }
        if ($draftText -ne 'true') {
            Stop-WithMessage "Релиз $Tag уже опубликован. Скрипт не изменяет опубликованные релизы: используйте новый тег версии или удалите релиз вручную."
        }
        Write-Host ''
        Write-Host "Черновик релиза $Tag уже существует: обновляю описание и перезагружаю ассеты ..."
        $null = Invoke-Gh -Arguments @('release', 'edit', $Tag, '--repo', $repo, '--title', $Title, '--notes-file', $NotesFile)
        if ($script:LastGhExit -ne 0) {
            Stop-WithMessage "gh release edit завершился с ошибкой (код $($script:LastGhExit))."
        }
    }
    else {
        Write-Host ''
        Write-Host "Создаю черновик релиза $Tag ..."
        $null = Invoke-Gh -Arguments @('release', 'create', $Tag, '--repo', $repo, '--draft', '--title', $Title, '--notes-file', $NotesFile)
        if ($script:LastGhExit -ne 0) {
            Stop-WithMessage "gh release create --draft завершился с ошибкой (код $($script:LastGhExit))."
        }
    }

    Write-Host "Загружаю ассеты в черновик (MSI около $([math]::Round($msiSize / 1MB)) МБ, это может занять время) ..."
    Write-Host '  Ассеты: YtUnblock-Setup.msi, APK, update-windows.json, update.json, SHA256SUMS.txt'
    $null = Invoke-Gh -Arguments @('release', 'upload', $Tag, '--repo', $repo, '--clobber', $Msi, $Apk, $WindowsFeed, $androidUpdateFeed, $sumsFile)
    if ($script:LastGhExit -ne 0) {
        Stop-WithMessage "gh release upload завершился с ошибкой (код $($script:LastGhExit)). Релиз остался черновиком; ассеты можно догрузить вручную."
    }

    Write-Host 'Публикую черновик релиза (draft -> published) ...'
    $null = Invoke-Gh -Arguments @('release', 'edit', $Tag, '--repo', $repo, '--draft=false')
    if ($script:LastGhExit -ne 0) {
        Stop-WithMessage ("gh release edit --draft=false завершился с ошибкой (код {0}). Ассеты загружены в черновик {1}; опубликуйте вручную: gh release edit {1} --draft=false" -f $script:LastGhExit, $Tag)
    }

    $url = (Invoke-Gh -Arguments @('release', 'view', $Tag, '--repo', $repo, '--json', 'url', '-q', '.url') | Out-String).Trim()
    Write-Host ''
    Write-Host "Готово. Релиз $Title опубликован:" -ForegroundColor Green
    Write-Host "  $url"
}
finally {
    if ($tempDir -and (Test-Path -LiteralPath $tempDir)) {
        Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
    }
    Pop-Location
}
