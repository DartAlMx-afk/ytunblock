using Microsoft.Web.WebView2.Core;

namespace YtUnblock.App.Services;

/// <summary>
/// Imports YouTube/Google cookies from a locally installed browser into WebView2.
/// Supports Chromium-family browsers (Chrome, Edge, Brave, Opera, Yandex, Vivaldi,
/// Chromium) and Firefox, or "auto" which scans all of them and picks the browser
/// with the most usable cookies. Reading/decryption runs on a worker thread; the
/// CookieManager calls stay on the caller's (UI) thread. Cookie values are never logged.
/// </summary>
public static class BrowserCookieImporter
{
    public const string AutoId = "auto";
    private const string AbeHint =
        "Chrome/Edge шифруют cookies через App-Bound Encryption (v20) — импорт из этого браузера может быть недоступен; " +
        "попробуйте Firefox или другой браузер.";

    private static readonly BrowserDescriptor AutoBrowser = new(BrowserKind.Auto, AutoId, "Авто");

    private sealed class ReadStats
    {
        public int Total;
        public int Skipped;
    }

    public static IReadOnlyList<BrowserDescriptor> SupportedBrowsers { get; } =
    [
        new BrowserDescriptor(BrowserKind.Chrome, "chrome", "Chrome"),
        new BrowserDescriptor(BrowserKind.Edge, "edge", "Edge"),
        new BrowserDescriptor(BrowserKind.Firefox, "firefox", "Firefox"),
        new BrowserDescriptor(BrowserKind.Brave, "brave", "Brave"),
        new BrowserDescriptor(BrowserKind.Opera, "opera", "Opera"),
        new BrowserDescriptor(BrowserKind.Yandex, "yandex", "Яндекс Браузер"),
        new BrowserDescriptor(BrowserKind.Vivaldi, "vivaldi", "Vivaldi"),
        new BrowserDescriptor(BrowserKind.Chromium, "chromium", "Chromium")
    ];

    /// <summary>Finds a supported browser by its id (null for "auto" or an unknown id).</summary>
    public static BrowserDescriptor? FindBrowser(string? browserId)
    {
        var id = (browserId ?? "").Trim().ToLowerInvariant();
        return id switch
        {
            "chrome" or "google chrome" or "googlechrome" => SupportedBrowsers[0],
            "edge" or "msedge" or "microsoft edge" => SupportedBrowsers[1],
            "firefox" or "mozilla firefox" or "mozilla" => SupportedBrowsers[2],
            "brave" or "brave-browser" or "brave browser" => SupportedBrowsers[3],
            "opera" or "opera gx" or "operagx" => SupportedBrowsers[4],
            "yandex" or "yandexbrowser" or "yandex browser" or "яндекс" or "яндекс браузер" => SupportedBrowsers[5],
            "vivaldi" => SupportedBrowsers[6],
            "chromium" => SupportedBrowsers[7],
            _ => null
        };
    }

    /// <summary>Resolves the requested id; unknown/empty ids fall back to Auto.</summary>
    public static BrowserDescriptor Resolve(string? browserId)
    {
        return FindBrowser(browserId) ?? AutoBrowser;
    }

    /// <summary>Browsers that have at least one profile with a cookie database.</summary>
    public static IReadOnlyList<BrowserDescriptor> DetectInstalledBrowsers()
    {
        var result = new List<BrowserDescriptor>();
        foreach (var browser in SupportedBrowsers)
        {
            try
            {
                var hasProfiles = browser.IsFirefox
                    ? FirefoxCookieReader.FindProfiles().Count > 0
                    : ChromiumCookieReader.FindProfiles(browser.Kind).Count > 0;
                if (hasProfiles)
                {
                    result.Add(browser);
                }
            }
            catch
            {
                // An unreadable browser folder is simply not reported.
            }
        }

        return result;
    }

    /// <summary>
    /// Scans one browser (or all browsers for "auto") without touching WebView2.
    /// Runs on a worker thread and returns all candidates; no values are logged.
    /// </summary>
    public static async Task<BrowserScanResult> ScanAsync(
        string? browserId,
        AppLogger log,
        CancellationToken ct = default)
    {
        var requested = Resolve(browserId);
        log.Info($"Browser cookies: scan started ({requested.Id})");
        return await Task.Run(() => ScanCore(requested, log, ct), ct).ConfigureAwait(false);
    }

