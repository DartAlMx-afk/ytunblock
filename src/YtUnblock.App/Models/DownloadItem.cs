using System.Text.Json.Serialization;

namespace YtUnblock.App.Models;

/// <summary>
/// One local download. The persistent part lives in
/// %LOCALAPPDATA%\YtUnblock\downloads.json; progress fields are runtime-only.
/// </summary>
public sealed class DownloadItem
{
    public const string StatusQueued = "queued";
    public const string StatusDownloading = "downloading";
    public const string StatusPaused = "paused";
    public const string StatusReady = "ready";
    public const string StatusError = "error";

    /// <summary>Automatic download was not started: the file is bigger than the limit.</summary>
    public const string StatusSkippedTooLarge = "skipped_too_large";

    /// <summary>Stable key: "&lt;videoId&gt;_&lt;quality&gt;".</summary>
    [JsonPropertyName("id")]
    public string Id { get; set; } = "";

    [JsonPropertyName("videoId")]
    public string VideoId { get; set; } = "";

    [JsonPropertyName("title")]
    public string Title { get; set; } = "";

    [JsonPropertyName("channel")]
    public string Channel { get; set; } = "";

    [JsonPropertyName("quality")]
    public int Quality { get; set; }

    [JsonPropertyName("filePath")]
    public string FilePath { get; set; } = "";

    [JsonPropertyName("bytes")]
    public long Bytes { get; set; }

    [JsonPropertyName("createdAt")]
    public DateTimeOffset CreatedAt { get; set; } = DateTimeOffset.UtcNow;

    [JsonPropertyName("status")]
    public string Status { get; set; } = StatusQueued;

    /// <summary>Human-readable reason shown in the UI for a failed download.</summary>
    [JsonPropertyName("error")]
    public string Error { get; set; } = "";

    // ---- Runtime-only progress, never persisted -------------------------

    [JsonIgnore]
    public double Percent { get; set; }

    [JsonIgnore]
    public string Speed { get; set; } = "";

    [JsonIgnore]
    public string Eta { get; set; } = "";

    /// <summary>
    /// Current yt-dlp phase: "video", "audio" or "merging". Two streams are
    /// downloaded in sequence and then merged, so a single percentage would
    /// otherwise stay at 99% during the merge (BUG-72).
    /// </summary>
    [JsonIgnore]
    public string Phase { get; set; } = "";

    [JsonIgnore]
    public long DownloadedBytes { get; set; }

    [JsonIgnore]
    public long TotalBytes { get; set; }

    [JsonIgnore]
    public DateTime LastNotifyAt { get; set; } = DateTime.MinValue;

    [JsonIgnore]
    public bool IsActive => Status is StatusQueued or StatusDownloading;

    public DownloadItem Clone() => new()
    {
        Id = Id,
        VideoId = VideoId,
        Title = Title,
        Channel = Channel,
        Quality = Quality,
        FilePath = FilePath,
        Bytes = Bytes,
        CreatedAt = CreatedAt,
        Status = Status,
        Error = Error,
        Percent = Percent,
        Speed = Speed,
        Eta = Eta,
        Phase = Phase,
        DownloadedBytes = DownloadedBytes,
        TotalBytes = TotalBytes,
        LastNotifyAt = LastNotifyAt
    };
}
