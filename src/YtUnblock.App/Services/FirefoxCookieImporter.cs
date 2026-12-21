using Microsoft.Web.WebView2.Core;

namespace YtUnblock.App.Services;

public sealed record FirefoxImportResult(
    bool Ok,
    int Total,
    int Imported,
    string ProfileName,
    string Message);

/// <summary>
/// Compatibility facade: Firefox imports now go through <see cref="BrowserCookieImporter"/>,
/// which merges every Firefox profile (newest first) and shares the WebView2 injection path
/// with the Chromium-family browsers. Values are never logged.
/// </summary>
public static class FirefoxCookieImporter
{
    public static async Task<FirefoxImportResult> ImportAsync(
        CoreWebView2 core,
        AppLogger log,
        CancellationToken ct = default)
    {
        var result = await BrowserCookieImporter.ImportAsync(core, "firefox", log, ct);
        return new FirefoxImportResult(
            result.Ok,
            result.Total,
            result.Imported,
            result.ProfileName,
            result.Message);
    }
}
