using System.Text.Json;
using System.Text.Json.Serialization;

namespace YtUnblock.App.Services;

/// <summary>One measured candidate. Failures are stored too, so a network keeps a full picture.</summary>
public sealed class AutotuneResult
{
    [JsonPropertyName("strategyId")]
    public string StrategyId { get; set; } = "";

    [JsonPropertyName("strategyName")]
    public string StrategyName { get; set; } = "";

    [JsonPropertyName("ok")]
    public bool Ok { get; set; }

    [JsonPropertyName("successes")]
    public int Successes { get; set; }

    [JsonPropertyName("previewMBps")]
    public double PreviewMBps { get; set; }

    /// <summary>Measured on a googlevideo segment (BUG-16). Zero when unavailable.</summary>
    [JsonPropertyName("videoMBps")]
    public double VideoMBps { get; set; }

    /// <summary>"googlevideo", "preview" or "" (nothing was measured).</summary>
    [JsonPropertyName("speedSource")]
    public string SpeedSource { get; set; } = "";

    [JsonPropertyName("detail")]
    public string Detail { get; set; } = "";

    [JsonPropertyName("measuredAt")]
    public DateTimeOffset MeasuredAt { get; set; }

    /// <summary>Video speed is authoritative; preview is only a screening metric (BUG-16).</summary>
    [JsonIgnore]
    public double RankingSpeedMBps => VideoMBps > 0 ? VideoMBps : PreviewMBps;
}

/// <summary>Best strategy measured on one specific network.</summary>
public sealed class AutotuneProfile
{
    [JsonPropertyName("fingerprint")]
    public string Fingerprint { get; set; } = "";

    [JsonPropertyName("network")]
    public string Network { get; set; } = "";

    [JsonPropertyName("strategyId")]
    public string StrategyId { get; set; } = "";

    [JsonPropertyName("strategyArgs")]
    public string StrategyArgs { get; set; } = "";

    /// <summary>
    /// Catalog template before the filter transform. Kept so the app can re-apply
    /// the strategy through the normal path; <see cref="StrategyArgs"/> is the
    /// final command line that was actually given to winws (BUG-17).
    /// </summary>
    [JsonPropertyName("templateArgs")]
    public string TemplateArgs { get; set; } = "";

    [JsonPropertyName("filter")]
    public string Filter { get; set; } = "";

    [JsonPropertyName("speedMBps")]
    public double SpeedMBps { get; set; }

    /// <summary>
    /// Honest video-stream speed, or null when no googlevideo segment could be
    /// measured (BUG-16/22). Null means ranking was done by success count only.
    /// </summary>
    [JsonPropertyName("videoSpeed")]
    public double? VideoSpeed { get; set; }

    /// <summary>Human-readable explanation of the video measurement result.</summary>
    [JsonPropertyName("videoSpeedNote")]
    public string VideoSpeedNote { get; set; } = "";

    [JsonPropertyName("successes")]
    public int Successes { get; set; }

    [JsonPropertyName("measuredAt")]
    public DateTimeOffset MeasuredAt { get; set; }

    [JsonPropertyName("catalogVersion")]
    public string CatalogVersion { get; set; } = "";

    /// <summary>Every candidate measured on this network, winner included.</summary>
    [JsonPropertyName("results")]
    public List<AutotuneResult> Results { get; set; } = [];

    /// <summary>
    /// Fallback order for monitoring: strategies that actually passed first, then by
    /// the googlevideo speed when it was measured, otherwise by preview speed.
    /// The winner is always present even for profiles written before results existed.
    /// </summary>
    public IReadOnlyList<AutotuneResult> OrderedResults()
    {
        var ordered = Results
            .Where(r => r.Ok && !string.IsNullOrWhiteSpace(r.StrategyId))
            .OrderByDescending(r => r.VideoMBps > 0)
            .ThenByDescending(r => r.VideoMBps)
            .ThenByDescending(r => r.Successes)
            .ThenBy(r => r.MeasuredAt)
            .ToList();

        if (ordered.All(r => !string.Equals(r.StrategyId, StrategyId, StringComparison.OrdinalIgnoreCase))
            && !string.IsNullOrWhiteSpace(StrategyId))
        {
            ordered.Insert(0, new AutotuneResult
            {
                StrategyId = StrategyId,
                StrategyName = StrategyId,
                Ok = true,
                Successes = Successes,
                PreviewMBps = SpeedMBps,
                SpeedSource = "preview",
                Detail = "сохранённый победитель (старый профиль)",
                MeasuredAt = MeasuredAt
            });
        }

        return ordered;
    }
}

