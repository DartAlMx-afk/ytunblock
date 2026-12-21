using System.Text.Json.Serialization;

namespace YtUnblock.App.Models;

public sealed class Strategy
{
    [JsonPropertyName("id")]
    public string Id { get; set; } = "";

    [JsonPropertyName("name")]
    public string Name { get; set; } = "";

    [JsonPropertyName("args")]
    public string Args { get; set; } = "";

    [JsonPropertyName("verdict")]
    public string Verdict { get; set; } = "";

    [JsonPropertyName("priority")]
    public int Priority { get; set; }

    [JsonIgnore]
    public bool IsKnownBad => string.Equals(Verdict, "NO_TRAFFIC", StringComparison.OrdinalIgnoreCase);
}
