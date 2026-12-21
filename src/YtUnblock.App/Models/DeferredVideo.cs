using System.Text.Json.Serialization;

namespace YtUnblock.App.Models;

/// <summary>
/// One entry of the local "Отложенные" queue. The list is not tied to a Google
/// account: it lives in %LOCALAPPDATA%\YtUnblock\deferred.json.
/// </summary>
public sealed class DeferredVideo
{
    [JsonPropertyName("videoId")]
    public string VideoId { get; set; } = "";

    [JsonPropertyName("title")]
    public string Title { get; set; } = "";

    [JsonPropertyName("channel")]
    public string Channel { get; set; } = "";

    [JsonPropertyName("thumbnailUrl")]
    public string ThumbnailUrl { get; set; } = "";

    [JsonPropertyName("durationSec")]
    public double DurationSec { get; set; }

    [JsonPropertyName("addedAt")]
    public DateTimeOffset AddedAt { get; set; } = DateTimeOffset.UtcNow;

    /// <summary>Where the player stopped the last time this video was open.</summary>
    [JsonPropertyName("lastPositionSec")]
    public double LastPositionSec { get; set; }

    /// <summary>Furthest point reached; "watched" for the 90% rule.</summary>
    [JsonPropertyName("watchedSec")]
    public double WatchedSec { get; set; }
}
