namespace YtUnblock.App.Services;

/// <summary>Browsers supported by the local cookie importer.</summary>
public enum BrowserKind
{
    Auto,
    Chrome,
    Edge,
    Firefox,
    Brave,
    Opera,
    Yandex,
    Vivaldi,
    Chromium
}

/// <summary>Static description of a supported browser.</summary>
public sealed record BrowserDescriptor(BrowserKind Kind, string Id, string DisplayName)
{
    public bool IsFirefox => Kind == BrowserKind.Firefox;

    public bool IsAuto => Kind == BrowserKind.Auto;
}

/// <summary>
/// A cookie ready to be handed to WebView2's CookieManager. Instances are created
/// by the local readers and never logged (values are secrets).
/// </summary>
public sealed record ImportedCookie(
    string Host,
    string Name,
    string Value,
    string Path,
    DateTime ExpiresUtc,
    bool IsSecure,
    bool IsHttpOnly,
    long FreshnessUnix);

/// <summary>Outcome of scanning profiles of one browser.</summary>
public sealed record BrowserCookieCandidate(
    BrowserDescriptor Browser,
    IReadOnlyList<ImportedCookie> Cookies,
    int Total,
    int Skipped,
    int Undecrypted,
    int AppBoundBlocked,
    IReadOnlyList<string> Profiles)
{
    public bool Installed => Profiles.Count > 0;
}

/// <summary>Result of resolving the requested browser (or Auto) to candidates.</summary>
public sealed record BrowserScanResult(
    BrowserDescriptor Requested,
    BrowserCookieCandidate? Selected,
    IReadOnlyList<BrowserCookieCandidate> Candidates);

/// <summary>Outcome of importing cookies into WebView2.</summary>
public sealed record BrowserImportResult(
    bool Success,
    string BrowserId,
    string BrowserName,
    int Total,
    int Imported,
    int Skipped,
    int Undecrypted,
    string ProfileName,
    string Message)
{
    public bool Ok => Success;
}