    private static BrowserScanResult ScanCore(BrowserDescriptor requested, AppLogger log, CancellationToken ct)
    {
        var browsers = requested.IsAuto ? SupportedBrowsers : [requested];
        var candidates = new List<BrowserCookieCandidate>(browsers.Count);

        foreach (var browser in browsers)
        {
            ct.ThrowIfCancellationRequested();
            BrowserCookieCandidate candidate;
            try
            {
                candidate = browser.IsFirefox
                    ? ScanFirefox(browser, log, ct)
                    : ScanChromium(browser, log, ct);
            }
            catch (OperationCanceledException)
            {
                throw;
            }
            catch (Exception ex)
            {
                log.Warn($"Browser cookies ({browser.Id}): scan failed ({ex.GetType().Name})");
                candidate = EmptyCandidate(browser);
            }

            candidates.Add(candidate);
            log.Info(
                $"Browser cookies ({browser.Id}): profiles={candidate.Profiles.Count}, usable={candidate.Cookies.Count}, " +
                $"skipped={candidate.Skipped}, undecrypted={candidate.Undecrypted}, appBound={candidate.AppBoundBlocked}");
        }

        BrowserCookieCandidate? selected;
        if (requested.IsAuto)
        {
            selected = candidates
                .Where(c => c.Cookies.Count > 0)
                .OrderByDescending(c => c.Cookies.Count)
                .ThenByDescending(c => c.Cookies.Count > 0 ? c.Cookies.Max(x => x.FreshnessUnix) : 0)
                .FirstOrDefault();
        }
        else
        {
            var single = candidates[0];
            selected = single.Cookies.Count > 0 ? single : null;
        }

        return new BrowserScanResult(requested, selected, candidates);
    }

    private static BrowserCookieCandidate EmptyCandidate(BrowserDescriptor browser)
    {
        return new BrowserCookieCandidate(browser, Array.Empty<ImportedCookie>(), 0, 0, 0, 0, Array.Empty<string>());
    }

    private static BrowserCookieCandidate ScanChromium(BrowserDescriptor browser, AppLogger log, CancellationToken ct)
    {
        var profiles = ChromiumCookieReader.FindProfiles(browser.Kind);
        if (profiles.Count == 0)
        {
            return EmptyCandidate(browser);
        }

        var read = ChromiumCookieReader.ReadProfiles(profiles, log, ct);
        return new BrowserCookieCandidate(
            browser,
            read.Cookies,
            read.Total,
            read.Skipped,
            read.Undecrypted,
            read.AppBoundBlocked,
            read.Profiles);
    }

    private static BrowserCookieCandidate ScanFirefox(BrowserDescriptor browser, AppLogger log, CancellationToken ct)
    {
        var profiles = FirefoxCookieReader.FindProfiles();
        if (profiles.Count == 0)
        {
            return EmptyCandidate(browser);
        }

        var stats = new ReadStats();
        var best = new Dictionary<string, ImportedCookie>(StringComparer.Ordinal);
        var profileNames = new List<string>();
        var nowUtc = DateTime.UtcNow;

        foreach (var profile in profiles)
        {
            ct.ThrowIfCancellationRequested();
            profileNames.Add(profile.Name);

            var tempDirectory = Path.Combine(Path.GetTempPath(), "YtUnblock", $"browser-{Guid.NewGuid():N}");
            var copyPath = Path.Combine(tempDirectory, "cookies.sqlite");
            try
            {
                Directory.CreateDirectory(tempDirectory);
                CopyDatabase(profile.CookiesPath, copyPath);
                var cookies = FirefoxCookieReader.Read(copyPath, log);

                foreach (var cookie in cookies)
                {
                    ct.ThrowIfCancellationRequested();
                    stats.Total++;

                    var host = cookie.Host.Trim();
                    var path = string.IsNullOrWhiteSpace(cookie.Path) ? "/" : cookie.Path;
                    if (host.Length == 0 || string.IsNullOrWhiteSpace(cookie.Name) || cookie.Value.Length == 0)
                    {
                        stats.Skipped++;
                        continue;
                    }

                    DateTime expires;
                    long expiresUnix;
                    if (cookie.ExpiryUnix > 0 && cookie.ExpiryUnix <= 253402300799L)
                    {
                        expires = DateTimeOffset.FromUnixTimeSeconds(cookie.ExpiryUnix).UtcDateTime;
                        expiresUnix = cookie.ExpiryUnix;
                    }
                    else if (cookie.ExpiryUnix > 253402300799L)
                    {
                        expires = nowUtc.AddDays(30);
                        expiresUnix = new DateTimeOffset(expires).ToUnixTimeSeconds();
                    }
                    else
                    {
                        expires = nowUtc.AddDays(30);
                        expiresUnix = new DateTimeOffset(expires).ToUnixTimeSeconds();
                    }

                    var freshness = cookie.LastAccessUnix > 0 ? cookie.LastAccessUnix : expiresUnix;
                    var item = new ImportedCookie(
                        host,
                        cookie.Name,
                        cookie.Value,
                        path,
                        expires,
                        cookie.IsSecure,
                        cookie.IsHttpOnly,
                        freshness);

                    var key = $"{host.ToLowerInvariant()}\n{cookie.Name}\n{path}";
                    if (best.TryGetValue(key, out var existing))
                    {
                        stats.Skipped++;
                        if (IsFresher(item, existing))
                        {
                            best[key] = item;
                        }
                    }
                    else
                    {
                        best[key] = item;
                    }
                }
            }
            catch (OperationCanceledException)
            {
                throw;
            }
            catch (Exception ex)
            {
                log.Warn($"Firefox cookies ({profile.Name}): profile skipped ({ex.GetType().Name})");
            }
            finally
            {
                DeleteTempDirectory(tempDirectory);
            }
        }

        var cookiesList = best.Values
            .OrderBy(c => c.Host, StringComparer.OrdinalIgnoreCase)
            .ThenBy(c => c.Name, StringComparer.Ordinal)
            .ThenBy(c => c.Path, StringComparer.Ordinal)
            .ToList();

        return new BrowserCookieCandidate(browser, cookiesList, stats.Total, stats.Skipped, 0, 0, profileNames);
    }

