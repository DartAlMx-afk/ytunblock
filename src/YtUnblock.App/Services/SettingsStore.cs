using System.Text.Json;
using YtUnblock.App.Models;

namespace YtUnblock.App.Services;

public sealed class SettingsStore
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true
    };

    private readonly AppLogger _log;

    public SettingsStore(AppLogger log)
    {
        _log = log;
        SettingsPath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "YtUnblock",
            "settings.json");
    }

    public string SettingsPath { get; }

    public AppSettings Load()
    {
        try
        {
            if (!File.Exists(SettingsPath))
            {
                var defaults = AppSettings.CreateDefault();
                Save(defaults);
                _log.Info($"settings.json not found, defaults written to {SettingsPath}");
                return defaults;
            }

            var json = File.ReadAllText(SettingsPath);
            var settings = JsonSerializer.Deserialize<AppSettings>(json, JsonOptions);
            if (settings is null)
            {
                throw new InvalidOperationException("settings.json deserialized to null");
            }

            var changed = Migrate(settings);

            // New file-only switches must become visible in settings.json so they can be edited
            // without a UI (BUG-45). Deserialization alone cannot tell a missing key from a default.
            if (!json.Contains("\"cdnFailover\"", StringComparison.OrdinalIgnoreCase)
                || !json.Contains("\"firstByteTimeoutMs\"", StringComparison.OrdinalIgnoreCase)
                || !json.Contains("\"connectTimeoutMs\"", StringComparison.OrdinalIgnoreCase))
            {
                changed = true;
            }

            _log.Info($"Settings loaded from {SettingsPath}");
            if (changed)
            {
                Save(settings);
                _log.Info("settings.json migrated: missing fields were filled with defaults");
            }

            return settings;
        }
        catch (Exception ex)
        {
            _log.Error("Failed to load settings, using defaults", ex);
            TryMoveBrokenFile();
            return AppSettings.CreateDefault();
        }
    }

    private void TryMoveBrokenFile()
    {
        try
        {
            if (!File.Exists(SettingsPath))
            {
                return;
            }

            var backup = SettingsPath + ".bak";
            File.Move(SettingsPath, backup, overwrite: true);
            _log.Warn($"Broken settings.json moved to {backup}");
        }
        catch (Exception ex)
        {
            _log.Warn($"Could not move broken settings.json: {ex.Message}");
        }
    }

    /// <summary>
    /// Fills fields that older settings.json files do not contain. JSON nulls and
    /// empty strings would otherwise override the initializers and silently fall
    /// back to another code path (BUG-04).
    /// </summary>
    private static bool Migrate(AppSettings settings)
    {
        var defaults = AppSettings.CreateDefault();
        var changed = false;

        if (string.IsNullOrWhiteSpace(settings.WinwsPath))
        {
            settings.WinwsPath = defaults.WinwsPath;
            changed = true;
        }

        if (string.IsNullOrWhiteSpace(settings.BinDir))
        {
            settings.BinDir = defaults.BinDir;
            changed = true;
        }

        if (string.IsNullOrWhiteSpace(settings.HostList))
        {
            settings.HostList = defaults.HostList;
            changed = true;
        }

        if (string.IsNullOrWhiteSpace(settings.StrategyId))
        {
            settings.StrategyId = defaults.StrategyId;
            changed = true;
        }

        if (string.IsNullOrWhiteSpace(settings.StrategyArgs))
        {
            settings.StrategyArgs = defaults.StrategyArgs;
            changed = true;
        }

        if (string.IsNullOrWhiteSpace(settings.StartUrl))
        {
            settings.StartUrl = defaults.StartUrl;
            changed = true;
        }

        if (string.IsNullOrWhiteSpace(settings.ProxyMode))
        {
            settings.ProxyMode = defaults.ProxyMode;
            changed = true;
        }
        else if (settings.ProxyMode is not (AppSettings.ProxyModeProxy or AppSettings.ProxyModePin))
        {
            settings.ProxyMode = defaults.ProxyMode;
            changed = true;
        }

        if (string.IsNullOrWhiteSpace(settings.BypassFilter))
        {
            settings.BypassFilter = defaults.BypassFilter;
            changed = true;
        }
        else if (settings.BypassFilter is not (AppSettings.BypassFilterHostList or AppSettings.BypassFilterPorts))
        {
            settings.BypassFilter = defaults.BypassFilter;
            changed = true;
        }

        if (settings.ResolveHosts is null || settings.ResolveHosts.Count == 0)
        {
            settings.ResolveHosts = defaults.ResolveHosts;
            changed = true;
        }

        settings.BlockedIps ??= defaults.BlockedIps;
        settings.ActiveBypassFingerprint ??= "";

        // A zero/negative timeout from an edited file would disable detection entirely.
        if (settings.FirstByteTimeoutMs is < 500 or > 30000)
        {
            settings.FirstByteTimeoutMs = defaults.FirstByteTimeoutMs;
            changed = true;
        }

        if (settings.ConnectTimeoutMs is < 500 or > 30000)
        {
            settings.ConnectTimeoutMs = defaults.ConnectTimeoutMs;
            changed = true;
        }

        return changed;
    }

    public void Save(AppSettings settings)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(SettingsPath)!);
            var json = JsonSerializer.Serialize(settings, JsonOptions);
            var temp = SettingsPath + ".tmp";
            File.WriteAllText(temp, json);
            File.Move(temp, SettingsPath, overwrite: true);
            _log.Info($"Settings saved to {SettingsPath}");
        }
        catch (Exception ex)
        {
            _log.Error("Failed to save settings", ex);
        }
    }
}
