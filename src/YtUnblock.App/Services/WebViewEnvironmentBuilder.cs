using Microsoft.Web.WebView2.Core;

namespace YtUnblock.App.Services;

/// <summary>
/// Prepares the WebView2 profile before the browser process starts.
/// DNS is resolved by the app's loopback proxy (default) or pinned with
/// host-resolver-rules (legacy), so the old attempt to write a Chromium DoH
/// preference was removed: it did not create <c>doh_config.servers</c> and had
/// no effect on the browser (BUG-11).
/// </summary>
public static class WebViewEnvironmentBuilder
{
    /// <summary>
    /// Chrome-like UA without the "Edg" token: Google treats embedded WebView2
    /// browsers as insecure and refuses the sign-in form (block 5, step A).
    /// </summary>
    public const string BrowserUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/157.0.0.0 Safari/537.36";

    public static string GetUserDataFolder()
    {
        var folder = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "YtUnblock",
            "wv2");
        Directory.CreateDirectory(folder);
        return folder;
    }

    public static string BuildAdditionalBrowserArguments(string? hostResolverRules, string? proxyServer)
    {
        var parts = new List<string>
        {
            "--disable-quic",
            $"--user-agent=\"{BrowserUserAgent}\""
        };

        // Proxy mode: names are resolved by our proxy, so host-resolver-rules must not be
        // combined with it (Chromium would pin the proxy's own loopback connection target).
        if (!string.IsNullOrWhiteSpace(proxyServer))
        {
            parts.Add($"--proxy-server={proxyServer}");
        }
        else if (!string.IsNullOrWhiteSpace(hostResolverRules))
        {
            parts.Add($"--host-resolver-rules=\"{hostResolverRules}\"");
        }

        parts.Add("--autoplay-policy=no-user-gesture-required");

        // Diagnostic aid for verifying secure DNS: set YTUNBLOCK_NETLOG to a file path.
        var netLogPath = Environment.GetEnvironmentVariable("YTUNBLOCK_NETLOG");
        if (!string.IsNullOrWhiteSpace(netLogPath))
        {
            parts.Add($"--log-net-log=\"{netLogPath}\"");
            parts.Add("--net-log-capture-mode=Everything");
        }

        return string.Join(' ', parts);
    }

    /// <summary>
    /// Creates the WebView2 environment on the calling (STA) thread.
    /// Do not add ConfigureAwait(false) here: the COM object is apartment-bound and
    /// a thread-pool (MTA) continuation produces RPC_E_CHANGED_MODE.
    /// </summary>
    public static Task<CoreWebView2Environment> CreateAsync(
        string userDataFolder,
        string? hostResolverRules,
        string? proxyServer,
        AppLogger log)
    {
        var options = new CoreWebView2EnvironmentOptions
        {
            AdditionalBrowserArguments = BuildAdditionalBrowserArguments(hostResolverRules, proxyServer)
        };

        log.Info($"WebView2 args: {options.AdditionalBrowserArguments}");
        return CoreWebView2Environment.CreateAsync(null, userDataFolder, options);
    }
}