/// <summary>
/// Stores the winning profile per network under
/// <c>%LOCALAPPDATA%\YtUnblock\profiles\&lt;fingerprint&gt;.json</c>.
/// </summary>
public sealed class AutotuneProfileStore
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
        PropertyNameCaseInsensitive = true,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true
    };

    private readonly AppLogger _log;

    public AutotuneProfileStore(AppLogger log)
    {
        _log = log;
        DirectoryPath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "YtUnblock",
            "profiles");
    }

    public string DirectoryPath { get; }

    public string PathFor(string fingerprint) =>
        Path.Combine(DirectoryPath, $"{fingerprint}.json");

    public AutotuneProfile? Load(string fingerprint)
    {
        var path = PathFor(fingerprint);
        try
        {
            if (!File.Exists(path))
            {
                return null;
            }

            var profile = JsonSerializer.Deserialize<AutotuneProfile>(File.ReadAllText(path), JsonOptions);
            if (profile is null || string.IsNullOrWhiteSpace(profile.StrategyId))
            {
                return null;
            }

            // BUG-17: a profile is only valid for the catalog it was measured on.
            var catalog = AutotuneService.CatalogVersion();
            if (!string.Equals(profile.CatalogVersion, catalog, StringComparison.OrdinalIgnoreCase))
            {
                _log.Info(
                    $"Autotune profile ignored: catalog {profile.CatalogVersion} != {catalog} " +
                    $"({System.IO.Path.GetFileName(path)})");
                return null;
            }

            // The stored line must be the transformed line, not a raw template.
            if (!string.IsNullOrWhiteSpace(profile.TemplateArgs))
            {
                var expected = BypassArgumentBuilder.ApplyFilterToString(profile.TemplateArgs, profile.Filter);
                if (!string.Equals(expected, profile.StrategyArgs, StringComparison.Ordinal))
                {
                    _log.Warn(
                        $"Autotune profile ignored: stored args do not match the filter transform " +
                        $"({System.IO.Path.GetFileName(path)})");
                    return null;
                }
            }

            if (string.IsNullOrWhiteSpace(profile.StrategyArgs))
            {
                _log.Info("Autotune profile ignored: argument line is empty");
                return null;
            }

            if (!profile.VideoSpeed.HasValue)
            {
                _log.Info("Autotune profile has no video speed (BUG-16); ranking used success count");
            }

            _log.Info(
                $"Autotune profile found: strategy {profile.StrategyId}, " +
                $"{profile.SpeedMBps:0.00} MB/s, {profile.MeasuredAt:yyyy-MM-dd HH:mm}");
            return profile;
        }
        catch (Exception ex)
        {
            _log.Warn($"Autotune profile could not be read: {ex.GetType().Name}: {ex.Message}");
            TryMoveBrokenFile(path);
            return null;
        }
    }

    public void Save(AutotuneProfile profile)
    {
        try
        {
            Directory.CreateDirectory(DirectoryPath);
            var path = PathFor(profile.Fingerprint);
            var temp = path + ".tmp";
            File.WriteAllText(temp, JsonSerializer.Serialize(profile, JsonOptions));
            File.Move(temp, path, overwrite: true);
            _log.Info($"Autotune profile saved: {path}");
        }
        catch (Exception ex)
        {
            _log.Error("Failed to save the autotune profile", ex);
        }
    }

    private void TryMoveBrokenFile(string path)
    {
        try
        {
            if (!File.Exists(path))
            {
                return;
            }

            var backup = path + ".bak";
            File.Move(path, backup, overwrite: true);
            _log.Warn($"Broken autotune profile moved to {backup}");
        }
        catch (Exception ex)
        {
            _log.Warn($"Could not move broken autotune profile: {ex.Message}");
        }
    }
}