    private static bool IsFresher(ImportedCookie candidate, ImportedCookie existing)
    {
        if (candidate.FreshnessUnix != existing.FreshnessUnix)
        {
            return candidate.FreshnessUnix > existing.FreshnessUnix;
        }

        return candidate.ExpiresUtc > existing.ExpiresUtc;
    }

    /// <summary>
    /// Imports cookies into WebView2. Must be called on the UI thread (CookieManager
    /// is thread-affine): file reads/decryption happen inside Task.Run, then execution
    /// resumes on the captured UI context for the cookie writes.
    /// </summary>
    public static async Task<BrowserImportResult> ImportAsync(
        CoreWebView2 core,
        string? browserId,
        AppLogger log,
        CancellationToken ct = default)
    {
        var requested = Resolve(browserId);
        BrowserScanResult scan;
        try
        {
            scan = await ScanAsync(requested.Id, log, ct);
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            log.Error("Browser cookie import: scan failed", ex);
            return new BrowserImportResult(
                false,
                requested.Id,
                requested.DisplayName,
                0,
                0,
                0,
                0,
                "",
                "Не удалось прочитать cookies браузера. Подробности в журнале.");
        }

        var selected = scan.Selected;
        if (selected is null || selected.Cookies.Count == 0)
        {
            var total = scan.Candidates.Sum(c => c.Total);
            var failureMessage = BuildFailureMessage(requested, scan.Candidates);
            log.Info($"Browser cookie import: no cookies imported ({requested.Id})");
            return new BrowserImportResult(
                false,
                requested.Id,
                requested.DisplayName,
                total,
                0,
                scan.Candidates.Sum(c => c.Skipped),
                scan.Candidates.Sum(c => c.Undecrypted),
                "",
                failureMessage);
        }

        var manager = core.CookieManager;
        var imported = 0;
        var rejected = 0;

        foreach (var cookie in selected.Cookies)
        {
            ct.ThrowIfCancellationRequested();
            try
            {
                var webViewCookie = manager.CreateCookie(cookie.Name, cookie.Value, cookie.Host, cookie.Path);
                webViewCookie.IsSecure = cookie.IsSecure;
                webViewCookie.IsHttpOnly = cookie.IsHttpOnly;
                webViewCookie.Expires = cookie.ExpiresUtc;
                manager.AddOrUpdateCookie(webViewCookie);
                imported++;
            }
            catch (Exception ex)
            {
                rejected++;
                log.Warn($"Browser cookie import: cookie store rejected an entry ({ex.GetType().Name})");
            }
        }

        var profileLabel = FormatProfiles(selected.Profiles);
        log.Info(
            $"Browser cookie import: {selected.Browser.Id}, imported={imported}, rejected={rejected}, " +
            $"undecrypted={selected.Undecrypted}, skipped={selected.Skipped}, profiles={selected.Profiles.Count}");

        if (imported == 0)
        {
            return new BrowserImportResult(
                false,
                selected.Browser.Id,
                selected.Browser.DisplayName,
                selected.Total,
                0,
                selected.Skipped + rejected,
                selected.Undecrypted,
                profileLabel,
                $"Не удалось сохранить cookies {selected.Browser.DisplayName} в браузере приложения. Подробности в журнале.");
        }

        var message = $"Cookies импортированы ({imported}).";
        if (selected.Undecrypted > 0)
        {
            message += $" Не расшифровано: {selected.Undecrypted}.";
        }

        return new BrowserImportResult(
            true,
            selected.Browser.Id,
            selected.Browser.DisplayName,
            selected.Total,
            imported,
            selected.Skipped + rejected,
            selected.Undecrypted,
            profileLabel,
            message);
    }

