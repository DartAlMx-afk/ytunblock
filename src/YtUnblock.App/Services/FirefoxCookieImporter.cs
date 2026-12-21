using Microsoft.Web.WebView2.Core;

namespace YtUnblock.App.Services;

public sealed record FirefoxImportResult(
    bool Ok,
    int Total,
    int Imported,
    string ProfileName,
    string Message);

/// <summary>
/// Imports Google/YouTube cookies from the newest Firefox profile into WebView2.
/// Call it before navigating to youtube.com: AddOrUpdateCookie only affects
/// requests made after the cookie is stored.
/// </summary>
public static class FirefoxCookieImporter
{
    public static async Task<FirefoxImportResult> ImportAsync(
        CoreWebView2 core,
        AppLogger log,
        CancellationToken ct = default)
    {
        var profiles = FirefoxCookieReader.FindProfiles();
        if (profiles.Count == 0)
        {
            log.Info("Firefox import: no profile with cookies.sqlite found");
            return new FirefoxImportResult(
                false,
                0,
                0,
                "",
                "Firefox не найден или в нём ещё не было входа. Войдите в Firefox и повторите.");
        }

        var profile = profiles[0];
        log.Info(
            $"Firefox import: profile {profile.Name}, database {profile.LastWrite:yyyy-MM-dd HH:mm} UTC");

        var tempRoot = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "YtUnblock",
            "tmp");
        var tempDirectory = Path.Combine(tempRoot, $"firefox-{Guid.NewGuid():N}");
        var copyPath = Path.Combine(tempDirectory, "cookies.sqlite");
        try
        {
            Directory.CreateDirectory(tempDirectory);
            CopyDatabase(profile.CookiesPath, copyPath);

            var cookies = FirefoxCookieReader.Read(copyPath, log);
            if (cookies.Count == 0)
            {
                log.Info("Firefox import: no YouTube/Google cookies in the database");
                return new FirefoxImportResult(
                    false,
                    0,
                    0,
                    profile.Name,
                    "В Firefox нет cookies YouTube и Google. Войдите в Firefox и повторите.");
            }

            var manager = core.CookieManager;
            var imported = 0;
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            foreach (var cookie in cookies)
            {
                ct.ThrowIfCancellationRequested();

                // Firefox can keep duplicates across container tabs; last one wins.
                if (!seen.Add($"{cookie.Host}|{cookie.Name}|{cookie.Path}"))
                {
                    continue;
                }

                var value = manager.CreateCookie(cookie.Name, cookie.Value, cookie.Host, cookie.Path);
                value.IsSecure = cookie.IsSecure;
                value.IsHttpOnly = cookie.IsHttpOnly;
                value.Expires = cookie.ExpiryUnix > 0
                    ? DateTimeOffset.FromUnixTimeSeconds(cookie.ExpiryUnix).UtcDateTime
                    : DateTime.UtcNow.AddDays(30);

                manager.AddOrUpdateCookie(value);
                imported++;
            }

            await Task.CompletedTask.ConfigureAwait(false);

            log.Info($"Firefox import: {imported} cookie(s) injected from {profile.Name}");
            return new FirefoxImportResult(
                true,
                cookies.Count,
                imported,
                profile.Name,
                $"Импортировано cookies: {imported}. Обновляю YouTube…");
        }
        catch (OperationCanceledException)
        {
            throw;
        }
        catch (Exception ex)
        {
            log.Error("Firefox cookie import failed", ex);
            return new FirefoxImportResult(
                false,
                0,
                0,
                profile.Name,
                "Не удалось прочитать cookies Firefox. Подробности в журнале.");
        }
        finally
        {
            for (var attempt = 0; attempt < 3; attempt++)
            {
                try
                {
                    // Removes cookies.sqlite together with its -wal/-shm sidecars
                    // and any SQLite journal left in the private temp folder.
                    if (Directory.Exists(tempDirectory))
                    {
                        Directory.Delete(tempDirectory, recursive: true);
                    }

                    break;
                }
                catch
                {
                    await Task.Delay(200).ConfigureAwait(false);
                }
            }
        }
    }

    /// <summary>SQLite may keep recent writes in -wal; copy it together with the database.</summary>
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
}
