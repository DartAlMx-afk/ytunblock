using System.Text.Json;
using System.Text.Json.Serialization;

namespace YtUnblock.Service;

/// <summary>
/// Settings owned by the service, installed under ProgramData and writable only
/// by SYSTEM/Administrators. The app may pick a strategy over IPC, but it can
/// never point the service at another executable or working directory.
/// </summary>
public sealed class ServiceSettings
{
    /// <summary>Bundle installed under ProgramData (bin\winws.exe, lists\).</summary>
    private static string DefaultBundleRoot => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData),
        "YtUnblock",
        "bundle");

    public string WinwsPath { get; set; } = "";

    public string BinDir { get; set; } = "";

    public string HostList { get; set; } = "";

    public string StrategyId { get; set; } = "fake-ts-multisplit-568";

    public string StrategyArgs { get; set; } = "";

    /// <summary>SID of the user allowed to connect to the IPC pipe.</summary>
    [JsonPropertyName("allowedSid")]
    public string AllowedSid { get; set; } = "";

    /// <summary>
    /// Legacy name written by older installers. Read as a fallback and dropped
    /// from the file on the next save. The command-line --sid override is only
    /// for debugging.
    /// </summary>
    [JsonPropertyName("allowedUserSid")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingDefault)]
    public string? LegacyAllowedUserSid { get; set; }

    public int WatchdogIntervalSeconds { get; set; } = 3;

    public int MaxRestartsPerWindow { get; set; } = 5;

    public int RestartWindowMinutes { get; set; } = 5;

    public static ServiceSettings CreateDefault() => new()
    {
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

    public string Validate()
    {
        if (string.IsNullOrWhiteSpace(WinwsPath) || !File.Exists(WinwsPath))
        {
            return $"winws.exe не найден: {WinwsPath}";
        }

        if (string.IsNullOrWhiteSpace(BinDir) || !Directory.Exists(BinDir))
        {
            return $"Папка bin не найдена: {BinDir}";
        }

        if (string.IsNullOrWhiteSpace(HostList) || !File.Exists(HostList))
        {
            return $"Файл списка доменов не найден: {HostList}";
        }

        if (string.IsNullOrWhiteSpace(StrategyArgs))
        {
            return "Аргументы стратегии пусты.";
        }

        if (WatchdogIntervalSeconds is < 1 or > 60)
        {
            return "watchdogIntervalSeconds должен быть от 1 до 60.";
        }

        if (MaxRestartsPerWindow is < 1 or > 100)
        {
            return "maxRestartsPerWindow должен быть от 1 до 100.";
        }

        if (RestartWindowMinutes is < 1 or > 1440)
        {
            return "restartWindowMinutes должен быть от 1 до 1440.";
        }

        return "";
    }
}

public sealed class ServiceSettingsStore
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        ReadCommentHandling = JsonCommentHandling.Skip,
        AllowTrailingCommas = true
    };

    private readonly string _path;
    private readonly ServiceLogger _log;

    public ServiceSettingsStore(string path, ServiceLogger log)
    {
        _path = path;
        _log = log;
    }

    public string SettingsPath => _path;

    public ServiceSettings Load()
    {
        try
        {
            if (!File.Exists(_path))
            {
                var defaults = ServiceSettings.CreateDefault();
                Save(defaults);
                _log.Warn($"service-settings.json not found, defaults written to {_path}");
                return defaults;
            }

            var json = File.ReadAllText(_path);
            var settings = JsonSerializer.Deserialize<ServiceSettings>(json, JsonOptions);
            if (settings is null)
            {
                throw new InvalidOperationException("service-settings.json deserialized to null");
            }

            if (string.IsNullOrWhiteSpace(settings.StrategyArgs))
            {
                settings.StrategyArgs = ServiceSettings.CreateDefault().StrategyArgs;
            }

            if (string.IsNullOrWhiteSpace(settings.StrategyId))
            {
                settings.StrategyId = ServiceSettings.CreateDefault().StrategyId;
            }

            if (string.IsNullOrWhiteSpace(settings.AllowedSid) &&
                !string.IsNullOrWhiteSpace(settings.LegacyAllowedUserSid))
            {
                settings.AllowedSid = settings.LegacyAllowedUserSid;
                _log.Info("allowedUserSid migrated to allowedSid");
            }

            var hadLegacySid = !string.IsNullOrWhiteSpace(settings.LegacyAllowedUserSid);
            settings.LegacyAllowedUserSid = null;

            _log.Info($"Service settings loaded from {_path}");
            if (hadLegacySid && !string.IsNullOrWhiteSpace(settings.AllowedSid))
            {
                // Persist the migrated allowedSid so older files do not lose it on
                // the next rewrite and the legacy key disappears.
                Save(settings);
            }

            return settings;
        }
        catch (Exception ex)
        {
            _log.Error($"Failed to load service settings from {_path}, using defaults", ex);
            TryMoveBrokenFile();
            return ServiceSettings.CreateDefault();
        }
    }

    private void TryMoveBrokenFile()
    {
        try
        {
            if (!File.Exists(_path))
            {
                return;
            }

            var backup = _path + ".bak";
            File.Move(_path, backup, overwrite: true);
            _log.Warn($"Broken service-settings.json moved to {backup}");
        }
        catch (Exception ex)
        {
            _log.Warn($"Could not move broken service-settings.json: {ex.Message}");
        }
    }

    public void Save(ServiceSettings settings)
    {
        try
        {
            var directory = Path.GetDirectoryName(_path);
            if (!string.IsNullOrEmpty(directory))
            {
                Directory.CreateDirectory(directory);
            }

            var temp = _path + ".tmp";
            File.WriteAllText(temp, JsonSerializer.Serialize(settings, JsonOptions));
            File.Move(temp, _path, overwrite: true);
        }
        catch (Exception ex)
        {
            _log.Error($"Failed to save service settings to {_path}", ex);
        }
    }
}