    private static string FormatProfiles(IReadOnlyList<string> profiles)
    {
        if (profiles.Count == 0)
        {
            return "";
        }

        var joined = string.Join(", ", profiles.Take(4));
        return profiles.Count > 4 ? $"{joined} +{profiles.Count - 4}" : joined;
    }

    private static string BuildFailureMessage(
        BrowserDescriptor requested,
        IReadOnlyList<BrowserCookieCandidate> candidates)
    {
        if (requested.IsAuto)
        {
            var installed = candidates.Where(c => c.Installed).ToList();
            if (installed.Count == 0)
            {
                return "Браузеры с профилями не найдены. Установите и войдите в YouTube в Chrome, Edge или Firefox, затем повторите.";
            }

            if (installed.All(c => c.Cookies.Count == 0))
            {
                if (installed.Any(c => c.AppBoundBlocked > 0))
                {
                    return "Вход не найден ни в одном браузере. Войдите в YouTube в браузере и повторите. " + AbeHint;
                }

                return "Вход не найден ни в одном браузере. Войдите в YouTube в браузере и повторите.";
            }

            return "Вход не найден ни в одном браузере. Войдите в YouTube в браузере и повторите.";
        }

        var candidate = candidates[0];
        var name = requested.DisplayName;
        if (!candidate.Installed)
        {
            return $"{name} не найден или в нём ещё не было входа. Войдите в YouTube в {name} и повторите.";
        }

        if (candidate.Total == 0)
        {
            return $"В {name} нет cookies YouTube и Google. Войдите в YouTube в {name} и повторите.";
        }

        if (candidate.AppBoundBlocked > 0)
        {
            return
                $"{name}: cookies зашифрованы через App-Bound Encryption (v20) — импорт из этого браузера может быть недоступен; " +
                "попробуйте Firefox или другой браузер.";
        }

        if (candidate.Undecrypted > 0)
        {
            return $"Не удалось расшифровать cookies {name} (не расшифровано: {candidate.Undecrypted}). Попробуйте Firefox или другой браузер.";
        }

        return $"В {name} не найдено действующих cookies YouTube/Google. Войдите в YouTube заново и повторите.";
    }

    private static void CopyDatabase(string source, string destination)
    {
        using (var input = new FileStream(
                   source,
                   FileMode.Open,
                   FileAccess.Read,
                   FileShare.ReadWrite | FileShare.Delete))
        using (var output = File.Create(destination))
        {
            input.CopyTo(output);
        }

        foreach (var suffix in new[] { "-wal", "-shm" })
        {
            var sidecar = source + suffix;
            if (!File.Exists(sidecar))
            {
                continue;
            }

            try
            {
                using var input = new FileStream(
                    sidecar,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.ReadWrite | FileShare.Delete);
                using var output = File.Create(destination + suffix);
                input.CopyTo(output);
            }
            catch
            {
                // A missing WAL only means slightly older cookies; never a blocker.
            }
        }
    }

    private static void DeleteTempDirectory(string directory)
    {
        for (var attempt = 0; attempt < 3; attempt++)
        {
            try
            {
                if (Directory.Exists(directory))
                {
                    Directory.Delete(directory, recursive: true);
                }

                return;
            }
            catch
            {
                if (attempt < 2)
                {
                    Thread.Sleep(80);
                }
            }
        }
    }
}
