using System.Text.Json;
using YtUnblock.App.Models;

namespace YtUnblock.App.Services;

/// <summary>
/// JSON index of local downloads. Saves are atomic (temp + replace); a corrupt index
/// is moved aside instead of blocking startup, same policy as DeferredStore.
/// </summary>
public sealed class DownloadStore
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

    public DownloadStore(AppLogger log)
    {
        _log = log;
        FilePath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "YtUnblock",
            "downloads.json");
        Folder = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "YtUnblock",
            "downloads");
    }

    public string FilePath { get; }

    /// <summary>Root folder for media files; every served path must stay inside it.</summary>
    public string Folder { get; }

    public List<DownloadItem> Load()
    {
        try
        {
            if (!File.Exists(FilePath))
            {
                return [];
            }

            var json = File.ReadAllText(FilePath);
            var parsed = JsonSerializer.Deserialize<List<DownloadItem>>(json, JsonOptions) ?? [];
            var items = new List<DownloadItem>(parsed.Count);
            foreach (var item in parsed)
            {
                if (item is null || string.IsNullOrWhiteSpace(item.Id))
                {
                    continue;
                }

                item.Id = item.Id ?? "";
                item.VideoId = item.VideoId ?? "";
                item.Title = item.Title ?? "";
                item.Channel = item.Channel ?? "";
                item.FilePath = item.FilePath ?? "";
                item.Error = item.Error ?? "";
                item.Speed = "";
                item.Eta = "";
                item.Phase = "";

                // downloads.json is untrusted: validate the key fields and rebuild
                // the media path from the trusted downloads folder. Never use a
                // stored FilePath for reading or deleting files.
                if (!IsSafeVideoId(item.VideoId)
                    || item.Quality is not (360 or 720 or 1080)
                    || !string.Equals(item.Id, $"{item.VideoId}_{item.Quality}", StringComparison.Ordinal))
                {
                    _log.Warn($"Download index entry skipped (invalid id/videoId/quality): '{item.Id}'");
                    continue;
                }

                item.FilePath = Path.Combine(Folder, item.VideoId, $"{item.Quality}.mp4");

                // The app did not survive the previous session; the .part file is
                // still on disk, so the entry becomes resumable instead of "ready".
                if (item.Status is DownloadItem.StatusQueued or DownloadItem.StatusDownloading)
                {
                    item.Status = DownloadItem.StatusPaused;
                    item.Percent = 0;
                }

                if (item.Status == DownloadItem.StatusReady && !File.Exists(item.FilePath))
                {
                    item.Status = DownloadItem.StatusPaused;
                    item.Bytes = 0;
                }

                items.Add(item);
            }

            _log.Info($"Download index loaded: {items.Count} item(s) from {FilePath}");
            return items;
        }
        catch (Exception ex)
        {
            _log.Error("Failed to read downloads.json, starting with an empty list", ex);
            TryMoveBrokenFile();
            return [];
        }
    }

    public void Save(IReadOnlyCollection<DownloadItem> items)
    {
        try
        {
            var directory = Path.GetDirectoryName(FilePath);
            if (!string.IsNullOrEmpty(directory))
            {
                Directory.CreateDirectory(directory);
            }

            var serializable = items.Select(item => new DownloadItem
            {
                Id = item.Id,
                VideoId = item.VideoId,
                Title = item.Title,
                Channel = item.Channel,
                Quality = item.Quality,
                FilePath = item.FilePath,
                Bytes = item.Bytes,
                CreatedAt = item.CreatedAt,
                Status = item.Status,
                Error = item.Error
            }).ToList();

            var temp = FilePath + ".tmp";
            File.WriteAllText(temp, JsonSerializer.Serialize(serializable, JsonOptions));
            File.Move(temp, FilePath, overwrite: true);
        }
        catch (Exception ex)
        {
            _log.Error("Failed to save downloads.json", ex);
        }
    }

    private static bool IsSafeVideoId(string value) =>
        value.Length is >= 6 and <= 32
        && value.All(c => char.IsLetterOrDigit(c) || c is '-' or '_');

    private void TryMoveBrokenFile()
    {
        try
        {
            var backup = FilePath + ".bak";
            File.Move(FilePath, backup, overwrite: true);
            _log.Warn($"Broken downloads.json moved to {backup}");
        }
        catch (Exception ex)
        {
            _log.Warn($"Could not move broken downloads.json: {ex.Message}");
        }
    }
}
