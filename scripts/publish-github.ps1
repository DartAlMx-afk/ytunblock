<#
.SYNOPSIS
    Publishes the YtUnblock source tree and the 1.2.1 release to GitHub.

.DESCRIPTION
    Run after `gh auth login`. The script:
      1. verifies that git, gh and the GitHub login are available
         (if gh is not logged in it prints "gh auth login" and exits
         without changing anything);
      2. checks that the release assets exist:
           installer\dist\YtUnblock-Setup.msi
           android\dist\YtUnblock-android-<version>-web.apk
         (both are ignored by git, see .gitignore);
      3. creates the GitHub repository from the local `main` branch if the
         `origin` remote is not configured yet, otherwise pushes `main`;
      4. creates (or updates) the GitHub Release for -Tag, uploads the MSI,
         the APK and SHA256SUMS.txt, and prints the release URL.

    The assets are large, so the upload can take a while.

.PARAMETER RepoName
    Repository name for `gh repo create` (default: ytunblock).

.PARAMETER Visibility
    Repository visibility for `gh repo create`: public, private or internal.

.PARAMETER Tag
    Release tag (default: v1.2.1). Also used to find the APK and notes files.

.PARAMETER NotesFile
    Release notes file. By default docs\RELEASE_<version>.md is used.

.EXAMPLE
    gh auth login
    powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\publish-github.ps1
#>
[CmdletBinding()]
param(
    [string]$RepoName = 'ytunblock',
    [ValidateSet('public', 'private', 'internal')]
    [string]$Visibility = 'public',
    [string]$Tag = 'v1.2.1',
    [string]$NotesFile = ''
)

$ErrorActionPreference = 'Stop'

try { [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false) } catch { }
$OutputEncoding = [System.Text.UTF8Encoding]::new($false)

$Root = Split-Path -Parent $PSScriptRoot
$version = $Tag -replace '^v', ''

if ([string]::IsNullOrWhiteSpace($NotesFile)) {
    $NotesFile = Join-Path $Root "docs\RELEASE_$version.md"
} elseif (-not [System.IO.Path]::IsPathRooted($NotesFile)) {
    $NotesFile = Join-Path $Root $NotesFile
}

$Msi = Join-Path $Root 'installer\dist\YtUnblock-Setup.msi'
$Apk = Join-Path $Root "android\dist\YtUnblock-android-$version-web.apk"
$Title = "YtUnblock $version"

function Stop-WithMessage([string]$Message) {
    Write-Host ''
    Write-Host $Message -ForegroundColor Yellow
    exit 1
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

if (-not (Test-Path -LiteralPath (Join-Path $Root '.git'))) {
    Stop-WithMessage "Папка $Root не является git-репозиторием. Запустите git init и закоммитьте исходники."
}

Push-Location -LiteralPath $Root
$tempDir = $null
try {
    Write-Host "YtUnblock: публикация $Title на GitHub"

    # ---- 1. git / gh / auth --------------------------------------------------
    if (-not (Get-Command git -ErrorAction SilentlyContinue)) {
        Stop-WithMessage 'git не найден в PATH. Установите Git и повторите запуск.'
    }
    if (-not (Get-Command gh -ErrorAction SilentlyContinue)) {
        Stop-WithMessage "GitHub CLI (gh) не найден в PATH.`nУстановите его: https://cli.github.com/ , затем выполните: gh auth login"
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
        exit 0
    }

    # ---- 2. local state & assets --------------------------------------------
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

    $missing = @()
    foreach ($file in @($Msi, $Apk, $NotesFile)) {
        if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { $missing += $file }
    }
    if ($missing.Count -gt 0) {
        $list = ($missing | ForEach-Object { '  ' + $_ }) -join "`n"
        Stop-WithMessage "Не найдены обязательные файлы:`n$list`nСоберите MSI/APK и проверьте описание релиза, затем повторите запуск. Изменения не вносились."
    }

    $msiSize = (Get-Item -LiteralPath $Msi).Length
    $apkSize = (Get-Item -LiteralPath $Apk).Length
    Write-Host ("  MSI: {0} ({1:N1} МБ)" -f (Split-Path -Leaf $Msi), ($msiSize / 1MB))
    Write-Host ("  APK: {0} ({1:N1} МБ)" -f (Split-Path -Leaf $Apk), ($apkSize / 1MB))
    Write-Host ("  Описание релиза: {0}" -f $NotesFile)

    # ---- 3. SHA256SUMS.txt (temporary, not committed) ------------------------
    $tempDir = Join-Path $env:TEMP ('ytunblock-release-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Force -Path $tempDir | Out-Null
    $sumsFile = Join-Path $tempDir 'SHA256SUMS.txt'
    $sumsLines = @(
        ("{0}  {1}" -f (Get-FileHash -Algorithm SHA256 -LiteralPath $Msi).Hash, (Split-Path -Leaf $Msi)),
        ("{0}  {1}" -f (Get-FileHash -Algorithm SHA256 -LiteralPath $Apk).Hash, (Split-Path -Leaf $Apk))
    )
    [System.IO.File]::WriteAllText($sumsFile, (($sumsLines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding($false)))
    Write-Host '  SHA256SUMS.txt:'
    foreach ($line in $sumsLines) { Write-Host "    $line" }

    # ---- 4. repository / remote ---------------------------------------------
    $remotes = @(& git remote 2>$null)
    $hasOrigin = $remotes -contains 'origin'

    if (-not $hasOrigin) {
        Write-Host ''
        Write-Host "Создаю репозиторий GitHub '$RepoName' ($Visibility) и отправляю ветку main ..."
        $null = Invoke-Gh -Arguments @('repo', 'create', $RepoName, "--$Visibility", '--source', '.', '--remote', 'origin', '--push')
        if ($script:LastGhExit -ne 0) {
            Stop-WithMessage "gh repo create завершился с ошибкой (код $($script:LastGhExit)). Репозиторий не создан или не отправлен."
        }
    } else {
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

    # ---- 5. release ----------------------------------------------------------
    $null = Invoke-Gh -Arguments @('release', 'view', $Tag, '--repo', $repo)
    $releaseExists = ($script:LastGhExit -eq 0)

    if (-not $releaseExists) {
        Write-Host ''
        Write-Host "Создаю релиз $Tag и загружаю ассеты (MSI около 456 МБ, это может занять время) ..."
        $null = Invoke-Gh -Arguments @('release', 'create', $Tag, '--repo', $repo, '--title', $Title, '--notes-file', $NotesFile, $Msi, $Apk, $sumsFile)
        if ($script:LastGhExit -ne 0) {
            Stop-WithMessage "gh release create завершился с ошибкой (код $($script:LastGhExit))."
        }
    } else {
        Write-Host ''
        Write-Host "Релиз $Tag уже существует: обновляю описание и перезагружаю ассеты ..."
        $null = Invoke-Gh -Arguments @('release', 'edit', $Tag, '--repo', $repo, '--title', $Title, '--notes-file', $NotesFile)
        if ($script:LastGhExit -ne 0) {
            Stop-WithMessage "gh release edit завершился с ошибкой (код $($script:LastGhExit))."
        }
        $null = Invoke-Gh -Arguments @('release', 'upload', $Tag, '--repo', $repo, '--clobber', $Msi, $Apk, $sumsFile)
        if ($script:LastGhExit -ne 0) {
            Stop-WithMessage "gh release upload завершился с ошибкой (код $($script:LastGhExit))."
        }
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
