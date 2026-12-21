using System.Text.Json.Serialization;

namespace YtUnblock.App.Models;

public sealed class AppSettings
{
    /// <summary>Browser traffic goes through the app's local CONNECT proxy (default).</summary>
    public const string ProxyModeProxy = "proxy";

    /// <summary>Legacy mode: Chromium is pinned with host-resolver-rules, no proxy.</summary>
    public const string ProxyModePin = "pin";

    public const string BypassFilterHostList = "hostlist";

    public const string BypassFilterPorts = "ports";

    /// <summary>Bundle installed by the MSI under ProgramData (bin\winws.exe, lists\).</summary>
    public static string DefaultBundleRoot => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData),
        "YtUnblock",
        "bundle");

    [JsonPropertyName("winwsPath")]
    public string WinwsPath { get; set; } = "";

    [JsonPropertyName("binDir")]
    public string BinDir { get; set; } = "";

    [JsonPropertyName("hostList")]
    public string HostList { get; set; } = "";

    [JsonPropertyName("strategyId")]
    public string StrategyId { get; set; } = "fake-ts-multisplit-568";

    [JsonPropertyName("strategyArgs")]
    public string StrategyArgs { get; set; } = "";

    [JsonPropertyName("startUrl")]
    public string StartUrl { get; set; } = "https://www.youtube.com";

    [JsonPropertyName("resolveHosts")]
    public List<string> ResolveHosts { get; set; } =
    [
        "www.youtube.com",
        "i.ytimg.com",
        "youtubei.googleapis.com"
    ];

    /// <summary>IPs that pass a TCP handshake but blackhole TLS (browser hangs).</summary>
    [JsonPropertyName("blockedIps")]
    public List<string> BlockedIps { get; set; } = ["142.251.153.4"];

    /// <summary>DoH is used for IP refresh. Chromium itself is pinned by IP; takes effect on the next resolve/launch.</summary>
    [JsonPropertyName("dohEnabled")]
    public bool DohEnabled { get; set; } = true;

    /// <summary>
    /// Probe every CONNECT candidate (TCP + TLS ServerHello) before the client is told the
    /// tunnel is up, so a CDN node that accepts TCP but never sends a byte is skipped (BUG-45).
    /// File-only switch: there is no UI toggle.
    /// </summary>
    [JsonPropertyName("cdnFailover")]
    public bool CdnFailover { get; set; } = true;

    /// <summary>How long a CDN endpoint may stay silent after TCP connect before it is declared dead.</summary>
    [JsonPropertyName("firstByteTimeoutMs")]
    public int FirstByteTimeoutMs { get; set; } = 4000;

    /// <summary>TCP connect timeout for one endpoint candidate.</summary>
    [JsonPropertyName("connectTimeoutMs")]
    public int ConnectTimeoutMs { get; set; } = 2000;

    /// <summary>
    /// "proxy" (default): WebView2 uses the app's loopback CONNECT proxy, names are resolved there,
    /// and winws may filter only the proxy's local port range. "pin": legacy host-resolver-rules.
    /// </summary>
    [JsonPropertyName("proxyMode")]
    public string ProxyMode { get; set; } = ProxyModeProxy;

    /// <summary>"hostlist" (default): winws filters by --hostlist. "ports": winws filters the local port range.</summary>
    [JsonPropertyName("bypassFilter")]
    public string BypassFilter { get; set; } = BypassFilterHostList;

    /// <summary>Start YtUnblock with Windows (Startup-folder shortcut; no registry changes).</summary>
    [JsonPropertyName("launchWithWindows")]
    public bool LaunchWithWindows { get; set; }

    /// <summary>Offer to import browser cookies at startup when YouTube is not signed in.</summary>
    [JsonPropertyName("offerBrowserSignIn")]
    public bool OfferBrowserSignIn { get; set; } = true;

    /// <summary>Hide to the tray instead of the taskbar when minimised.</summary>
    [JsonPropertyName("minimizeToTray")]
    public bool MinimizeToTray { get; set; }

    /// <summary>Turn the bypass on as soon as the app starts.</summary>
    [JsonPropertyName("autoStartBypass")]
    public bool AutoStartBypass { get; set; } = true;

    /// <summary>
    /// Fingerprint of the strategy + filter + final argument line that the app last
    /// applied successfully. Used to detect a service that still runs stale arguments.
    /// </summary>
    [JsonPropertyName("activeBypassFingerprint")]
    public string ActiveBypassFingerprint { get; set; } = "";

    /// <summary>Queue a deferred video for download as soon as it is added.</summary>
    [JsonPropertyName("autoDownloadDeferred")]
    public bool AutoDownloadDeferred { get; set; } = true;

    /// <summary>Quality for automatic downloads: 360, 720 or 1080.</summary>
    [JsonPropertyName("autoDownloadQuality")]
    public int AutoDownloadQuality { get; set; } = 720;

    /// <summary>Automatic downloads bigger than this are skipped, not started.</summary>
    [JsonPropertyName("autoDownloadMaxMB")]
    public int AutoDownloadMaxMB { get; set; } = 500;

    /// <summary>
    /// Ask to delete local files of a video once it is watched to 90%. Off by
    /// default: local media is kept unless the user opts in (and confirms).
    /// </summary>
    [JsonPropertyName("deleteWatchedDownloads")]
    public bool DeleteWatchedDownloads { get; set; }

    /// <summary>
    /// URL of update-windows.json. Empty means "use the build-time default"
    /// (AssemblyMetadata UpdateFeedUrl); both empty means updates are not configured.
    /// </summary>
    [JsonPropertyName("updateFeedUrl")]
    public string UpdateFeedUrl { get; set; } = "";

    public AppSettings Clone() => (AppSettings)MemberwiseClone();

    public static AppSettings CreateDefault() => new()
    {
        AutoStartBypass = true,
        WinwsPath = Path.Combine(DefaultBundleRoot, "bin", "winws.exe"),
        BinDir = Path.Combine(DefaultBundleRoot, "bin"),
        HostList = Path.Combine(DefaultBundleRoot, "lists", "list-google.txt"),
        StrategyId = "fake-ts-multisplit-568",
        StrategyArgs =
            "--wf-tcp=443 --filter-tcp=443 --hostlist={hostlist} --ip-id=zero --dpi-desync=fake,multisplit " +
            "--dpi-desync-repeats=6 --dpi-desync-fooling=ts " +
            "--dpi-desync-fake-tls={bin}\\tls_clienthello_www_google_com.bin --dpi-desync-split-seqovl=568 " +
            "--dpi-desync-split-pos=1 --dpi-desync-split-seqovl-pattern={bin}\\tls_clienthello_4pda_to.bin"
    };
}
